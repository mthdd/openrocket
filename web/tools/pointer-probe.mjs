// Что палец действительно отдаёт странице: считает события указателя, сожжённые точки в них, поворот
// модели и то, уехала ли страница под пальцем. `--window-size` и headless не чувствуют жеста, поэтому
// здесь включена эмуляция устройства, а события идут через CDP, как от настоящего тачскрина.
//
//   node web/tools/pointer-probe.mjs [url] [width] [height]
//
// Печатает touch-action канваса, сколько событий указателя и сколько точек в них дошло за жест,
// поворот модели на 200 px пути и прокрутку страницы — до и после правки обработчиков. Последней
// строкой — вывод: палец и мышь дают один поворот, страница под пальцем не уезжает, второй палец
// своего вращения не добавляет.
const chrome = process.env.CHROME || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const url = process.argv[2] || 'http://127.0.0.1:8081/';
const width = Number(process.argv[3] || 430);
const height = Number(process.argv[4] || 940);
const port = 9334;
const travel = 200;

import { spawn } from 'node:child_process';
import { rmSync } from 'node:fs';
import { tmpdir } from 'node:os';

// Свой профиль обязателен: с общим Chrome второй запуск отдаёт команду первому процессу и сам
// выходит, так что /json/list на нашем порту остаётся пустым. Прогрелый профиль вычищается перед
// запуском по той же причине — убитый в прошлый раз процесс оставляет в нём замок, и новый Chrome
// отдаёт команду чужому процессу и выходит, не открыв порт отладки.
const profile = `${tmpdir()}\\openrocket-pointer-probe`;
rmSync(profile, { recursive: true, force: true });
const browser = spawn(chrome, ['--headless=new', '--disable-gpu', '--hide-scrollbars',
	`--user-data-dir=${profile}`, '--no-first-run', '--disable-extensions',
	`--remote-debugging-port=${port}`, '--window-size=1400,1000', 'about:blank'], { stdio: 'ignore' });

const waitFor = async (what, attempts = 80) => {
	for (let attempt = 0; attempt < attempts; attempt++) {
		try {
			// Ответ надо именно прочитать как JSON: у Response нет find, и без json() ошибка
			// молча улетала в catch, а щуп делал вид, что Chrome не поднял порт отладки.
			const found = (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).find(what);
			if (found) {
				return found;
			}
		} catch {
			// Chrome has not opened the debugging port yet.
		}
		await new Promise((done) => setTimeout(done, 250));
	}
	throw new Error(`chrome devtools endpoint not found on port ${port}`);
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

const read = async (expression) => (await send('Runtime.evaluate', { returnByValue: true, expression })).result.value;

await send('Page.enable');
// У домена Input нет метода enable — события просто доставляются, и раньше щуп спотыкался именно здесь.
await send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 2, mobile: true });
await send('Emulation.setTouchEmulationEnabled', { enabled: true, maxTouchPoints: 1 });
await send('Page.navigate', { url });
await new Promise((done) => setTimeout(done, 12000));

// Счётчик вешается в фазе захвата, чтобы видеть и то, что получила страница, и то, что в ней обработано.
await send('Runtime.evaluate', { expression: `(() => {
	const canvas = document.querySelector('#scene canvas');
	window.__moves = 0;
	window.__samples = 0;
	canvas.addEventListener('pointermove', (event) => {
		window.__moves++;
		window.__samples += event.getCoalescedEvents ? event.getCoalescedEvents().length : 0;
	}, true);
})()` });

const geometry = await read(`(() => {
	const canvas = document.querySelector('#scene canvas');
	const box = canvas.getBoundingClientRect();
	return JSON.stringify({ action: getComputedStyle(canvas).touchAction,
		x: Math.round(box.left + box.width / 2), y: Math.round(box.top + box.height / 2),
		pose: document.documentElement.dataset.pose, scroll: window.scrollY });
})()`);
const start = JSON.parse(geometry);
console.log(`touch-action=${start.action} · поза до ${start.pose} · прокрутка до ${start.scroll}`);

// Жест пальцем: старт, столько шагов по 10 px, сколько нужно для пути, и конец. Шаги идут без пауз —
// именно так палец и успевает нарисовать несколько точек между кадрами.
const steps = travel / 10;
await send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: start.x, y: start.y }] });
for (let step = 1; step <= steps; step++) {
	await send('Input.dispatchTouchEvent',
		{ type: 'touchMove', touchPoints: [{ x: start.x + step * 10, y: start.y }] });
}
await send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
await new Promise((done) => setTimeout(done, 600));

