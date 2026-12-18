import * as THREE from 'three';

const statusEl = document.getElementById('status');
const inputEl = document.getElementById('file');
const uploadEl = document.getElementById('upload');
const loadButton = document.getElementById('load');
const sceneEl = document.getElementById('scene');

function setStatus(text, isError = false) {
	statusEl.textContent = text;
	statusEl.classList.toggle('error', isError);
}

const renderer = new THREE.WebGLRenderer({ antialias: true });
renderer.setPixelRatio(window.devicePixelRatio);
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
	renderer.setSize(width, height, false);
	camera.aspect = width / height;
	camera.updateProjectionMatrix();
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
		throw new Error(`length ${view.byteLength}, expected ${offset}`);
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

async function loadMesh(path) {
	loadButton.disabled = true;
	setStatus('загрузка…');
	try {
		// A picked file wins over the text field: the browser cannot know server paths.
		const picked = uploadEl.files[0];
		const response = picked
			? await fetch('/api/mesh', { method: 'POST', body: picked })
			: await fetch(path ? `/api/mesh?file=${encodeURIComponent(path)}` : '/api/mesh');
		if (!response.ok) {
			const text = await response.text();
			setStatus(text || `HTTP ${response.status}`, true);
			return;
		}
		const data = parseMesh(await response.arrayBuffer());
		applyMesh(data);
		setStatus(`${data.vertexCount} вершин / ${data.indexCount / 3} треугольников · `
			+ `${picked ? picked.name : (path || 'путь по умолчанию')}`);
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

async function main() {
	resize();
	window.addEventListener('resize', resize);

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

	loadButton.addEventListener('click', () => loadMesh(inputEl.value.trim()));
	uploadEl.addEventListener('change', () => loadMesh(inputEl.value.trim()));

	// A ?file= in the page URL makes a rendered design a shareable link.
	const urlFile = new URLSearchParams(window.location.search).get('file');
	inputEl.value = urlFile || await defaultPath();
	await loadMesh(inputEl.value);

	(function loop() {
		requestAnimationFrame(loop);
		renderer.render(scene, camera);
	})();
}

main();
