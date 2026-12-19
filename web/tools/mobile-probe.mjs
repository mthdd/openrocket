// Measure the page at a real phone viewport over CDP: `--window-size` alone does not change
// clientWidth in headless Chrome, and a "mobile" run that measures 1440 px proves nothing.
//
//   node web/tools/mobile-probe.mjs [url] [width] [height]
//
// Prints the viewport, then the width each row of the page actually took and how far past the right
// edge it reached — the row whose `over` is positive is what drags the page into horizontal scroll.
const chrome = process.env.CHROME || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const url = process.argv[2] || 'http://127.0.0.1:8081/';
const width = Number(process.argv[3] || 430);
const height = Number(process.argv[4] || 940);
const port = 9333;

// Место пропущенного аргумента пишется как "-": иначе он остаётся правдивым значением, и ветка
// срабатывает на нём — как сработала ветка дизайна на поиске имени, содержащего дефис.
const dash = (value) => (value === '-' ? '' : value);

import { spawn } from 'node:child_process';

const browser = spawn(chrome, ['--headless=new', '--disable-gpu', '--hide-scrollbars',
	`--remote-debugging-port=${port}`, '--window-size=1400,1000', 'about:blank'], { stdio: 'ignore' });

const waitFor = async (what, attempts = 60) => {
	for (let attempt = 0; attempt < attempts; attempt++) {
		try {
			const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
			const found = targets.find(what);
			if (found) {
				return found;
			}
		} catch {
			// Chrome has not opened the debugging port yet.
		}
		await new Promise((done) => setTimeout(done, 250));
	}
	throw new Error('chrome devtools endpoint not found');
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

await send('Page.enable');
await send('Emulation.setDeviceMetricsOverride',
	{ width, height, deviceScaleFactor: 2, mobile: true });
await send('Page.navigate', { url });
// The page loads three.js from a CDN and then asks the server for mesh, statics and a flight.
await new Promise((done) => setTimeout(done, 12000));

const expression = `(() => {
		const de = document.documentElement;
		const ids = ['status', 'controls', 'stats', 'main', 'tree', 'scene', 'figure', 'figure-caption',
			'params', 'sims', 'trajectory', 'trajectory-caption', 'flight', 'conditions'];
		const rows = ids.map((id) => {
			const element = document.getElementById(id);
			if (!element) {
				return [id, 'нет'];
			}
			const box = element.getBoundingClientRect();
			return [id, Math.round(box.width), element.scrollWidth, Math.round(box.right),
				Math.round(box.right - de.clientWidth)];
		});
		return JSON.stringify({ viewport: [de.clientWidth, de.scrollWidth],
			address: window.location.search,
			// Статус читается целиком: суффиксы про формат и про чужие окна как раз влезают в конец строки,
			// и срез в 60 символов их отрезал, оставляя иллюзию «а формат-то не показан».
			status: document.getElementById('status').textContent.slice(0, 240),
			// Строка статики целиком: в ней же теперь лежат предупреждения ядра о прочитанном файле.
			stats: document.getElementById('stats').textContent.replace(/\s+/g, ' ').trim(),
			controls: document.getElementById('controls').textContent.replace(/\s+/g, ' ').trim(),
			// Значения полей, а не только подписи: "10" в поле после правки — это то, что осталось в ядре.
			params: Array.from(document.querySelectorAll('#params label')).map((label) => {
				const field = label.querySelector('input, select');
				return label.querySelector('span').textContent + '='
					+ (field ? field.value : label.querySelector('output').textContent);
			}).join(' · ') + ' || ' + Array.from(document.querySelectorAll('#params button'))
					.map((button) => button.textContent).join(','),
			flight: document.getElementById('flight').textContent.replace(/\s+/g, ' ').trim().slice(0, 120),
			// 2D-схема: её числа сверяются с числами сервера, а не с картинкой. Подпись — тот же текст,
			// что видит человек, поэтому проверять приходится именно его.
			figure: (document.getElementById('figure-caption').textContent || 'пусто')
				+ ' || ' + (document.documentElement.dataset.figure || 'нет датасета')
				+ ' || canvas ' + document.getElementById('figure').width + 'x'
				+ document.getElementById('figure').height
				// Силуэт и подсветка выбранной детали проверяются по пикселям: «видно/не видно» на глаз
				// не доказывает, что заливка вообще легла на canvas.
				+ ' || ' + (() => {
					const canvas = document.getElementById('figure');
					const data = canvas.getContext('2d').getImageData(0, 0, canvas.width, canvas.height).data;
					let amber = 0;
					let green = 0;
					for (let i = 0; i < data.length; i += 4) {
						if (data[i + 3] < 200) {
							continue;
						}
						if (data[i] > 120 && data[i] > data[i + 2] + 40 && data[i + 1] < data[i] + 20) {
							amber++;
						} else if (data[i + 1] > data[i] + 10 && data[i + 1] > 90) {
							green++;
						}
					}
					return 'пикселей: корпус ' + green + ', выбрано ' + amber;
				})(),
			// Кнопки отмены: состояние важнее надписи — «отменить» должно становиться активным только тогда,
			// когда на сервере есть что отменять, иначе человек жмёт в пустоту.
			undo: 'отменить=' + (document.getElementById('undo').disabled ? 'нет' : 'да')
				+ '(' + (document.getElementById('undo').title || '—') + ') вернуть='
				+ (document.getElementById('redo').disabled ? 'нет' : 'да')
				+ ' || история: ' + Array.from(document.getElementById('history').options)
					.map((option, index) => (option.selected ? '>' : '') + index + ':' + option.textContent).join(' '),
			// Список дизайнов: сколько их сервер предложил и какой из них помечен открытым.
			examples: (document.getElementById('examples').options.length - 1) + ' опций, поле '
				+ document.getElementById('file').value.length + ' симв, выбрано '
				+ (document.getElementById('examples').value ?
					document.getElementById('examples').value.split(/[\\/]/).pop() : 'ничего'),
			// Линейка пролёта: что она показывает, до какого времени её можно двигать и как подписана
			// кнопка — по ней видно, что пролёт идёт, а не стоит.
			flightplay: document.getElementById('flyreadout').textContent
				+ ' || ползунок ' + document.getElementById('flytime').value + '/'
				+ document.getElementById('flytime').max
				+ ' || кнопка «' + document.getElementById('fly').textContent + '»'
				+ (document.getElementById('fly').disabled ? ' выключена' : '')
				// Пролёт в 3D: режим, сжатие высоты и куда встал ракета, — числа, а не картинка.
				+ ' || 3D ' + (document.getElementById('scene').dataset.flight || 'нет')
				+ ' · высота ' + (document.getElementById('flyreadout').dataset.height ?? '—')
				+ ' м · наклон ' + (document.getElementById('flyreadout').dataset.tilt ?? '—') + '°'
				+ ' || метки ' + (document.getElementById('scene').dataset.markers || 'нет')
				// Отделившаяся ступень: по этой строке видно, что пролёт знает, какая ступень и когда
				// отцепилась, а не рисует ракету склеенной до самой земли.
				+ ' || ступени ' + (document.getElementById('scene').dataset.stages || 'нет')
				// Купол: раскрыт ли уже в этом моменте пролёта — по той же секунде, что у события.
				+ ' || купол ' + (document.getElementById('scene').dataset.chute || 'нет'),
			// Выгрузка пролёта: число строк в ряду и что дала последняя кнопка — файл из тех же точек.
			csv: document.getElementById('flycsv').dataset.rows + ' строк · '
				+ (document.getElementById('flycsv').dataset.exported ?? 'не выгружено')
				+ (document.getElementById('flycsv').disabled ? ' · выключена' : ''),
			// Подпись под графиком: по ней видно, объясняет ли страница свои упрощения в пролёте в 3D.
			caption: document.getElementById('trajectory-caption').textContent.replace(/\s+/g, ' ').trim(),
			// Список симуляций читается как таблица: сколько строк, какая выбрана и какие числа в ней
			// сидят — по ним видно, что выбор строки действительно меняет пролёт, а не подсветку.
			sims: Array.from(document.querySelectorAll('#sims tbody tr')).map((row, index) =>
				(row.className === 'selected' ? '*' : '') + Array.from(row.children)
					.map((cell) => cell.textContent).join('|')).join(' ~ '),
			// Галки условий выбранной строки: по ним видно, читает ли редактор условий то, что задал,
			// а не рисует ли всегда одно и то же.
			switches: Array.from(document.querySelectorAll('#conditions input[type="checkbox"]'))
				.map((box) => (box.checked ? 'вкл' : 'выкл')).join(' '),
			// Полотно пролёта обязано помещаться в свой контейнер: на узком экране оно вылезало за нижний
			// край сцены и рисовало модель поверх панели параметров.
			sceneview: (() => {
				const box = document.getElementById('scene');
				const canvas = box.querySelector('canvas');
				if (!canvas) {
					return 'полотна нет';
				}
				const sceneRect = box.getBoundingClientRect();
				const canvasRect = canvas.getBoundingClientRect();
				return 'сцена ' + Math.round(sceneRect.height) + ' · полотно ' + Math.round(canvasRect.height)
					+ ' · полотна ниже сцены на ' + Math.round(canvasRect.bottom - sceneRect.bottom);
			})(),
			rows });
	})()`;
let probe = await send('Runtime.evaluate', { returnByValue: true, expression });
console.log(probe.result.value);

// The same numbers as a table, so an overflowing row is obvious at a glance.
const parsed = JSON.parse(probe.result.value);
console.log(`viewport ${parsed.viewport[0]} x ${width ? height : 0}, page scrollWidth ${parsed.viewport[1]}`);
console.log(`схема: ${parsed.figure}`);
console.log(`полёт: ${parsed.sceneview}`);
for (const row of parsed.rows) {
	console.log(row === 'нет' ? row : `${String(row[0]).padEnd(20)} width ${String(row[1]).padStart(5)}  right ${String(row[3]).padStart(5)}  over ${String(row[4]).padStart(5)}`);
}

// Шестой аргумент, "Подпись поля=значение": страницу подталкивают так, как это делает палец — полю дают
// значение и посылают change, — а числа после этого приходят с сервера, а не из того, что было набрано.
// Седьмой аргумент — надпись кнопки («Добавить», «Удалить», «Ещё одна симуляция»): кнопка ищется по
// тексту, как её ищет палец, а не по идентификатору, и результат читается на странице, а не в ответе
// сервера. Нажимается раньше правки: вторая строка списка появляется именно затем, чтобы её править.
const press = dash(process.argv[7]);
if (press) {
	const clicked = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const wanted = ${JSON.stringify(press)};
		for (const button of document.querySelectorAll('#params button, #sims button')) {
			if (button.textContent === wanted) {
				button.click();
				return 'нажал ' + wanted;
			}
		}
		return 'нет кнопки ' + wanted;
	})()` });
	console.log(clicked.result.value);
	await new Promise((done) => setTimeout(done, 9000));
	const pressed = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после: ${pressed.params} | ${pressed.sims} | ${pressed.status}`);
}

