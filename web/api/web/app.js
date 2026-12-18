import * as THREE from 'three';

const statusEl = document.getElementById('status');
const inputEl = document.getElementById('file');
const uploadEl = document.getElementById('upload');
const loadButton = document.getElementById('load');
const saveButton = document.getElementById('save');
const controlsEl = document.getElementById('controls');
const statsEl = document.getElementById('stats');
const sceneEl = document.getElementById('scene');

/** Last answer from /api/stats or /api/param: dimensions the server allows to edit, plus the numbers. */
let report = null;

function setStatus(text, isError = false) {
	statusEl.textContent = text;
	statusEl.classList.toggle('error', isError);
}

const renderer = new THREE.WebGLRenderer({ antialias: true });
// On a 4K panel devicePixelRatio reaches 2 and more; beyond that the extra samples buy nothing
// here and cost fill rate on every frame.
renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
sceneEl.appendChild(renderer.domElement);

const scene = new THREE.Scene();
scene.background = new THREE.Color(0x20252b);

const camera = new THREE.PerspectiveCamera(45, 1, 0.01, 5000);
const pivot = new THREE.Group();
scene.add(pivot);

scene.add(new THREE.HemisphereLight(0xffffff, 0x3f4750, 1.5));
const keyLight = new THREE.DirectionalLight(0xffffff, 2.0);
keyLight.position.set(1, 1.2, 1);
scene.add(keyLight);

let mesh = null;
let distance = 80;
const rotation = { x: -0.2, y: 0.5 };

function applyTransform() {
	pivot.rotation.set(rotation.x, rotation.y, 0);
	camera.position.set(0, 0, distance);
	camera.lookAt(0, 0, 0);
}

function resize() {
	const width = sceneEl.clientWidth || 1;
	const height = sceneEl.clientHeight || 1;
	// updateStyle must stay on: without it the canvas keeps its buffer size as its layout size,
	// so on a scaled display it overflows the page and the window grows a scroll bar.
	renderer.setSize(width, height);
	camera.aspect = width / height;
	camera.updateProjectionMatrix();
	// Written on the document so a headless run can see the layout without evaluating script.
	document.documentElement.dataset.layout =
		`${width}x${height}@${renderer.getPixelRatio().toFixed(2)}`
		+ ` page ${document.documentElement.scrollHeight}/${document.documentElement.clientHeight}`;
}

/** Mesh bodies are big-endian; see MeshServer's class documentation for the layout. */
function parseMesh(buffer) {
	const view = new DataView(buffer);
	const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
	if (magic !== 'ORM1') {
		throw new Error('неизвестный ответ сервера: ' + magic);
	}

	let offset = 4;
	const vertexCount = view.getInt32(offset, false);
	offset += 4;
	const indexCount = view.getInt32(offset, false);
	offset += 4;

	const readFloats = (count) => {
		const values = new Float32Array(count);
		for (let i = 0; i < count; i++) {
			values[i] = view.getFloat32(offset, false);
			offset += 4;
		}
		return values;
	};

	const boundsMin = readFloats(3);
	const boundsMax = readFloats(3);
	const positions = readFloats(vertexCount * 3);
	const normals = readFloats(vertexCount * 3);
	const indices = new Uint32Array(indexCount);
	for (let i = 0; i < indexCount; i++) {
		indices[i] = view.getUint32(offset, false);
		offset += 4;
	}
	// A short read here means the server and this parser disagree about the body layout.
	if (view.byteLength !== offset) {
		throw new Error(`длина ответа ${view.byteLength}, ожидалось ${offset}`);
	}

	return { vertexCount, indexCount, boundsMin, boundsMax, positions, normals, indices };
}

