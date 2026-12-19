// Что панель показывает про одну деталь и что из этого реально меняется.
//   node web/tools/panel-probe.mjs [порт] [подстрока имени] [поле=значение ...]
// Без поля=значение печатает поля; с ними меняет каждое и печатает, что ядро сохранило.
const base = `http://127.0.0.1:${process.argv[2] ?? 8081}`;
const wanted = process.argv[3] ?? 'Nose Cone';
const edits = process.argv.slice(4);

const tree = await (await fetch(`${base}/api/tree`)).json();
const node = (tree.parts ?? tree.rows ?? []).find((row) => row.name.includes(wanted));
if (!node) {
	console.log(`в дереве нет детали с именем «${wanted}»`);
	process.exit(1);
}

async function panel(edit) {
	const query = `component=${encodeURIComponent(node.id)}${
		edit ? `&name=${encodeURIComponent(edit[0])}&value=${encodeURIComponent(edit[1])}` : ''}`;
	const answer = await (await fetch(`${base}/api/component?${query}`)).json();
	return answer.component ?? answer;
}

function print(fields) {
	console.log(`${node.name} (${node.type})`);
	for (const field of fields) {
		let line = `  ${field.label} [${field.kind}] ${field.value}${field.unit ?? ''}`;
		if (field.options) {
			const chosen = field.options.find((pair) => pair[0] === field.value);
			line += ` из ${field.options.length}, выбрано «${chosen ? chosen[1] : '?'}»`;
		}
		console.log(line);
	}
}

print((await panel()).fields);
for (const entry of edits) {
	const edit = entry.split(/=(.*)/s);
	const before = `${edit[0]} := ${edit[1]}`;
	const fields = (await panel(edit)).fields;
	if (!fields) {
		console.log(`${before} -> нет полей в ответе`);
		continue;
	}
	console.log(before);
	print(fields);
}