// Шестой аргумент, "Подпись поля=значение": страницу подталкивают так, как это делает палец — полю дают
// значение и посылают change, — а числа после этого приходят с сервера, а не из того, что было набрано.
const edit = dash(process.argv[6]);
if (edit) {
	const [caption, ...rest] = edit.split('=');
	const value = rest.join('=');
	const typed = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const wanted = ${JSON.stringify(caption)};
		for (const label of document.querySelectorAll('#params label, #conditions label')) {
			const input = label.querySelector('input, select');
			// Подпись панели лежит в span, подпись условия — текстом метки: щуп обязан находить и то, и другое.
			const captionText = (label.querySelector('span') || label).textContent;
			if (input && captionText.startsWith(wanted)) {
				// Галка не слушается value: страница читает checked, и щуп обязан поступать так же.
				if (input.type === 'checkbox') {
					input.checked = ${JSON.stringify(value)} === 'true' || ${JSON.stringify(value)} === 'on';
				} else {
					input.value = ${JSON.stringify(value)};
				}
				input.dispatchEvent(new Event('change', { bubbles: true }));
				return 'правю ' + wanted + ' = ' + ${JSON.stringify(value)};
			}
		}
		return 'нет поля ' + wanted + ' в панели';
	})()` });
	console.log(typed.result.value);
	// Правка стоит сетки, дерева и симуляции, поэтому ответ не мгновенный.
	await new Promise((done) => setTimeout(done, 9000));
	const after = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после: ${after.params} | ${after.sims} | ${after.status}`);
}