function applyMesh(data) {
	if (mesh) {
		pivot.remove(mesh);
		mesh.geometry.dispose();
		mesh.material.dispose();
	}

	const geometry = new THREE.BufferGeometry();
	geometry.setAttribute('position', new THREE.BufferAttribute(data.positions, 3));
	geometry.setAttribute('normal', new THREE.BufferAttribute(data.normals, 3));
	geometry.setIndex(new THREE.BufferAttribute(data.indices, 1));

	mesh = new THREE.Mesh(geometry, new THREE.MeshStandardMaterial({
		color: 0x9fc7b0,
		metalness: 0.15,
		roughness: 0.65,
		side: THREE.DoubleSide
	}));

	const center = new THREE.Vector3(
		(data.boundsMin[0] + data.boundsMax[0]) / 2,
		(data.boundsMin[1] + data.boundsMax[1]) / 2,
		(data.boundsMin[2] + data.boundsMax[2]) / 2);
	const size = new THREE.Vector3(
		data.boundsMax[0] - data.boundsMin[0],
		data.boundsMax[1] - data.boundsMin[1],
		data.boundsMax[2] - data.boundsMin[2]);

	// A rocket is a thin rod, so fitting the bounds diagonal leaves the frame mostly empty;
	// 1.0 keeps it inside the horizontal field of view while filling a useful part of it.
	distance = Math.max(size.length(), 1);
	mesh.position.copy(center).negate();
	pivot.add(mesh);
	applyTransform();
}

async function fetchMesh(path) {
	// A picked file wins over the text field: the browser cannot know server paths.
	const picked = uploadEl.files[0];
	const response = picked
		? await fetch('/api/mesh', { method: 'POST', body: picked })
		: await fetch(path ? `/api/mesh?file=${encodeURIComponent(path)}` : '/api/mesh');
	if (!response.ok) {
		throw new Error(await response.text());
	}
	return parseMesh(await response.arrayBuffer());
}

async function fetchReport() {
	const response = await fetch('/api/stats');
	if (!response.ok) {
		throw new Error(await response.text());
	}
	return response.json();
}

function millimeters(value) {
	return value === null || value === undefined ? '—' : `${Math.round(value * 1000)} мм`;
}

function statItem(caption, value, isBad = false) {
	const item = document.createElement('span');
	item.append(caption + ' ');
	const number = document.createElement('b');
	number.textContent = value;
	if (isBad) {
		number.classList.add('bad');
	}
	item.append(number);
	return item;
}

function renderStats(answer) {
	statsEl.textContent = '';
	const stats = answer.stats;
	statsEl.append(
		statItem('масса', `${stats.massKg.toFixed(3)} кг`),
		statItem('CG', millimeters(stats.cgX)),
		statItem('CP', millimeters(stats.cpX)),
		statItem('запас', `${millimeters(stats.stabilityMarginM)} · ${stats.stabilityMarginCalibers.toFixed(2)} калибра`,
			!stats.stable),
		statItem('калибр', millimeters(stats.caliberM)));
}

function renderControls(dimensions) {
	controlsEl.textContent = '';
	for (const dimension of dimensions) {
		const label = document.createElement('label');
		const range = document.createElement('input');
		range.type = 'range';
		range.min = dimension.min;
		range.max = dimension.max;
		range.step = (dimension.max - dimension.min) / 200;
		range.value = dimension.value;

		const caption = document.createElement('span');
		const showValue = () => {
			caption.textContent = `${dimension.label} (${dimension.component}): ${Math.round(range.valueAsNumber * 1000)} мм`;
		};
		showValue();

		range.addEventListener('input', showValue);
		range.addEventListener('change', () => applyParam(dimension.name, range.valueAsNumber));

		label.append(range, caption);
		controlsEl.append(label);
	}
}

