// Дерево до и после копирования и перестановки: какой путь реально заняла копия и сдвинулась ли деталь.
//   node web/tools/tree-probe.mjs [порт] [подстрока имени]
// Дублирует найденную деталь, поднимает её на строку вверх и опускает обратно, печатая порядок детей
// родителя на каждом шаге — по номерам строк видно, что перестановка действительно меняет адреса веток.
const base = `http://127.0.0.1:${process.argv[2] ?? 8081}`;
const wanted = process.argv[3] ?? 'Trapezoidal Fin Set';

async function tree() {
	return (await (await fetch(`${base}/api/tree`)).json()).parts;
}

function branch(parts, id) {
	const parent = id.includes('/') ? id.slice(0, id.lastIndexOf('/')) : '';
	return parts.filter((row) => (row.id.includes('/') ? row.id.slice(0, row.id.lastIndexOf('/')) : '') === parent)
		.map((row) => `${row.id} ${row.name}`).join(' | ');
}

async function post(path, id, extra = '') {
	const answer = await (await fetch(`${base}${path}?component=${encodeURIComponent(id)}${extra}`,
		{ method: 'POST' })).json();
	if (answer.error) {
		throw new Error(answer.error);
	}
	return answer;
}

let parts = await tree();
const node = parts.find((row) => row.name.includes(wanted));
if (!node) {
	console.log(`в дереве нет детали с именем «${wanted}»`);
	process.exit(1);
}
console.log(`было ${parts.length} деталей, ряд родителя: ${branch(parts, node.id)}`);

const copy = await post('/api/duplicate', node.id);
parts = await tree();
console.log(`копия: ${copy.component.id} «${copy.component.name}», деталей ${parts.length}`);
console.log(`ряд родителя: ${branch(parts, node.id)}`);

for (const delta of [-1, 1, -1]) {
	const moved = await post('/api/move', copy.component.id, `&delta=${delta}`);
	parts = await tree();
	console.log(`шаг ${delta}: выбор ${moved.component.id}, ряд родителя: ${branch(parts, moved.component.id)}`);
}

const undo = await post('/api/undo', copy.component.id);
parts = await tree();
console.log(`отмена: ${undo.component ? undo.component.name : 'нет отчёта'}, деталей ${parts.length}`);
