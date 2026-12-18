import * as THREE from 'three';

const statusEl = document.getElementById('status');
const inputEl = document.getElementById('file');
const uploadEl = document.getElementById('upload');
const loadButton = document.getElementById('load');
const saveButton = document.getElementById('save');
const controlsEl = document.getElementById('controls');
const statsEl = document.getElementById('stats');
const treeEl = document.getElementById('tree');
const flightEl = document.getElementById('flight');
const seeThroughEl = document.getElementById('seeThrough');
const sceneEl = document.getElementById('scene');

/** Last answer from /api/stats or /api/param: dimensions the server allows to edit, plus the numbers. */
let report = null;
/** Last component tree, kept so that a selection can name the component it fell on. */
let parts = [];

let statusText = 'ожидание…';
let statusIsError = false;
let selectionText = '';

function renderStatus() {
	statusEl.textContent = statusIsError ? statusText : statusText + selectionText;
	statusEl.classList.toggle('error', statusIsError);
}

function setStatus(text, isError = false) {
	statusText = text;
	statusIsError = isError;
	renderStatus();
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

let model = null;
let selectedId = null;
let distance = 80;
const rotation = { x: -0.2, y: 0.5 };

// Two shared materials rather than one per component: selection is then a reference swap, and the
// highlight differs in lightness as well as hue, so it survives colour vision deficiency.
const baseMaterial = new THREE.MeshStandardMaterial({
	color: 0x9fc7b0,
	metalness: 0.15,
	roughness: 0.65,
	side: THREE.DoubleSide
});
const selectedMaterial = new THREE.MeshStandardMaterial({
	color: 0xffc36b,
	metalness: 0.15,
	roughness: 0.65,
	side: THREE.DoubleSide
});

/**
 * How faint the unselected skin becomes when the viewer looks through the airframe. Chosen so that the
 * motor inside a body tube is readable while the outline of the tube stays visible; the selected
 * component never fades, or the selection would fade with it.
 */
const SEE_THROUGH_OPACITY = 0.42;

/** Turns the translucent view of everything that is not selected on and off. */
function applySeeThrough() {
	const on = seeThroughEl.checked;
	baseMaterial.transparent = on;
	baseMaterial.opacity = on ? SEE_THROUGH_OPACITY : 1;
	// A translucent surface must stop writing depth, otherwise the near wall of the outer tube wins the
	// depth test and the components inside it stay exactly as hidden as they were.
	baseMaterial.depthWrite = !on;
	// Toggling transparency changes the compiled program, not just the blend state.
	baseMaterial.needsUpdate = true;
}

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

/**
 * Puts the design on screen, one mesh per component when the tree agrees with the buffers, so that a
 * component can be picked out of the model. {@code tree} is optional: without it, or when the two
 * arrived from different states of the design, the model is drawn as a single mesh.
 */
function applyMesh(data, tree) {
	if (model) {
		pivot.remove(model);
		for (const child of model.children) {
			child.geometry.dispose();
		}
	}
	model = new THREE.Group();

	const covered = Array.isArray(tree) ? tree.reduce((sum, part) => sum + totalOf(part, 1), 0) : -1;
	const pieces = Array.isArray(tree) && tree.length > 0 && covered === data.vertexCount ? tree : [];
	for (const part of pieces) {
		// A fin set owns one slice per fin, so a component may arrive as several pieces of geometry.
		for (const [vertexStart, vertexCount, indexStart, indexCount] of part.slices) {
			if (indexCount === 0) {
				continue;
			}
			const geometry = new THREE.BufferGeometry();
			const vertexEnd = (vertexStart + vertexCount) * 3;
			geometry.setAttribute('position', new THREE.BufferAttribute(data.positions.slice(vertexStart * 3, vertexEnd), 3));
			geometry.setAttribute('normal', new THREE.BufferAttribute(data.normals.slice(vertexStart * 3, vertexEnd), 3));
			const indices = data.indices.slice(indexStart, indexStart + indexCount);
			for (let i = 0; i < indices.length; i++) {
				indices[i] -= vertexStart;
			}
			geometry.setIndex(new THREE.BufferAttribute(indices, 1));

			const piece = new THREE.Mesh(geometry, baseMaterial);
			piece.userData.id = part.id;
			model.add(piece);
		}
	}

	if (pieces.length === 0) {
		const geometry = new THREE.BufferGeometry();
		geometry.setAttribute('position', new THREE.BufferAttribute(data.positions, 3));
		geometry.setAttribute('normal', new THREE.BufferAttribute(data.normals, 3));
		geometry.setIndex(new THREE.BufferAttribute(data.indices, 1));
		const whole = new THREE.Mesh(geometry, baseMaterial);
		whole.userData.id = '';
		model.add(whole);
	}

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
	model.position.copy(center).negate();
	pivot.add(model);
	applySelection();
	applyTransform();
}

/** Sums one position of every slice of a component: index 1 counts vertices, index 3 counts indices. */
function totalOf(part, position) {
	return part.slices.reduce((sum, slice) => sum + slice[position], 0);
}

/** Draws the component tree as a flat list indented by depth. */
function renderTree(list) {
	treeEl.textContent = '';
	for (const part of list) {
		const button = document.createElement('button');
		button.type = 'button';
		button.dataset.id = part.id;
		button.style.paddingLeft = `${8 + part.depth * 12}px`;
		button.textContent = part.name;
		button.title = `${part.type} · ${part.id === '' ? 'ракета' : part.id} · ${totalOf(part, 3) / 3} треугольников`;
		button.addEventListener('click', () => selectPart(part.id));
		treeEl.append(button);
	}
	// The list is rebuilt after every parameter change, so the highlight has to be applied here too.
	applySelection();
}

function selectPart(id) {
	selectedId = id;
	applySelection();
	const part = parts.find(candidate => candidate.id === id);
	selectionText = part ? ` · выбрано ${part.name}` : '';
	renderStatus();
}

function applySelection() {
	if (model) {
		for (const piece of model.children) {
			piece.material = piece.userData.id === selectedId ? selectedMaterial : baseMaterial;
		}
	}
	for (const button of treeEl.querySelectorAll('button')) {
		button.classList.toggle('selected', button.dataset.id === selectedId);
	}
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

/** Component tree of the design the buffers came from. Empty on failure: the model still draws whole. */
async function fetchTree() {
	try {
		const response = await fetch('/api/tree');
		return response.ok ? (await response.json()).parts : [];
	} catch (error) {
		return [];
	}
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

/** A number the page can print, including the answer's {@code null} for a value the core did not reach. */
function fixed(value, digits) {
	return value === null || value === undefined ? '—' : value.toFixed(digits);
}

/**
 * Flies the open design on the server. Answered separately from {@code /api/param} because it costs
 * the engine an order of magnitude more than the statics: the page keeps its sliders responsive by
 * drawing everything it can before asking.
 */
async function fetchFlight() {
	try {
		const response = await fetch('/api/simulate');
		const text = await response.text();
		return response.ok ? JSON.parse(text) : { error: text };
	} catch (error) {
		return { error: `ошибка: ${error.message}` };
	}
}

function renderFlight(answer) {
	flightEl.textContent = '';
	if (!answer) {
		return;
	}
	if (answer.error) {
		const failure = document.createElement('span');
		failure.className = 'dim';
		failure.textContent = answer.error;
		flightEl.append(failure);
		return;
	}

	const flight = answer.flight;
	flightEl.append(
		statItem('апогей', `${fixed(flight.apogeeM, 1)} м`),
		statItem('макс. скорость', `${fixed(flight.maxVelocityMs, 1)} м/с`),
		statItem('время', `${fixed(flight.flightTimeS, 2)} с`),
		statItem('перегрузка', `${fixed(flight.maxAccelerationG, 1)} g`));

	// A staging design flies several branches; the numbers above are the parent one — the sustainer —
	// so say whose flight the person reading them is looking at.
	if (flight.branches > 1) {
		const caption = document.createElement('span');
		caption.className = 'dim';
		caption.textContent = `ветвей: ${flight.branches}, считаю по «${flight.branchName}»`;
		flightEl.append(caption);
	}

	// What the engine complained about, in its own words. They usually explain the numbers above: a
	// design with no recovery device stops being integrated shortly after burnout, so its "apogee" is
	// the end of the trajectory rather than the top of a coast.
	for (const warning of flight.warnings ?? []) {
		const note = document.createElement('span');
		note.className = 'dim';
		note.textContent = warning;
		flightEl.append(note);
	}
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
		parts = await fetchTree();
		applyMesh(data, parts);
		renderTree(parts);
		// Last, because the engine costs more than everything above put together and the redrawn model
		// is worth more to the person moving the slider than the new apogee is.
		const flight = await fetchFlight();
		renderFlight(flight);
		setStatus(`${data.vertexCount} вершин / ${data.indexCount / 3} треугольников · `
			+ `статика ${statsMillis} мс`
			+ (flight.millis !== undefined ? ` · полёт ${flight.millis} мс` : '')
			+ ` · всего ${Math.round(performance.now() - started)} мс`);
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
		parts = await fetchTree();
		applyMesh(data, parts);
		renderTree(parts);

		report = await fetchReport();
		renderControls(report.dimensions);
		renderStats(report);
		const flight = await fetchFlight();
		renderFlight(flight);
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
	seeThroughEl.addEventListener('change', applySeeThrough);
	applySeeThrough();

	// A ?file= in the page URL makes a rendered design a shareable link.
	inputEl.value = query.get('file') || await defaultPath();
	await loadModel(inputEl.value);
	await applyUrlDimensions(query);

	// ?select= picks a component by its tree identifier, so a selection is a link too — and so a
	// headless run can prove the path without clicking.
	const selection = query.get('select');
	if (selection !== null) {
		selectPart(selection);
	}

	(function loop() {
		requestAnimationFrame(loop);
		renderer.render(scene, camera);
	})();
}

main();
