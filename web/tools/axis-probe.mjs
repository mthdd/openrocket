// Куда смотрит нос: у какой границы оси лежит геометрия носового обтекателя, а у какой — ступени.
// Ответ /api/mesh — большой-endianовый двоичный ряд ("ORM1", counts, границы, позиции, нормали,
// индексы), поэтому координаты читаются DataView-ем, а не JSON.
const tree = await (await fetch('http://127.0.0.1:8081/api/tree')).json();
const body = await (await fetch('http://127.0.0.1:8081/api/mesh')).arrayBuffer();
const view = new DataView(body);
const vertexCount = view.getInt32(4);
const indexCount = view.getInt32(8);
const boundsMin = [0, 1, 2].map((i) => view.getFloat32(12 + i * 4));
const boundsMax = [0, 1, 2].map((i) => view.getFloat32(24 + i * 4));
const axis = (index) => view.getFloat32(36 + index * 12);
console.log(`вершин ${vertexCount} · индексов ${indexCount} · ось ${boundsMin[0].toFixed(1)}…${boundsMax[0].toFixed(1)}`);
for (const part of tree.parts) {
	if (!part.slices.length || part.depth > 2) {
		continue;
	}
	let sum = 0;
	let count = 0;
	for (const [start, vertices] of part.slices) {
		for (let i = start; i < start + vertices; i++) {
			sum += axis(i);
			count++;
		}
	}
	console.log(`${'  '.repeat(part.depth)}${part.name} · ${part.type} · ступень ${part.stage} · ось по центру ${(sum / count).toFixed(1)}`);
}
