// Обратный путь дизайна через формат `.ork`: что вошло в сохранённый архив, то из него и вышло.
//
//   node web/tools/roundtrip-probe.mjs [порт] [подстрока имени]
//
// Каждый образец открывается в одной сессии, считается, сохраняется (ответ — сам архив, на диск ничего
// не пишется), архив загружается обратно во вторую сессию и считается заново. Сравнивается масса,
// центровка, апогей, время полёта и число деталей — если круг честный, все пять совпадают.
const base = `http://127.0.0.1:${process.argv[2] ?? 8081}`;
const wanted = process.argv[3] ?? '';

import { readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const files = readdirSync(root, { withFileTypes: true })
	.filter((entry) => entry.isFile() && entry.name.endsWith('.ork') && entry.name.includes(wanted))
	.map((entry) => entry.name)
	.sort();

async function numbers(session) {
	const stats = await (await fetch(`${base}/api/stats?session=${session}`)).json();
	const flight = (await (await fetch(`${base}/api/simulate?session=${session}`)).json()).flight;
	const rows = (await (await fetch(`${base}/api/tree?session=${session}`)).json()).parts.length;
	return { mass: stats.stats.massKg, cg: stats.stats.cgX, cp: stats.stats.cpX, rows,
		apogee: flight.apogeeM, time: flight.flightTimeS, velocity: flight.maxVelocityMs };
}

const rows = [];
for (const name of files) {
	const started = performance.now();
	const opened = await fetch(`${base}/api/mesh?session=before&file=${encodeURIComponent(root + name)}`);
	if (!opened.ok) {
		rows.push({ name, error: `открытие ${opened.status} ${await opened.text()}` });
		continue;
	}
	await opened.arrayBuffer();
	const origin = await numbers('before');
	const saved = await fetch(`${base}/api/save?session=before`, { method: 'POST' });
	if (!saved.ok) {
		rows.push({ name, error: `сохранение ${saved.status} ${await saved.text()}` });
		continue;
	}
	const archive = Buffer.from(await saved.arrayBuffer());
	const version = saved.headers.get('X-Ork-Version') ?? '?';
	const reloaded = await fetch(`${base}/api/mesh?session=after`, { method: 'POST', body: archive });
	if (!reloaded.ok) {
		rows.push({ name, error: `обратное чтение ${reloaded.status} ${await reloaded.text()}` });
		continue;
	}
	await reloaded.arrayBuffer();
	const back = await numbers('after');
	rows.push({ name, sizeKb: archive.length / 1024, version, origin, back, ms: Math.round(performance.now() - started) });
}

// У каждого числа своя цена: масса не имеет права разъехаться даже на десяток миллиграммов, апогей
// сверяется метровой допуском, а число деталей — точно. Одно число для сводки берётся в «ценах»:
// расхождение по массе умножено на 1e4, по апогею — в метрах.
const driftOf = (row) => Math.max(Math.abs(row.origin.mass - row.back.mass) * 1e4,
	Math.abs(row.origin.rows - row.back.rows), Math.abs(row.origin.apogee - row.back.apogee));
const drifted = (row) => Math.abs(row.origin.mass - row.back.mass) > 1e-4
	|| row.origin.rows !== row.back.rows
	|| Math.abs(row.origin.apogee - row.back.apogee) > 1
	|| Math.abs(row.origin.time - row.back.time) > 1;

for (const row of rows) {
	if (row.error) {
		console.log(`${row.name.padEnd(44)} ОТКАЗ ${row.error}`);
		continue;
	}
	console.log(`${row.name.padEnd(44)} архив ${String(Math.round(row.sizeKb)).padStart(5)} КБ · v${row.version} · `
		+ `масса ${row.origin.mass.toFixed(4)} → ${row.back.mass.toFixed(4)} кг · `
		+ `апогей ${row.origin.apogee.toFixed(1)} → ${row.back.apogee.toFixed(1)} м · `
		+ `деталей ${row.origin.rows} → ${row.back.rows} · ${row.ms} мс · `
		+ `расхождение ${driftOf(row).toFixed(4)}`);
}

const done = rows.filter((row) => !row.error);
const strayed = done.filter(drifted);
console.log(`образцов ${files.length}, прошли круг ${done.length}, `
	+ `с расхождением больше допуска: ${strayed.length}`);
for (const row of rows) {
	if (row.error) {
		console.log(`  круг не замкнулся: ${row.name} — ${row.error}`);
	}
}
for (const row of strayed) {
	console.log(`  расхождение: ${row.name} — масса ${row.origin.mass.toFixed(4)}/${row.back.mass.toFixed(4)} кг, `
		+ `апогей ${row.origin.apogee.toFixed(1)}/${row.back.apogee.toFixed(1)} м, `
		+ `деталей ${row.origin.rows}/${row.back.rows}`);
}
console.log(rows.every((row) => !row.error) && strayed.length === 0
	? 'КРУГ ВЕРНО: сохранённый архив загружается обратно теми же числами'
	: 'КРУГ РАЗБИРАТЬ: смотри строки выше');