/** Changes one dimension on the server and redraws everything that depends on it. */
async function applyParam(name, value) {
	const started = performance.now();
	try {
		const response = await fetch(`/api/param?name=${encodeURIComponent(name)}&value=${value}`,
			{ method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		report = await response.json();
		const statsMillis = Math.round(performance.now() - started);

		renderStats(report);
		renderControls(report.dimensions);
		const data = await fetchMesh();
		applyMesh(data);
		setStatus(`${data.vertexCount} вершин / ${data.indexCount / 3} треугольников · `
			+ `статика ${statsMillis} мс · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

async function loadModel(path) {
	loadButton.disabled = true;
	setStatus('загрузка…');
	try {
		const started = performance.now();
		const source = uploadEl.files[0] ? uploadEl.files[0].name : (path || 'путь по умолчанию');
		const data = await fetchMesh(path);
		applyMesh(data);

		report = await fetchReport();
		renderControls(report.dimensions);
		renderStats(report);
		setStatus(`${data.vertexCount} вершин / ${data.indexCount / 3} треугольников · ${source} · `
			+ `${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	} finally {
		loadButton.disabled = false;
	}
}

async function defaultPath() {
	try {
		const text = await (await fetch('/api/health')).text();
		const match = text.match(/^defaultInput=(.*)$/m);
		return match ? match[1].trim() : '';
	} catch (error) {
		return '';
	}
}

/**
 * Dimension names in the page URL are applied after loading, so a modified design is a link too:
 * {@code ?bodyTubeLength=1.5&finSpan=0.2}.
 */
async function applyUrlDimensions(query) {
	if (!report) {
		return;
	}
	for (const dimension of report.dimensions) {
		const value = query.get(dimension.name);
		if (value !== null) {
			await applyParam(dimension.name, Number(value));
		}
	}
}

/** Hands the edited design back to the browser as a .ork download. */
async function saveDesign() {
	saveButton.disabled = true;
	try {
		const response = await fetch('/api/save', { method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		const disposition = response.headers.get('Content-Disposition') || '';
		const name = disposition.match(/filename="?([^";]+)"?/)?.[1] || 'design-web.ork';
		const blob = await response.blob();

		const link = document.createElement('a');
		link.href = URL.createObjectURL(blob);
		link.download = name;
		link.click();
		// Revoking the object URL immediately cancels the download in some browsers.
		setTimeout(() => URL.revokeObjectURL(link.href), 5000);
		setStatus(`сохранено ${name} · ${(blob.size / 1024).toFixed(0)} КБ`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	} finally {
		saveButton.disabled = false;
	}
}

async function main() {
	resize();
	// The controls and the statistics row appear after the first load and take vertical space, so the
	// scene box changes size without the window doing anything.
	new ResizeObserver(resize).observe(sceneEl);

	const canvas = renderer.domElement;
	let dragging = false;
	let lastX = 0;
	let lastY = 0;
	canvas.addEventListener('pointerdown', (event) => {
		dragging = true;
		lastX = event.clientX;
		lastY = event.clientY;
		canvas.setPointerCapture(event.pointerId);
	});
	canvas.addEventListener('pointermove', (event) => {
		if (!dragging) {
			return;
		}
		rotation.y += (event.clientX - lastX) * 0.01;
		rotation.x += (event.clientY - lastY) * 0.01;
		lastX = event.clientX;
		lastY = event.clientY;
		applyTransform();
	});
	canvas.addEventListener('pointerup', () => {
		dragging = false;
	});
	canvas.addEventListener('wheel', (event) => {
		event.preventDefault();
		distance *= event.deltaY > 0 ? 1.1 : 0.9;
		applyTransform();
	}, { passive: false });

	const query = new URLSearchParams(window.location.search);
	loadButton.addEventListener('click', () => loadModel(inputEl.value.trim()));
	uploadEl.addEventListener('change', () => loadModel(inputEl.value.trim()));
	saveButton.addEventListener('click', saveDesign);

	// A ?file= in the page URL makes a rendered design a shareable link.
	inputEl.value = query.get('file') || await defaultPath();
	await loadModel(inputEl.value);
	await applyUrlDimensions(query);

	(function loop() {
		requestAnimationFrame(loop);
		renderer.render(scene, camera);
	})();
}

main();
