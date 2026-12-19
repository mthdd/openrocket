// Все образцы `.ork` из корня через сервер: открывается ли файл, сколько весит меш и что считает полёт.
//
//   node web/tools/samples-probe.mjs [порт] [подстрока имени]
//
// Файлы берутся в алфавитном порядке, каждый открывается в одной и той же сессии щупа — сервер держит
// один дизайн на окно, и следующий файл перезаписывает предыдущий. Печатается по строке на файл и итог:
// сколько дизайнов открылось, сколько долетело до чисел, и что упало.
const base = `http://127.0.0.1:${process.argv[2] ?? 8081}`;
const wanted = process.argv[3] ?? '';

import { readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const files = readdirSync(root, { withFileTypes: true })
	.filter((entry) => entry.isFile() && entry.name.endsWith('.ork') && entry.name.includes(wanted))
	.map((entry) => entry.name)
	.sort();

const rows = [];
for (const name of files) {
	const started = performance.now();
	const mesh = await fetch(`${base}/api/mesh?session=sweep&file=${encodeURIComponent(root + name)}`);
	const meshMs = Math.round(performance.now() - started);
	if (!mesh.ok) {
		rows.push({ name, error: `${mesh.status} ${await mesh.text()}`, meshMs });
		continue;
	}
	const bytes = (await mesh.arrayBuffer()).byteLength;
	// Content-Length это размер на проводе: с gzip он меньше, и именно его платит телефон.
	const wire = Number(mesh.headers.get('content-length')) || bytes;
	const packed = mesh.headers.get('content-encoding') === 'gzip';
	const stats = await (await fetch(`${base}/api/stats?session=sweep`)).json();
	const flight = await (await fetch(`${base}/api/simulate?session=sweep`)).json();
	// /api/stats отвечает обёрткой: числа лежат в блоке stats, ряды размеров и истории — рядом с ним.
	const numbers = stats.stats ?? stats;
	const report = flight.flight ?? flight;
	rows.push({
		name, meshMs, bytes, wire, packed,
		massKg: numbers.massKg, apogeeM: report.apogeeM, flightTimeS: report.flightTimeS,
		branches: report.branches, warnings: report.warnings ?? [], totalMs: Math.round(performance.now() - started),
	});
}

const number = (value, digits = 1) => (value === undefined || value === null ? '?' : value.toFixed(digits));
const kilo = (bytes) => String(Math.round(bytes / 1024)).padStart(6);
for (const row of rows) {
	if (row.error) {
		console.log(`${row.name.padEnd(44)} ОТКАЗ ${row.error} (${row.meshMs} мс)`);
		continue;
	}
	console.log(`${row.name.padEnd(44)} ${kilo(row.bytes)} КБ меша`
		+ (row.packed ? ` → ${kilo(row.wire)} КБ по проводам` : ' · без сжатия')
		+ ` · ${String(row.meshMs).padStart(5)} мс · масса ${number(row.massKg, 3)} кг · `
		+ `апогей ${number(row.apogeeM, 1)} м · ${number(row.flightTimeS, 1)} с · ветвей ${row.branches} · `
		+ `предупреждений ${row.warnings.length} · всего ${row.totalMs} мс`);
}

const opened = rows.filter((row) => !row.error);
const flown = opened.filter((row) => row.apogeeM > 0);
const warned = opened.filter((row) => row.warnings.length > 0);
const staged = opened.filter((row) => row.branches > 1);
const masses = opened.map((row) => row.massKg).filter((value) => typeof value === 'number').sort((a, b) => a - b);
const slowest = opened.slice().sort((a, b) => b.totalMs - a.totalMs)[0];
console.log(`образцов ${files.length}, открылось ${opened.length}, посчиталось ${flown.length}, `
	+ `со ступенями ${staged.length}, с предупреждениями ${warned.length}`);
if (masses.length > 0) {
	console.log(`стартовая масса от ${masses[0].toFixed(3)} до ${masses[masses.length - 1].toFixed(3)} кг`);
}
const rawTotal = opened.reduce((sum, row) => sum + row.bytes, 0);
const wireTotal = opened.reduce((sum, row) => sum + row.wire, 0);
console.log(`меша ${kilo(rawTotal)} КБ внутри против ${kilo(wireTotal)} КБ по проводам, `
	+ `сжато ответов: ${opened.filter((row) => row.packed).length}`);
if (slowest) {
	console.log(`дольше всех ${slowest.name} — ${slowest.totalMs} мс, меш ${Math.round(slowest.bytes / 1024)} КБ`);
}
for (const row of warned) {
	console.log(`  ${row.name}: ${row.warnings.join(' | ')}`);
}
for (const row of rows) {
	if (row.error) {
		console.log(`  не открылся: ${row.name} — ${row.error}`);
	}
}