// Восьмой аргумент — номер строки списка симуляций: клик по строке, как его делает палец, а не вызов
// API, поэтому проверяется и сам обработчик на странице, и то, какие числа оказались в таблице после.
const pick = dash(process.argv[8]);
if (pick) {
	const chosen = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const lines = document.querySelectorAll('#sims tbody tr');
		const wanted = Number(${JSON.stringify(pick)});
		if (!lines[wanted]) {
			return 'нет строки ' + wanted + ' из ' + lines.length;
		}
		lines[wanted].click();
		return 'клик по строке ' + wanted + ' из ' + lines.length;
	})()` });
	console.log(chosen.result.value);
	await new Promise((done) => setTimeout(done, 9000));
	const picked = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после: ${picked.sims} | ${picked.status}`);
}

// Девятый аргумент — кнопка в шапке (`undo`, `redo`): её состояние до и после изменения показывает, что
// страница знает про историю, а не просто ждёт, пока её нажмут.
const header = dash(process.argv[9]);
if (header) {
	const pressed = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const button = document.getElementById(${JSON.stringify(header)});
		if (!button) {
			return 'нет кнопки ' + ${JSON.stringify(header)};
		}
		const before = button.disabled;
		button.click();
		return 'нажал ' + ${JSON.stringify(header)} + ', до нажатия ' + (before ? 'неактивна' : 'активна');
	})()` });
	console.log(pressed.result.value);
	await new Promise((done) => setTimeout(done, 9000));
	const after = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после: ${after.undo} | ${after.params} | ${after.flight} | ${after.status}`);
	// Тот же запрос из самого браузера: если заголовок виден здесь, но его нет в статусе, значит страница
	// крутит старый app.js, а не сервер его не отдаёт.
	const seen = await send('Runtime.evaluate', {
		returnByValue: true,
		awaitPromise: true,
		expression: `fetch('/api/save?probe=1', { method: 'POST' })
			.then((response) => 'из браузера: версия=' + response.headers.get('X-Ork-Version')
				+ ' окон=' + response.headers.get('X-Ork-Viewers'))`
	});
	console.log(seen.result.value);
}

