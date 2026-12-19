// Куда попадает переход по истории и сколько запросов он стоит против шагов по одному.
//   node web/tools/history-probe.mjs [порт] [длина корпуса, м ...]
// Без длин берутся три заведомо разных, чтобы шагов истории стало видно.
const base = `http://127.0.0.1:${process.argv[2] ?? 8081}`;
const values = process.argv.length > 3 ? process.argv.slice(3) : ['0.30', '0.25', '0.20'];

async function post(path) {
	const started = performance.now();
	const response = await fetch(`${base}${path}`, { method: 'POST' });
	const text = await response.text();
	const millis = Math.round(performance.now() - started);
	return { status: response.status, millis, answer: response.ok ? JSON.parse(text) : null, text };
}

const massOf = (answer) => answer.stats.massKg;
const appliedOf = (answer) => answer.undo.applied;
const grams = (answer) => (massOf(answer) * 1000).toFixed(2);

// Первый запрос заодно поднимает дизайн по умолчанию: сервер открывает его и отвечает состоянием истории.
const origin = await post('/api/undo?to=0');
console.log(`открыто: строк ${origin.answer.undo.steps.length}, применено ${appliedOf(origin.answer)}, масса ${grams(origin.answer)} г`);

let newest = origin.answer;
for (const value of values) {
	const changed = (await post(`/api/param?name=bodyTubeLength&value=${value}`)).answer;
	newest = changed;
	console.log(`корпус ${value} м → применено ${appliedOf(changed)}, масса ${grams(changed)} г`);
}

const back = await post('/api/undo?to=0&component=');
console.log(`одним запросом к строке 0: ${back.millis} мс, применено ${appliedOf(back.answer)}, масса ${grams(back.answer)} г`);
const forward = await post(`/api/undo?to=${values.length}&component=`);
console.log(`одним запросом к строке ${values.length}: ${forward.millis} мс, применено ${appliedOf(forward.answer)}, масса ${grams(forward.answer)} г`);

let requests = 0;
let stepped = 0;
let last = forward;
for (let index = 0; index < values.length; index++) {
	const one = await post('/api/undo?component=');
	if (one.status !== 200) {
		break;
	}
	requests++;
	stepped += one.millis;
	last = one;
}
console.log(`по одному шагу: ${requests} запросов, ${stepped} мс, применено ${appliedOf(last.answer)}, масса ${grams(last.answer)} г`);

const bad = await post('/api/undo?to=abc&component=');
console.log(`переход к «abc»: ${bad.status} ${bad.text}`);

// Дизайн строки — это её масса: если переход промахнулся хотя бы на микрограмм, он вернул не то состояние.
const driftBack = Math.abs(massOf(back.answer) - massOf(origin.answer)) * 1000;
const driftTop = Math.abs(massOf(forward.answer) - massOf(newest)) * 1000;
const landed = appliedOf(back.answer) === 0 && appliedOf(forward.answer) === values.length
	&& appliedOf(last.answer) === 0;
console.log(`возврат к исходному ошибся на ${driftBack.toFixed(4)} г, к верхнему — на ${driftTop.toFixed(4)} г`);
console.log(landed && driftBack < 0.0005 && driftTop < 0.0005
	? `ПЕРЕХОД ВЕРНО: один запрос вместо ${requests}, дизайн совпал со строкой`
	: 'ПЕРЕХОД МИМО: смотри числа выше');
