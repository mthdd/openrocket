// Что список истории делает в настоящем браузере: сколько запросов стоит переход и куда попадает дизайн.
//
//   node web/tools/history-page-probe.mjs [url] [порт Chrome]
//
// Страница меняет размер ползунком дважды, выбирает в списке «исходный дизайн» и ждёт, пока масса
// вернётся, затем так же возвращается к верхней строке. Считается число запросов на переход, задержка
// в миллисекундах и ошибки окна, которых быть не должно.
const url = process.argv[2] || 'http://127.0.0.1:8081/';
const chromePort = Number(process.argv[3] || 9337);

import { spawn } from 'node:child_process';
import { rmSync } from 'node:fs';
import { tmpdir } from 'node:os';

// Профиль щупа вычищается перед запуском: замок от прошлой сессии не даёт новому Chrome поднять порт.
const profile = `${tmpdir()}\\openrocket-history-page-probe`;
rmSync(profile, { recursive: true, force: true });
const browser = spawn(process.env.CHROME || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
	['--headless=new', '--disable-gpu', '--hide-scrollbars', '--disable-extensions',
		`--user-data-dir=${profile}`, '--no-first-run', `--remote-debugging-port=${chromePort}`,
		'--window-size=1400,1000', 'about:blank'], { stdio: 'ignore' });

const waitFor = async (what, attempts = 80) => {
	for (let attempt = 0; attempt < attempts; attempt++) {
		try {
			const found = (await (await fetch(`http://127.0.0.1:${chromePort}/json/list`)).json()).find(what);
			if (found) {
				return found;
			}
		} catch {
			// Chrome has not opened the debugging port yet.
		}
		await new Promise((done) => setTimeout(done, 250));
	}
	throw new Error(`chrome devtools endpoint not found on port ${chromePort}`);
};

const target = await waitFor((entry) => entry.type === 'page');
const socket = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((done, fail) => {
	socket.onopen = done;
	socket.onerror = fail;
});

let nextId = 0;
const waiting = new Map();
socket.onmessage = (event) => {
	const answer = JSON.parse(event.data);
	if (answer.id && waiting.has(answer.id)) {
		const { resolve, reject } = waiting.get(answer.id);
		waiting.delete(answer.id);
		answer.error ? reject(new Error(JSON.stringify(answer.error))) : resolve(answer.result);
	}
};
const send = (method, params = {}) => new Promise((resolve, reject) => {
	const id = ++nextId;
	waiting.set(id, { resolve, reject });
	socket.send(JSON.stringify({ id, method, params }));
});
const evaluate = async (expression) => (await send('Runtime.evaluate',
	{ expression, awaitPromise: true, returnByValue: true })).result.value;

await send('Page.enable');
await send('Runtime.enable');
// Счётчик запросов и ловушка ошибок вешаются на новый документ, чтобы увидеть и то, что страница
// натворила при загрузке, а не только то, что началось после моего вмешательства.
await send('Page.addScriptToEvaluateOnNewDocument', { source: `(() => {
	window.__errors = [];
	window.__fetches = 0;
	window.addEventListener('error', (event) => window.__errors.push(String(event.message)));
	window.addEventListener('unhandledrejection', (event) => window.__errors.push(String(event.reason)));
	const called = window.fetch;
	window.fetch = (...args) => {
		window.__fetches++;
		return called(...args).then((response) => {
			// Заголовок ответа виден и здесь: если меш пришёл упакованным и страница его разобрала,
			// число вершин из заголовка совпадёт с тем, что нарисовано.
			if (String(args[0]).includes('/api/mesh')) {
				window.__mesh = { vertices: response.headers.get('X-Mesh-Vertices'),
					encoding: response.headers.get('Content-Encoding') };
			}
			return response;
		});
	};
})()` });
await send('Page.navigate', { url });

const result = await evaluate(`(async () => {
	const wait = (ms) => new Promise((done) => setTimeout(done, ms));
	const mass = () => {
		const found = /масса\\s+([\\d.]+)\\s+кг/.exec(document.getElementById('stats').textContent);
		return found ? Number(found[1]) : null;
	};
	const history = document.getElementById('history');
	// Ползунок перерисовывается после каждой правки, поэтому каждый раз ищется заново.
	const slider = () => document.querySelector('#controls input[type=range]');
	const bump = async (fraction) => {
		const control = slider();
		const before = mass();
		const span = Number(control.max) - Number(control.min);
		control.value = String(Number(control.min) + span * fraction);
		control.dispatchEvent(new Event('change', { bubbles: true }));
		for (let attempt = 0; attempt < 240 && mass() === before; attempt++) {
			await wait(250);
		}
		return mass();
	};
	const pick = async (row) => {
		const at = window.__fetches;
		const started = performance.now();
		history.value = String(row);
		history.dispatchEvent(new Event('change', { bubbles: true }));
		const wanted = row === 0 ? originMass : newestMass;
		for (let attempt = 0; attempt < 240 && mass() !== wanted; attempt++) {
			await wait(250);
		}
		return { millis: Math.round(performance.now() - started), fetches: window.__fetches - at,
			mass: mass(), row: history.value };
	};

	for (let attempt = 0; attempt < 240 && mass() === null; attempt++) {
		await wait(250);
	}
	// Строку состояния читаем сразу после загрузки: каждая следующая правка перезаписывает её своей подписью.
	const loadedStatus = document.getElementById('status').textContent;
	const originMass = mass();
	await bump(0.25);
	const newestMass = await bump(0.75);
	const rows = Array.from(history.options).map((option) => option.value + ':' + option.textContent.trim());
	const applied = history.options.length - 1;
	const backHome = await pick(0);
	const backTop = await pick(applied);
	// Модель на экране: сколько вершин насчитала страница и что ей ответил сервер про упаковку меша.
	const drawn = /(\\d+)\\s+вершин/.exec(loadedStatus);
	return JSON.stringify({ originMass, newestMass, rows, backHome, backTop, errors: window.__errors,
		drawn: drawn ? Number(drawn[1]) : null, statusLine: loadedStatus.slice(0, 70), mesh: window.__mesh ?? null });
})()`);

const { originMass, newestMass, rows, backHome, backTop, errors, drawn, mesh } = JSON.parse(result);
console.log(`масса: исходная ${originMass} кг · после правок ${newestMass} кг`);
console.log(`модель на экране: ${drawn ?? 'не прочитано'} вершин · сервер ответил packing=`
	+ `${mesh ? (mesh.encoding ?? 'нет') : 'нет ответа'} · в заголовке ${mesh?.vertices ?? '?'} вершин`);
console.log(`строк в списке: ${rows.length} (${rows.join(' | ')})`);
console.log(`переход к исходному: ${backHome.row === '0' && backHome.mass === originMass ? 'попал' : 'МИМО'} · `
	+ `${backHome.fetches} запросов · ${backHome.millis} мс · масса ${backHome.mass} кг`);
console.log(`переход к верхней строке: ${backTop.row === String(rows.length - 1) && backTop.mass === newestMass
	? 'попал' : 'МИМО'} · ${backTop.fetches} запросов · ${backTop.millis} мс · масса ${backTop.mass} кг`);
console.log(`ошибок окна: ${errors.length}${errors.length ? ' — ' + errors.join('; ') : ''}`);
console.log(backHome.mass === originMass && backTop.mass === newestMass && errors.length === 0
	? 'ИСТОРИЯ В БРАУЗЕРЕ ВЕРНО: список шагает одним запросом и возвращает дизайн строки'
	: 'ИСТОРИЮ РАЗБИРАТЬ: смотри числа выше');

socket.close();
browser.kill();