// Десятый аргумент — часть имени дизайна из списка: палец выбирает его из предложения сервера, а не
// печатает путь, и после выбора на странице должны появиться числа нового файла.
const example = dash(process.argv[10]);
if (example) {
	const chosen = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const wanted = ${JSON.stringify(example)};
		const select = document.getElementById('examples');
		const option = Array.from(select.options).find((item) =>
			item.value && item.textContent.includes(wanted));
		if (!option) {
			return 'нет дизайна с именем, содержащим ' + wanted + ' (опций ' + (select.options.length - 1) + ')';
		}
		select.value = option.value;
		select.dispatchEvent(new Event('change', { bubbles: true }));
		return 'выбираю ' + option.textContent;
	})()` });
	console.log(chosen.result.value);
	// Другой дизайн — это сетка, дерево, статика и пролёт заново.
	await new Promise((done) => setTimeout(done, 12000));
	const after = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после: ${after.examples} | ${after.status}`);
}

// Одиннадцатый аргумент — клавиша, нажимаемая с Ctrl (например, `z`): проверяется обработчик
// клавиатуры, а не кнопка, поэтому событие посылается через CDP, как его посылает браузер.
const key = dash(process.argv[11]);
if (key) {
	const before = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`до клавиши: ${before.undo} | ${before.params}`);
	const press = { key, code: 'Key' + key.toUpperCase(),
		windowsVirtualKeyCode: key.toUpperCase().charCodeAt(0), modifiers: 2 };
	await send('Input.dispatchKeyEvent', { type: 'keyDown', ...press });
	await send('Input.dispatchKeyEvent', { type: 'keyUp', ...press });
	await new Promise((done) => setTimeout(done, 9000));
	const after = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после Ctrl+${key}: ${after.undo} | ${after.params} | ${after.status}`);
}

// Двенадцатый аргумент — куда тыкнуть в схему, доля её ширины и высоты: «0.55,0.5». Проверяется, что
// клик по схеме выбирает деталь и что выбор доходит до панели и адреса, а не остаётся подсветкой.
const figurePoint = dash(process.argv[12]);
if (figurePoint) {
	const [fx, fy] = figurePoint.split(',').map(Number);
	const clicked = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const canvas = document.getElementById('figure');
		const box = canvas.getBoundingClientRect();
		canvas.dispatchEvent(new MouseEvent('click', { bubbles: true,
			clientX: box.left + box.width * ${fx}, clientY: box.top + box.height * ${fy} }));
		return 'клик по схеме ${fx},${fy}';
	})()` });
	console.log(clicked.result.value);
	// Выбор детали стоит ответа сервера: панель параметров читается с него.
	await new Promise((done) => setTimeout(done, 4000));
	const after = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после клика: ${after.figure} | ${after.params} | ${after.address}`);
}

// Четырнадцатый аргумент — «on» или «off»: галка пролёта в 3D нажимается до проверки, как её нажимает
// палец, а не выставляется из кода страницы.
const three = dash(process.argv[14]);
if (three) {
	const toggled = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const box = document.getElementById('fly3d');
		if (!box) {
			return 'нет галки 3D';
		}
		box.checked = ${three === 'on'};
		box.dispatchEvent(new Event('change', { bubbles: true }));
		return 'галка 3D ' + (box.checked ? 'включена' : 'выключена');
	})()` });
	console.log(toggled.result.value);
	await new Promise((done) => setTimeout(done, 1500));
	const viewed = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`включено: ${viewed.flightplay} || подпись: ${viewed.caption}`);
}