const afterTouch = JSON.parse(await read(`(() => JSON.stringify({
	pose: document.documentElement.dataset.pose, scroll: window.scrollY,
	moves: window.__moves, samples: window.__samples }))()`));
// Поза хранится в радианах «тангаж,рыскание». Считается прирост от предыдущего жеста, а не абсолютный
// угол: иначе строка про палец показывает состояние модели, и сравнить палец с мышью по ней нельзя.
const yaw = (pose) => Number(pose.split(',')[1]);
const turn = (from, to) => (yaw(to) - yaw(from)) * 180 / Math.PI;
const perPixel = (degrees, px) => (degrees / px).toFixed(3);
const fingerTurn = turn(start.pose, afterTouch.pose);
console.log(`палец: событий ${afterTouch.moves}, точек в них ${afterTouch.samples}, `
	+ `поворот ${fingerTurn.toFixed(1)}° (${perPixel(fingerTurn, travel)}°/px) на ${travel} px, `
	+ `страница сдвинулась на ${afterTouch.scroll - start.scroll} px`);

// Мышь тем же путём: если палец и мышь дают разный поворот при одном и том же пути, значит часть пути
// жеста страница не увидела.
await send('Input.dispatchMouseEvent',
	{ type: 'mousePressed', x: start.x, y: start.y, button: 'left', buttons: 1, clickCount: 1 });
for (let step = 1; step <= steps; step++) {
	await send('Input.dispatchMouseEvent',
		{ type: 'mouseMoved', x: start.x + step * 10, y: start.y, button: 'left', buttons: 1 });
}
await send('Input.dispatchMouseEvent',
	{ type: 'mouseReleased', x: start.x + travel, y: start.y, button: 'left', buttons: 0, clickCount: 1 });
await new Promise((done) => setTimeout(done, 600));

const afterMouse = JSON.parse(await read(`(() => JSON.stringify({
	pose: document.documentElement.dataset.pose, scroll: window.scrollY }))()`));
const mouseTurn = turn(afterTouch.pose, afterMouse.pose);
console.log(`мышь: поворот ${mouseTurn.toFixed(1)}° (${perPixel(mouseTurn, travel)}°/px) на ${travel} px`
	+ ` · палец и мышь разошлись на ${Math.abs(fingerTurn - mouseTurn).toFixed(1)}°`);

// Второй палец не должен утаскивать модель: та же процедура, но жест начинается двумя касаниями.
const second = JSON.parse(await read(`(() => {
	const canvas = document.querySelector('#scene canvas');
	window.__moves = 0;
	const box = canvas.getBoundingClientRect();
	return JSON.stringify({ x: Math.round(box.left + box.width / 2), y: Math.round(box.top + box.height / 2),
		pose: document.documentElement.dataset.pose });
})()`));
await send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: second.x, y: second.y }] });
await send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [
	{ x: second.x, y: second.y }, { x: second.x + 40, y: second.y + 40 }] });
for (let step = 1; step <= steps / 2; step++) {
	await send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [
		{ x: second.x + step * 10, y: second.y }, { x: second.x + 40, y: second.y + 40 }] });
}
await send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [{ x: second.x + 40, y: second.y + 40 }] });
await send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
await new Promise((done) => setTimeout(done, 600));
const afterSecond = JSON.parse(await read(`(() => JSON.stringify({
	pose: document.documentElement.dataset.pose, moves: window.__moves }))()`));
// Второй палец не должен добавлять своего вращения: темп за пиксель пути остаётся тем же, что у одного
// пальца, — значит крутит первая точка, а вторая просто легла рядом и не утащила модель.
const secondTurn = turn(second.pose, afterSecond.pose);
const rate = travel / 2;
console.log(`второй палец: ${secondTurn.toFixed(1)}° на ${rate} px`
	+ ` · темп ${perPixel(secondTurn, rate)}°/px против ${perPixel(fingerTurn, travel)}°/px`);

const drift = afterTouch.scroll - start.scroll;
const sameHands = Math.abs(fingerTurn - mouseTurn) < 0.5;
const sameRate = Math.abs(secondTurn / rate - fingerTurn / travel) < 0.05;
console.log(sameHands && drift === 0 && sameRate
	? 'ЖЕСТ ВЕРНО: палец и мышь крутят одинаково, страница под пальцем не уезжает, второй палец вращения не добавляет'
	: 'ЖЕСТ РАЗБИРАТЬ: смотри числа выше');

socket.close();
browser.kill();