// Тринадцатый аргумент — сколько миллисекунд крутить пролёт после «Полёт»: за это время линейка обязана
// уехать с нуля, а кнопка — назваться паузой. Это проверка движения, а не наличия элемента.
const play = dash(process.argv[13]);
if (play) {
	const started = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const button = document.getElementById('fly');
		if (button.disabled) {
			return 'кнопка пролёта выключена';
		}
		button.click();
		return 'пустил пролёт';
	})()` });
	console.log(started.result.value);
	await new Promise((done) => setTimeout(done, Number(play)));
	const playing = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`в полёте: ${playing.flightplay}`);
	await send('Runtime.evaluate', { returnByValue: true,
		expression: `document.getElementById('fly').click()` });
}

// Пятнадцатый аргумент — «csv»: нажать кнопку выгрузки, как её нажимает палец, и прочитать, что
// выгрузилось. Скачанный файл headless Chrome уносит в свой каталог, поэтому проверяется текст,
// который страница ему отдала.
const csv = dash(process.argv[15]);
if (csv) {
	const clicked = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const button = document.getElementById('flycsv');
		if (!button || button.disabled) {
			return 'кнопка CSV недоступна';
		}
		button.click();
		return 'нажал CSV';
	})()` });
	console.log(clicked.result.value);
	await new Promise((done) => setTimeout(done, 800));
	const built = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`выгрузка: ${built.csv}`);
}

// Шестнадцатый аргумент — номер шага: список истории выбирается пальцем и должен не только показывать
// надписи, но и доводить до них, иначе это архив, а не откат.
const step = dash(process.argv[16]);
if (step) {
	const before = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`до перехода: ${before.undo}`);
	const jumped = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const select = document.getElementById('history');
		const wanted = Number(${JSON.stringify(step)});
		const option = Array.from(select.options).find((item) => Number(item.value) === wanted);
		if (!option) {
			return 'нет шага ' + wanted + ' (опций ' + select.options.length + ', выбран «'
				+ select.selectedOptions[0]?.textContent + '»)';
		}
		select.value = String(wanted);
		select.dispatchEvent(new Event('change', { bubbles: true }));
		return 'выбрал «' + option.textContent + '»';
	})()` });
	console.log(jumped.result.value);
	// Откат нескольких шагов идёт однокнопочными запросами, каждый — пересчёт и сетка.
	await new Promise((done) => setTimeout(done, 12000));
	const after = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после перехода: ${after.undo} | ${after.params} | ${after.flight} | ${after.status}`);
}

// Семнадцатый аргумент — текст второй кнопки: «Ещё одна симуляция», а следом «Выполнить все» — это две
// разные строки таблицы, и проверить надо, что после второй числа есть у обеих, а не у выбранной.
const second = dash(process.argv[17]);
if (second) {
	const clicked = await send('Runtime.evaluate', { returnByValue: true, expression: `(() => {
		const wanted = ${JSON.stringify(second)};
		for (const button of document.querySelectorAll('#params button, #sims button')) {
			if (button.textContent === wanted) {
				button.click();
				return 'нажал ' + wanted;
			}
		}
		return 'нет кнопки ' + wanted;
	})()` });
	console.log(clicked.result.value);
	// Каждая строка считается своим пролётом, поэтому ждать приходится дольше одного ответа.
	await new Promise((resolve) => setTimeout(resolve, 14000));
	const pressed = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
	console.log(`после: ${pressed.sims} || галки: ${pressed.switches} || ${pressed.status}`);
}

// Восемнадцатый аргумент — путь к CSV с ветром по высотам: файл отдаётся настоящему полю файла через CDP,
// как его отдаёт человек в проводнике, а не подсовывается странице в обход обработчика.
const windCsv = dash(process.argv[18]);
if (windCsv) {
	await send('DOM.enable');
	const doc = await send('DOM.getDocument', { depth: -1 });
	const found = await send('DOM.querySelector',
		{ nodeId: doc.root.nodeId, selector: '#conditions input[type="file"]' });
	if (!found.nodeId) {
		console.log('нет поля файла ветра по высотам');
	} else {
		await send('DOM.setFileInputFiles', { files: [windCsv], nodeId: found.nodeId });
		console.log('даю файл ' + windCsv);
		// Обработчик change читает файл и просит сервер пересчитать, поэтому ждём ответа сервера.
		await new Promise((resolve) => setTimeout(resolve, 9000));
		const flown = JSON.parse((await send('Runtime.evaluate', { returnByValue: true, expression })).result.value);
		console.log(`после файла: ${flown.status}`);
	}
}

// A screenshot through the same emulation, because the numbers say nothing about what a person sees.
const shot = dash(process.argv[5]);
if (shot) {
	const { readFileSync, writeFileSync } = await import('node:fs');
	const image = await send('Page.captureScreenshot', { format: 'png' });
	writeFileSync(shot, Buffer.from(image.data, 'base64'));
	console.log(`screenshot ${shot} (${readFileSync(shot).length} bytes)`);
}

socket.close();
browser.kill();
