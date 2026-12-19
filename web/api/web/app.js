import * as THREE from 'three';

const statusEl = document.getElementById('status');
const inputEl = document.getElementById('file');
const examplesEl = document.getElementById('examples');
const uploadEl = document.getElementById('upload');
const loadButton = document.getElementById('load');
const saveButton = document.getElementById('save');
const undoButton = document.getElementById('undo');
const redoButton = document.getElementById('redo');
const historySelect = document.getElementById('history');
const controlsEl = document.getElementById('controls');
const statsEl = document.getElementById('stats');
const treeEl = document.getElementById('tree');
const paramsEl = document.getElementById('params');
const flightEl = document.getElementById('flight');
const simsEl = document.getElementById('sims');
const trajectoryEl = document.getElementById('trajectory');
const trajectoryCaptionEl = document.getElementById('trajectory-caption');
const conditionsEl = document.getElementById('conditions');
const seeThroughEl = document.getElementById('seeThrough');
const sceneEl = document.getElementById('scene');
const figureEl = document.getElementById('figure');
const figureCaptionEl = document.getElementById('figure-caption');
const flyButton = document.getElementById('fly');
const flyRange = document.getElementById('flytime');
const flySpeed = document.getElementById('flyspeed');
const flyReadout = document.getElementById('flyreadout');
/** Переключатель пролёта в 3D: рядом с линейкой времени, потому что управляет тем же моментом. */
const fly3dEl = document.getElementById('fly3d');
/** Кнопка выгрузки пролёта: ряд пролёта тот же, что рисует график, поэтому и выгружает он картинку графика. */
const flyCsv = document.getElementById('flycsv');

/**
 * Идентификатор окна. Сервер держит открытый дизайн отдельно для каждого окна, и это переживает
 * перезагрузку страницы, потому что id лежит в `sessionStorage`: она даёт его только этой вкладке, а
 * вторая вкладка получает другой. Второй документ ядра дешевле, чем общий: компоненты ядра не
 * потокобезопасны, и два окна за одним документом сбивают числа друг друга.
 */
const sessionId = sessionStorage.getItem('openrocket-session') ?? crypto.randomUUID();
sessionStorage.setItem('openrocket-session', sessionId);

function apiUrl(path) {
	return `${path}${path.includes('?') ? '&' : '?'}session=${sessionId}`;
}

// Id приписывается к каждому запросу здесь, а не в семнадцати местах вызова: запросов столько, и
// следующий не должен оказаться тем, который про сессию забыли.
const fetchWithoutSession = window.fetch.bind(window);
window.fetch = (path, init) => fetchWithoutSession(apiUrl(String(path)), init);

/** Last answer from /api/stats or /api/param: dimensions the server allows to edit, plus the numbers. */
let report = null;
/** Last component tree, kept so that a selection can name the component it fell on. */
let parts = [];
/** Last flight the server reported, kept so that a resize redraws the plot rather than stretching it. */
let lastFlight = null;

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
/**
 * Пролёт в 3D: ракета стоит в начале координат, вокруг которого крутится камера, а земля, уже
 * пролетевший путь и остальной пролёт уезжают от неё. Так орбита не ломается, а движение видно:
 * мир вокруг ракеты двигается, и наклон его же даёт видимый угол траектории.
 */
const flightWorld = new THREE.Group();
flightWorld.visible = false;
pivot.add(flightWorld);

scene.add(new THREE.HemisphereLight(0xffffff, 0x3f4750, 1.5));
const keyLight = new THREE.DirectionalLight(0xffffff, 2.0);
keyLight.position.set(1, 1.2, 1);
scene.add(keyLight);

let model = null;
let selectedId = null;
/** Курсор истории по числу из ответа сервера: по нему список шагов знает, что уже отменено. */
let undoPosition = 0;
/** Последняя сетка, сохранённая для 2D-схемы: она считает контур по тем же треугольникам, что и 3D. */
let lastFigure = null;
/** Последняя статика дизайна: по ней ставятся метки центра тяжести и центра давления на модели. */
let lastStats = null;
/** Сколько сценарных единиц в метре, по серверу (`X-Mesh-Scale`); нужно, чтобы поставить CG и CP. */
let meshScale = 20;
/**
 * Обратное преобразование последней схемы: где начался график, сколько пикселей в единице и какие оси
 * стали осью и вертикалью. Нужен клику по схеме — без него нельзя превратить точку экрана в точку
 * дизайна, а придумывать его заново в двух местах значило бы разъезжаться с рисунком.
 */
let figureMap = null;
/**
 * Момент пролёта, показанный линейкой, в секундах от старта; null — линейка молчит, и график рисует
 * пролёт целиком. Одно число связывает график, readout и значок ракеты, поэтому оно одно на всех.
 */
let flightCursor = null;
let flightPlaying = false;
let flightStamp = 0;
/** Где начался график пролёта и сколько в нём пикселей на секунду: обратное преобразование для клика. */
let trajectoryMap = null;
/** What the last answer said the selected component may carry, straight from the core's isCompatible. */
let addableTypes = [];
let distance = 80;
/** Расстояние, на котором модель видна целиком: к нему пролёт в 3D возвращается, когда его выключают. */
let modelDistance = 80;
/** Диагональ габаритов последней сетки в единицах сцены: от неё считается сжатие высоты пролёта. */
let modelSpan = 1;
/** Ось, вдоль которой лежит ракета в данных сетки — самая длинная из трёх её измерений. */
let axialAxis = 2;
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
	// Поза пишется в DOM по той же причине, что и размеры в resize(): щуп не заглядывает в замыкание
	// модуля, а сверить «палец проехал 200 px, модель повернулась на X°» иначе нечем.
	document.documentElement.dataset.pose = `${rotation.x.toFixed(3)},${rotation.y.toFixed(3)}`;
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
	// The plot lives in device pixels too, so a resized window needs it redrawn rather than stretched.
	if (lastFlight) {
		drawTrajectory(lastFlight);
	}
	// Схема — тоже canvas, и она тоже живёт в пикселях устройства: растянутая она врает о длине.
	drawFigure();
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
			piece.userData.stage = part.stage ?? 0;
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
	modelDistance = distance;
	modelSpan = size.length();
	// Ось ракеты в данных сетки — самая длинная из трёх измерений. Её же выбирает и 2D-схема, так что
	// пролёт в 3D и схема опираются на одно и то же знание о модели.
	axialAxis = size.x >= size.y && size.x >= size.z ? 0 : (size.y >= size.z ? 1 : 2);
	model.position.copy(center).negate();
	modelCentre.copy(center);
	pivot.add(model);
	lastFigure = data;
	buildFlightWorld(lastFlight);
	// Новая сетка — новая модель, и метки центра тяжести с центром давления надо поставить заново:
	// они дети модели, а модель собрана заново.
	addCentreMarkers();
	applySelection();
	applyTransform();
}

/** Sums one position of every slice of a component: index 1 counts vertices, index 3 counts indices. */
function totalOf(part, position) {
	return part.slices.reduce((sum, slice) => sum + slice[position], 0);
}

/** Секунда, с которой купол считается раскрытым, или null, если раскрытия в этом пролёте не было. */
function deployedAt() {
	const moment = (lastFlight?.moments ?? []).find(([type]) => type === 'RECOVERY_DEVICE_DEPLOYMENT');
	return moment ? moment[1] : null;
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
	drawFigure();
	const part = parts.find(candidate => candidate.id === id);
	selectionText = part ? ` · выбрано ${part.name}` : '';
	renderStatus();
	// Выбор в адресе: ссылка должна вернуть не только те же размеры, но и открытую панель того же
	// компонента — иначе делиться ссылкой на найденную деталь пришлось бы словами.
	setUrlParam('sel', id);
	renderComponentPanel(id);
}

function applySelection() {
	if (model) {
		for (const piece of model.children) {
			// Метки центра тяжести и давления живут своими материалами: иначе подсветка выбора красила
			// бы и их, и цвет перестал бы отличать CG от CP.
			if (piece.userData.marker) {
				continue;
			}
			piece.material = piece.userData.id === selectedId ? selectedMaterial : baseMaterial;
		}
	}
	for (const button of treeEl.querySelectorAll('button')) {
		button.classList.toggle('selected', button.dataset.id === selectedId);
	}
}

/**
 * Панель параметров выбранного компонента. Список полей приходит с сервера, а не догадывается по
 * дереву: ядро хранит в компоненте числа, которых у страницы нет (радиусы, форма, тип массы), и только
 * оно способно сказать, что осталось после правки — значение вне диапазона ядро вправе не принять.
 */
async function renderComponentPanel(id) {
	const previous = paramsEl.dataset.selected;
	paramsEl.dataset.selected = id;
	if (id.endsWith('/motor')) {
		addableTypes = [];
		if (previous !== id) {
			motorSearch = '';
		}
		await renderMotorPanel(id);
		return;
	}
	try {
		const response = await fetch(`/api/component?component=${encodeURIComponent(id)}`);
		if (!response.ok) {
			throw new Error(await response.text());
		}
		const answer = await response.json();
		// За время запроса человек успел кликнуть другую деталь: поздний ответ не должен перезатереть панель.
		if (paramsEl.dataset.selected !== id) {
			return;
		}
		addableTypes = answer.addable ?? [];
		setUndoState(answer.undo);
		drawParams(answer.component);
	} catch (error) {
		addableTypes = [];
		drawParams({ id, name: 'параметры', fields: [] }, error.message);
	}
}

/** Что набрано в поиске моторов; переживает перечитывание панели, чтобы не стираться при назначении. */
let motorSearch = '';
/** Варианты, показанные в последнем ряду мотора, — выбор отдаёт только их номер. */
let motorChoices = [];

/**
 * Ряд мотора для узла «двигатель» в дереве: что стоит в монтe сейчас, что в него влезает и поиск по
 * базе тяговых кривых. Список читается с сервера при каждом показе, а не держится на странице: база у
 * ядра своя, и страница, запомнившая её копию, показала бы моторы, которых в этом файле уже нет.
 */
async function renderMotorPanel(id) {
	try {
		const response = await fetch(`/api/motor?component=${encodeURIComponent(id)}`
			+ `&search=${encodeURIComponent(motorSearch)}`);
		if (!response.ok) {
			throw new Error(await response.text());
		}
		const motor = await response.json();
		// За время запроса человек успел кликнуть другую деталь: поздний ответ не должен перезатереть панель.
		if (paramsEl.dataset.selected !== id) {
			return;
		}
		drawMotorPanel(id, motor);
	} catch (error) {
		drawParams({ id, name: 'двигатель', fields: [] }, error.message);
	}
}

/** Рисует ряд мотора. Подписи и порядок полей те же, что у остальных рядов панели. */
function drawMotorPanel(id, motor) {
	paramsEl.textContent = '';
	const head = document.createElement('span');
	head.className = 'head';
	head.textContent = motor.name;
	paramsEl.append(head);

	const current = document.createElement('output');
	current.textContent = motor.current ? motorLabel(motor.current) : 'монт пуст';
	paramsEl.append(motorField('Сейчас', current));

	const search = document.createElement('input');
	search.type = 'text';
	search.value = motor.search;
	search.placeholder = 'C6, L400, AeroTech';
	const submitSearch = () => {
		motorSearch = search.value.trim();
		renderMotorPanel(id);
	};
	search.addEventListener('change', submitSearch);
	search.addEventListener('keydown', (event) => {
		if (event.key === 'Enter') {
			submitSearch();
		}
	});
	paramsEl.append(motorField('Поиск', search));

	motorChoices = motor.options ?? [];
	const select = document.createElement('select');
	for (let index = 0; index < motorChoices.length; index++) {
		const option = document.createElement('option');
		option.value = String(index);
		option.textContent = motorLabel(motorChoices[index]);
		// По поиску список не режется размером монтa, поэтому широкому мотору нужна пометка: ядро ставить
		// его позволяет, и человек должен видеть, что именно он ставит.
		if (!motorChoices[index].fits) {
			option.textContent += ' · не влезает';
		}
		select.append(option);
	}
	if (!motorChoices.length) {
		const option = document.createElement('option');
		option.value = '';
		option.textContent = motor.search ? 'ни одного по этому слову' : 'список пуст';
		select.append(option);
	}
	select.disabled = !motorChoices.length;
	paramsEl.append(motorField('Из базы', select));

	const fit = document.createElement('button');
	fit.type = 'button';
	fit.textContent = 'Поставить';
	fit.disabled = !motorChoices.length;
	fit.addEventListener('click', () => {
		const choice = motorChoices[Number(select.value)];
		if (choice) {
			assignMotor(id, choice);
		}
	});
	paramsEl.append(fit);

	const hint = document.createElement('span');
	hint.className = 'dim';
	hint.textContent = `монт ⌀${fixed(motor.diameterMM, 1)} мм · влезающих ${motor.fitting}`
		+ (motor.search ? ` · по слову «${motor.search}» найдено ${motor.total}` : '')
		+ (motor.total > motorChoices.length ? `, показано ${motorChoices.length}` : '');
	paramsEl.append(hint);
}

/** Одна строка ряда подписи над полем — как в drawParams, только для мотора. */
function motorField(caption, node) {
	const label = document.createElement('label');
	const text = document.createElement('span');
	text.textContent = caption;
	label.append(text, node);
	return label;
}

/** Подпись мотора в списке: чем он назван в базе вместе с задержкой, и за что он отвечает. */
function motorLabel(motor) {
	const parts = [motor.name || motor.designation || 'без обозначения'];
	if (motor.manufacturer) {
		parts.push(motor.manufacturer);
	}
	parts.push(`⌀${fixed(motor.diameterMM, 0)} мм`);
	parts.push(`${fixed(motor.totalImpulseNs, 0)} Н·с`);
	return parts.join(' ');
}

/**
 * Ставит выбранный мотор в монт и перерисовывает всё, что он сдвинул: масса стартовая, центровка и
 * полёт меняют весь дизайн, а не только деталь, в которой мотор лежит. Мотор называется digest'ом,
 * которым он подписан в списке: обозначение в базе не единственно, и по одному ему назначение выбрало
 * бы не тот вариант.
 */
async function assignMotor(id, choice) {
	const started = performance.now();
	try {
		const response = await fetch(`/api/motor?component=${encodeURIComponent(id)}`
			+ `&digest=${encodeURIComponent(choice.digest ?? '')}`
			+ `&manufacturer=${encodeURIComponent(choice.manufacturer ?? '')}`
			+ `&designation=${encodeURIComponent(choice.designation ?? '')}`
			+ `&delay=${encodeURIComponent(choice.delay ?? -1)}`, { method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		await redrawAfterChange(await response.json(), started, true);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Adds a part of the palette under the selected component and moves the selection to it: a new part
 * starts empty, so the person who asked for it is the one who should be looking at its fields.
 */
async function addComponent(type) {
	const started = performance.now();
	try {
		const response = await fetch(`/api/add?component=${encodeURIComponent(selectedId)}`
			+ `&type=${encodeURIComponent(type)}`, { method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		const answer = await response.json();
		selectedId = answer.component.id;
		setUrlParam('sel', selectedId);
		await redrawAfterChange(answer, started);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/** Removes the selected component with everything hanging under it, and lands on its parent. */
async function removeSelected() {
	if (!selectedId) {
		setStatus('саму ракета не удаляют', true);
		return;
	}
	const started = performance.now();
	try {
		const response = await fetch(`/api/remove?component=${encodeURIComponent(selectedId)}`,
			{ method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		const answer = await response.json();
		selectedId = answer.component.id;
		setUrlParam('sel', selectedId);
		await redrawAfterChange(answer, started);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Копирует выбранную деталь вместе с тем, что внутри неё, и переходит на копию — тот же разговор, что
 * после добавления: новая деталь ждёт, что её будут править, поэтому выбор должен встать на неё.
 */
async function duplicateSelected() {
	const started = performance.now();
	try {
		const response = await fetch(`/api/duplicate?component=${encodeURIComponent(selectedId)}`,
			{ method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		const answer = await response.json();
		selectedId = answer.component.id;
		setUrlParam('sel', selectedId);
		await redrawAfterChange(answer, started);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Переставляет деталь на шаг в списке деталей родителя — то, что в настолке делается перетаскиванием
 * дерева. Адреса веток при этом меняются, поэтому выбор берётся из ответа сервера, а не остаётся старым.
 */
async function moveSelected(delta) {
	const started = performance.now();
	try {
		const response = await fetch(`/api/move?component=${encodeURIComponent(selectedId)}&delta=${delta}`,
			{ method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		const answer = await response.json();
		selectedId = answer.component.id;
		setUrlParam('sel', selectedId);
		await redrawAfterChange(answer, started);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/** Рисует поля одной детали рядом — тот же вид, что строка условий: на телефоне список полей длиннее экрана. */
function drawParams(component, note) {
	paramsEl.textContent = '';
	const head = document.createElement('span');
	head.className = 'head';
	head.textContent = component.name;
	paramsEl.append(head);
	if (!component.fields.length) {
		const hint = document.createElement('span');
		hint.className = 'dim';
		hint.textContent = note || 'нет полей, которые эта сборка умеет править';
		paramsEl.append(hint);
	}

	for (const field of component.fields) {
		const label = document.createElement('label');
		const caption = document.createElement('span');
		caption.textContent = field.unit ? `${field.label}, ${field.unit}` : field.label;

		if (field.kind === 'stat') {
			const shown = document.createElement('output');
			shown.textContent = fixed(field.value, field.value >= 100 ? 0 : 1);
			label.append(caption, shown);
			paramsEl.append(label);
			continue;
		}

		let input;
		if (field.kind === 'choice') {
			input = document.createElement('select');
			for (const [value, text] of field.options) {
				const option = document.createElement('option');
				option.value = value;
				option.textContent = text;
				input.append(option);
			}
			input.value = field.value;
			input.addEventListener('change', () => applyComponentField(component.id, field.name, input.value));
		} else if (field.kind === 'text') {
			input = document.createElement('input');
			input.type = 'text';
			input.value = field.value ?? '';
			input.required = true;
			// Имя правят с клавиатуры телефона, и заканчивается оно не в такт событию change:
			// отправляем, когда поле потеряло фокус или когда по нему ударили Enter.
			input.addEventListener('change', () => applyComponentField(component.id, field.name,
				input.value.trim()));
		} else {
			input = document.createElement('input');
			input.type = 'number';
			input.min = field.min;
			input.max = field.max;
			input.step = 'any';
			input.value = field.value;
			input.addEventListener('change', () => {
				if (Number.isNaN(input.valueAsNumber)) {
					renderComponentPanel(component.id);
					return;
				}
				applyComponentField(component.id, field.name, String(input.valueAsNumber));
			});
		}
		label.append(caption, input);
		paramsEl.append(label);
	}

	// Палитра и удаление — те же возможности, что ряд кнопок настолки, только списком: на телефоне
	// два десятка кнопок разбросало бы по трём экранам, а список умещается в одну строку.
	const tools = document.createElement('span');
	tools.className = 'tools';
	if (component.id) {
		// Кнопки порядка стоят рядом с удалением: человек переставляет деталь в тот же момент, когда
		// решает, что её не хватает или что она не на месте.
		const duplicate = document.createElement('button');
		duplicate.type = 'button';
		duplicate.textContent = 'Дублировать';
		duplicate.title = 'копия детали вместе с тем, что внутри неё';
		duplicate.addEventListener('click', () => duplicateSelected());
		const up = document.createElement('button');
		up.type = 'button';
		up.textContent = '↑';
		up.title = 'поднять деталь на строку в списке деталей родителя';
		up.addEventListener('click', () => moveSelected(-1));
		const down = document.createElement('button');
		down.type = 'button';
		down.textContent = '↓';
		down.title = 'опустить деталь на строку в списке деталей родителя';
		down.addEventListener('click', () => moveSelected(1));
		const remove = document.createElement('button');
		remove.type = 'button';
		remove.textContent = 'Удалить';
		remove.title = 'убрать компонент и всё, что внутри него';
		remove.addEventListener('click', () => removeSelected());
		tools.append(duplicate, up, down, remove);
	}
	if (addableTypes.length) {
		const select = document.createElement('select');
		for (const [group, options] of addableTypes) {
			const groupNode = document.createElement('optgroup');
			groupNode.label = group;
			for (const [value, text] of options) {
				const option = document.createElement('option');
				option.value = value;
				option.textContent = text;
				groupNode.append(option);
			}
			select.append(groupNode);
		}
		const addButton = document.createElement('button');
		addButton.type = 'button';
		addButton.textContent = 'Добавить';
		addButton.addEventListener('click', () => addComponent(select.value));
		const addCaption = document.createElement('span');
		addCaption.textContent = 'Добавить';
		const addLabel = document.createElement('label');
		addLabel.append(addCaption, select, addButton);
		tools.append(addLabel);
	}
	paramsEl.append(tools);
}

/**
 * Changes one field of the selected component and redraws what depends on it. The answer carries the
 * panel and the statics together, so the values shown afterwards are the ones the core kept rather than
 * the ones that were typed.
 */
async function applyComponentField(id, name, value) {
	const started = performance.now();
	try {
		const query = `component=${encodeURIComponent(id)}&name=${encodeURIComponent(name)}`
			+ `&value=${encodeURIComponent(value)}`;
		const response = await fetch(`/api/component?${query}`, { method: 'POST' });
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		await redrawAfterChange(await response.json(), started);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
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
	// Сколько сценарных единиц в метре считает сервер, берётся из ответа: схема ставит CG и CP по
	// числам из статистики, а они в метрах. Старый сервер без заголовка оставляет прежнее значение,
	// а не нулевой масштаб, из-за которого все метки схемы схлопнулись бы в одну точку.
	meshScale = Number(response.headers.get('X-Mesh-Scale')) || meshScale;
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
	lastStats = stats;
	statsEl.append(
		statItem('масса', `${stats.massKg.toFixed(3)} кг`),
		statItem('CG', millimeters(stats.cgX)),
		statItem('CP', millimeters(stats.cpX)),
		statItem('запас', `${millimeters(stats.stabilityMarginM)} · ${stats.stabilityMarginCalibers.toFixed(2)} калибра`,
			!stats.stable),
		statItem('калибр', millimeters(stats.caliberM)));
	// На что ядро пожаловалось при чтении файла: у настолки для этого отдельное окно, здесь — строка
	// статики. Текст берётся тот же, что у загрузчика, а не пересказан страницей.
	if (answer.warnings?.length) {
		const extra = answer.warnings.length > 2 ? ` · ещё ${answer.warnings.length - 2}` : '';
		statsEl.append(statItem('при открытии',
			answer.warnings.slice(0, 2).join(' · ') + extra, true));
	}
	addCentreMarkers();
}

/**
 * Метки центра тяжести и центра давления на самой модели. Ядро отсчитывает их от среза ракеты вдоль её
 * оси, поэтому крест встаёт туда же, куда его поставила бы 2D-схема, и подпись в строке статики с ним
 * не расходится: и там и там одно и то же число из одного ответа.
 */
function addCentreMarkers() {
	if (!model) {
		return;
	}
	for (const child of [...model.children]) {
		// Купол парашюта — не метка: его ставит addChute, и чистить метки надо так, чтобы его не трогать.
		if (child.userData.marker && !child.userData.chute) {
			model.remove(child);
			child.geometry.dispose();
			child.material.dispose();
		}
	}
	const cg = lastStats?.cgX;
	const cp = lastStats?.cpX;
	if (cg === null || cg === undefined || cp === null || cp === undefined) {
		return;
	}
	const axial = AXES[axialAxis];
	const armA = AXES[axialAxis === 0 ? 1 : 0];
	const armB = AXES[axialAxis === 0 ? 2 : (axialAxis === 1 ? 2 : 1)];
	// Крест в шесть сотых диагонали: меньше — не видно на модели в полёте, больше — закрывает саму ракету.
	const size = Math.max(modelSpan * 0.06, 0.05);
	const cross = (along, color) => {
		const points = [];
		for (const arm of [armA, armB]) {
			const at = axial.clone().multiplyScalar(along * meshScale);
			points.push(at.clone().addScaledVector(arm, -size), at.clone().addScaledVector(arm, size));
		}
		const marker = new THREE.LineSegments(new THREE.BufferGeometry().setFromPoints(points),
			new THREE.LineBasicMaterial({ color }));
		marker.userData.marker = true;
		return marker;
	};
	// Тот же янтарь, что подписывает CG на схеме, и та же синева для CP: две картинки одного дизайна
	// обязаны говорить одними цветами.
	model.add(cross(cg, 0xffdca8), cross(cp, 0x7fb6d8));
	// Щуп читает, куда встали метки: по этим двум числам видно, что они сходятся с подписями статики.
	sceneEl.dataset.markers = `CG ${millimeters(cg)} · CP ${millimeters(cp)}`;
	applySelection();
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
async function fetchFlight(changed) {
	try {
		const query = changed ? new URLSearchParams(changed).toString() : '';
		const response = await fetch(`/api/simulate${query ? `?${query}` : ''}`);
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
	lastFlight = flight;
	flightEl.append(
		statItem('апогей', `${fixed(flight.apogeeM, 1)} м`),
		statItem('макс. скорость', `${fixed(flight.maxVelocityMs, 1)} м/с`),
		statItem('время', `${fixed(flight.flightTimeS, 2)} с`),
		statItem('перегрузка', `${fixed(flight.maxAccelerationG, 1)} g`),
		// Both come from the same pass of the engine and both answer a question a person asks about a
		// real model: how hard it lands, and how long after burnout to blow the charge.
		statItem('у земли', `${fixed(flight.groundHitVelocityMs, 1)} м/с`),
		statItem('оптимум задержки', `${fixed(flight.optimumDelayS, 2)} с`));

	// Which motor flew belongs to the answer: the same geometry under another motor is another flight,
	// and one design carries several mounts and several configurations.
	const motors = flight.motors ?? [];
	if (motors.length) {
		const note = document.createElement('span');
		note.className = 'dim';
		note.textContent = 'мотор: ' + motors.map((motor) => `${motor.designation} · ${motor.stage}`).join(', ');
		flightEl.append(note);
	}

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

	renderConditions(flight);
	syncUrlConditions(flight);
	setupFlightPlayer(flight);
	// Новый пролёт — новый путь в 3D: земля и путь пересобираются по нему, а не по прежним точкам.
	buildFlightWorld(flight);
	applyFlightView();
	drawTrajectory(flight);
	renderSimulations(answer);
}

/**
 * The simulations of the design, in the table the desktop lists them in: one row per simulation, each
 * with its own numbers. A design carries several because a second row is a second set of launch
 * conditions over one airframe — the way to compare a longer delay with a shorter one without editing
 * the flight that already produced the numbers on the screen.
 */
function renderSimulations(answer) {
	simsEl.textContent = '';
	const table = answer.simulations;
	if (!table || !table.rows || !table.rows.length) {
		return;
	}

	const wrap = document.createElement('div');
	wrap.className = 'scroll';
	const element = document.createElement('table');
	// Головка и тело разделены намеренно: собранные из элементов строки не попадают в tbody сами
	// собой, а без него ни подсветка выбранной строки, ни прокрутка заголовка не работают.
	const head = document.createElement('thead');
	const body = document.createElement('tbody');
	for (const key of ['name', 'status', 'warnings', 'configuration', 'stepper']) {
		const cell = document.createElement('th');
		cell.textContent = table.labels[key];
		head.append(cell);
	}
	for (const column of table.columns) {
		const cell = document.createElement('th');
		cell.textContent = column[1] ? `${column[0]}, ${column[1]}` : column[0];
		head.append(cell);
	}
	element.append(head);

	for (const row of table.rows) {
		const line = document.createElement('tr');
		if (row.selected) {
			line.className = 'selected';
		}
		// Вся строка — цель для пальца: на телефоне столбцы узкие, и мимо подписи промахнуться легче,
		// чем мимо строки.
		line.addEventListener('click', () => applyConditions({ simulation: String(row.index) }));

		const name = document.createElement('td');
		name.textContent = row.name;
		line.append(name);

		const status = document.createElement('td');
		status.textContent = row.status;
		line.append(status);

		const warnings = document.createElement('td');
		warnings.textContent = row.warnings || '';
		line.append(warnings);

		const configuration = document.createElement('td');
		configuration.textContent = row.configuration;
		line.append(configuration);

		const stepper = document.createElement('td');
		stepper.textContent = row.stepper;
		line.append(stepper);

		for (const [column, value] of row.numbers.entries()) {
			const cell = document.createElement('td');
			cell.textContent = simNumber(value, table.columns[column][1]);
			line.append(cell);
		}
		body.append(line);
	}
	element.append(body);
	wrap.append(element);

	const tools = document.createElement('div');
	tools.className = 'tools';
	// «Выполнить все» — та же кнопка, что в настолке: каждая строка летит своими условиями, и сравнить
	// их можно только когда посчитаны все, а не частично числами из файла.
	const all = document.createElement('button');
	all.type = 'button';
	all.textContent = 'Выполнить все';
	all.title = 'пересчитывает каждую строку таблицы, чтобы сравнивать их по свежим числам';
	all.addEventListener('click', runAllSimulations);
	const duplicate = document.createElement('button');
	duplicate.type = 'button';
	duplicate.textContent = 'Ещё одна симуляция';
	duplicate.title = 'копия выбранной строки с её условиями, чтобы сравнить две';
	duplicate.addEventListener('click', duplicateSimulation);
	const drop = document.createElement('button');
	drop.type = 'button';
	drop.textContent = 'Убрать симуляцию';
	drop.title = 'удаляет выбранную строку; Ctrl+Z её вернёт';
	drop.addEventListener('click', removeSimulation);
	const note = document.createElement('span');
	note.className = 'dim';
	note.textContent = 'строка описывает свой пролёт; числа из файла остаются, пока строку не пересчитать здесь';
	tools.append(all, duplicate, drop, note);

	simsEl.append(wrap, tools);
	setUrlParam('sim', String(table.selected ?? 0));
}

/**
 * One cell of the simulations table. Seconds get a decimal more than metres because a delay of 4,87 с
 * is the number a person actually tunes, and a value the simulation never produced is said so rather
 * than counted as zero.
 */
function simNumber(value, unit) {
	if (value === null || value === undefined) {
		return '—';
	}
	return unit === 'с' ? value.toFixed(2) : value.toFixed(1);
}

/**
 * Пересчитывает все строки таблицы пролётом, как это делает «Run all» в настолке: ответ тот же, что от
 * обычного расчёта, поэтому график, адрес и числа выбранной строки приходят из него же, а статус
 * называет, сколько строк посчитано и сколько это стоило времени.
 */
async function runAllSimulations() {
	const started = performance.now();
	setStatus('считаю все строки…');
	try {
		const response = await fetch('/api/simulate?all=1');
		const text = await response.text();
		if (!response.ok) {
			setStatus(text, true);
			return;
		}
		const answer = JSON.parse(text);
		renderFlight(answer);
		setStatus(`посчитано строк ${answer.simulations.rows.length}`
			+ ` · апогей выбранной ${fixed(answer.flight.apogeeM, 1)} м`
			+ ` · расчёт ${answer.millis} мс · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Duplicates the selected simulation and flies the copy, so the new row arrives with numbers of its own
 * rather than a row of dashes: the copy exists to be compared with the original.
 */
async function duplicateSimulation() {
	const started = performance.now();
	setStatus('симуляция…');
	try {
		const response = await fetch('/api/simulations', { method: 'POST' });
		const text = await response.text();
		if (!response.ok) {
			setStatus(text, true);
			return;
		}
		const answer = JSON.parse(text);
		renderFlight(answer);
		const row = answer.simulations.rows[answer.simulations.selected];
		setStatus(`симуляция «${row.name}» · апогей ${fixed(answer.flight.apogeeM, 1)} м`
			+ ` · расчёт ${answer.millis} мс · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Убирает выбранную строку. Ответ сервера — пролёт той строки, что заняла её место, поэтому таблица,
 * график и адрес обновляются из одного ответа, а Ctrl+Z возвращает убранную строку с её же числами.
 */
async function removeSimulation() {
	const started = performance.now();
	setStatus('убираю симуляцию…');
	try {
		const response = await fetch('/api/simulations', { method: 'DELETE' });
		const text = await response.text();
		if (!response.ok) {
			setStatus(text, true);
			return;
		}
		const answer = JSON.parse(text);
		renderFlight(answer);
		const row = answer.simulations.rows[answer.simulations.selected];
		setStatus(`убрана · строка «${row.name}» · апогей ${fixed(answer.flight.apogeeM, 1)} м`
			+ ` · расчёт ${answer.millis} мс · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Writes the conditions of the answer into the address bar, so that the page a person is looking at is
 * described by its own URL and a reload or a sent link restores the same flight. `replaceState`, not
 * `pushState`: a recalculation is not a navigation, and no one wants to walk back through every
 * keystroke they made in the condition fields.
 */
function syncUrlConditions(flight) {
	const query = new URLSearchParams(window.location.search);
	for (const field of urlConditions) {
		const value = flight.conditions?.[field.api];
		if (value !== null && value !== undefined) {
			query.set(field.url, value.toFixed(field.digits));
		}
	}
	const index = (flight.configurations ?? []).findIndex((entry) => entry.key === flight.configuration);
	if (index >= 0) {
		query.set('conf', String(index));
	}
	window.history.replaceState(null, '',
		`${window.location.pathname}?${query}${window.location.hash}`);
}

/** The launch conditions the address bar asks for, in the names the server accepts. */
function conditionsFromQuery(query) {
	const changed = {};
	for (const field of urlConditions) {
		const value = query.get(field.url);
		if (value !== null) {
			changed[field.api] = value;
		}
	}
	// Строка списка симуляций в адресе тем же правом, что и размеры: ссылка обязана вернуть тот же
	// пролёт, а не первый попавшийся.
	const simulation = query.get('sim');
	if (simulation !== null) {
		changed.simulation = simulation;
	}
	return changed;
}

/**
 * Writes one parameter into the address bar. `replaceState` for the same reason as the conditions: a
 * slider move or a recalculation is not a navigation, and nobody wants to walk back through it.
 */
function setUrlParam(name, value) {
	const query = new URLSearchParams(window.location.search);
	query.set(name, value);
	window.history.replaceState(null, '', `${window.location.pathname}?${query}${window.location.hash}`);
}

/**
 * The launch conditions the page may change, named exactly as the answer names them so that a request
 * and the numbers it produced are spelled identically.
 */
const conditionFields = [
	{ name: 'windAverageMs', label: 'ветер', unit: 'м/с', step: '0.5', digits: 1 },
	{ name: 'windDeviationMs', label: 'порывы', unit: 'м/с', step: '0.5', digits: 1 },
	{ name: 'turbulenceIntensity', label: 'турбулентность', unit: '', step: '0.05', digits: 2 },
	{ name: 'launchAltitudeM', label: 'высота старта', unit: 'м', step: '50', digits: 0 },
	{ name: 'launchRodLengthM', label: 'направляющая', unit: 'м', step: '0.1', digits: 2 }
];

/**
 * Два условия, которые ядро принимает по этим именам и которые ответ носит всегда, а на странице их
 * не было: без них строка врёт, что считалась «в ветер», когда считалась вбок, и ни одно число на
 * экране об этом не говорит.
 */
const conditionSwitches = [
	{ name: 'launchIntoWind', label: 'в ветер', hint: 'пускать носом в ветер; без галки ветер дует вбок' },
	{ name: 'standardAtmosphere', label: 'стандартная атмосфера', hint: 'плотность воздуха по стандартной атмосфере' }
];

/**
 * The same conditions under the names the address bar carries. They are deliberately short: on a phone
 * a full configuration UUID eats the whole field, while {@code ?wind=8&alt=1500&conf=1} is something a
 * person can read back and send to someone else.
 */
const urlConditions = [
	{ url: 'wind', api: 'windAverageMs', digits: 1 },
	{ url: 'gust', api: 'windDeviationMs', digits: 1 },
	{ url: 'turb', api: 'turbulenceIntensity', digits: 2 },
	{ url: 'alt', api: 'launchAltitudeM', digits: 0 },
	{ url: 'rod', api: 'launchRodLengthM', digits: 2 }
];

/** Configuration asked for in the address bar, resolved once the answer says which ones exist. */
let pendingConfiguration = null;

/** Inputs built once and refilled afterwards, so that redrawing cannot steal focus mid-entry. */
const conditionInputs = new Map();
let configurationSelect = null;
// Поле файла, а не путь: таблицу ветра человек приносит с собой, и на телефоне её путь набирать нечем.
// Кнопка возврата нужна потому, что числа полосы условий описывают среднюю модель ветра, а не таблицу.
let windFileInput = null;
let windClearButton = null;

function buildConditionControls() {
	configurationSelect = document.createElement('select');
	configurationSelect.title = 'лётная конфигурация из тех, что есть в конструкции';
	configurationSelect.addEventListener('change', () => {
		applyConditions({ configuration: configurationSelect.value });
	});
	const configurationLabel = document.createElement('label');
	configurationLabel.append('конфигурация', configurationSelect);
	conditionsEl.append(configurationLabel);

	for (const field of conditionFields) {
		const input = document.createElement('input');
		input.type = 'number';
		input.step = field.step;
		input.title = field.unit ? `${field.label} в ${field.unit}` : field.label;
		input.addEventListener('change', () => applyConditions({ [field.name]: input.value }));
		conditionInputs.set(field.name, input);

		const label = document.createElement('label');
		label.append(field.unit ? `${field.label}, ${field.unit}` : field.label, input);
		conditionsEl.append(label);
	}

	for (const field of conditionSwitches) {
		const box = document.createElement('input');
		box.type = 'checkbox';
		box.title = field.hint;
		box.addEventListener('change', () => applyConditions({ [field.name]: String(box.checked) }));
		conditionInputs.set(field.name, box);

		const label = document.createElement('label');
		label.append(box, field.label);
		conditionsEl.append(label);
	}

	windFileInput = document.createElement('input');
	windFileInput.type = 'file';
	windFileInput.accept = '.csv,.txt';
	windFileInput.title = 'таблица ветра по высотам: столбцы altitude, speed, direction и необязательный stddev';
	windFileInput.addEventListener('change', () => importWindTable(windFileInput.files[0]));
	const windLabel = document.createElement('label');
	windLabel.append('ветер по высотам', windFileInput);
	conditionsEl.append(windLabel);

	windClearButton = document.createElement('button');
	windClearButton.type = 'button';
	windClearButton.textContent = 'снять таблицу';
	windClearButton.title = 'вернуть средний ветер из чисел выше; таблица перекрывает их';
	windClearButton.addEventListener('click', clearWindTable);
	windClearButton.hidden = true;
	conditionsEl.append(windClearButton);
}

/** Fills the condition controls from the flight that was just reported, under those conditions. */
function renderConditions(flight) {
	if (!configurationSelect) {
		buildConditionControls();
	}

	const conditions = flight.conditions ?? {};
	for (const field of conditionFields) {
		const input = conditionInputs.get(field.name);
		if (document.activeElement === input) {
			continue;
		}
		const value = conditions[field.name];
		input.value = value === null || value === undefined ? '' : value.toFixed(field.digits);
	}
	for (const field of conditionSwitches) {
		const box = conditionInputs.get(field.name);
		if (document.activeElement === box) {
			continue;
		}
		box.checked = conditions[field.name] === true;
	}
	// Таблица высот перекрывает средние числа: они гаснут, а кнопка возврата показывается. Иначе полоса
	// обещает, что «ветер 2 м/с» на что-то влияет, хотя считала уже совсем другая модель.
	const tabled = (conditions.windModel ?? 'average') === 'multi';
	if (windClearButton) {
		windClearButton.hidden = !tabled;
	}
	for (const name of ['windAverageMs', 'windDeviationMs']) {
		const input = conditionInputs.get(name);
		if (input) {
			input.disabled = tabled;
			input.title = tabled ? 'перекрывается таблицей высот' : input.title;
		}
	}

	// The configurations belong to the design, so this list changes only when a design is loaded;
	// rebuilding it on every answer would discard the entry the person is looking at.
	const options = flight.configurations ?? [];
	const signature = options.map((option) => option.key).join(',');
	if (signature !== configurationSelect.dataset.keys) {
		configurationSelect.textContent = '';
		for (const option of options) {
			const entry = document.createElement('option');
			entry.value = option.key;
			entry.textContent = option.label;
			configurationSelect.append(entry);
		}
		configurationSelect.dataset.keys = signature;
	}
	configurationSelect.value = flight.configuration ?? '';
	configurationSelect.disabled = options.length === 0;

	// Конфигурация из адресной строки становится понятна только теперь, когда список есть: её номер или
	// начало ключа превращаются в ключ, и по нему летит второй, уже правильный запрос.
	if (pendingConfiguration !== null && options.length) {
		const wanted = pendingConfiguration;
		pendingConfiguration = null;
		const chosen = options.find((entry, position) => String(position) === wanted
			|| entry.key.startsWith(wanted));
		if (chosen) {
			applyConditions({ configuration: chosen.key });
		}
	}
}

/**
 * Загружает таблицу ветра по высотам: текст файла уходит на сервер как есть, а возвращается с него тот
 * же отчёт пролёта, что и от прочего расчёта, — поэтому таблица, график и адрес обновляются из одного
 * ответа, и цифры не могут остаться от прежнего ветра.
 */
async function importWindTable(file) {
	if (!file) {
		return;
	}
	const started = performance.now();
	setStatus(`читаю ${file.name}…`);
	try {
		const response = await fetch('/api/wind', { method: 'POST', body: await file.text() });
		const text = await response.text();
		if (!response.ok) {
			setStatus(text, true);
			return;
		}
		const answer = JSON.parse(text);
		renderFlight(answer);
		const wind = answer.flight.conditions ?? {};
		setStatus(`${file.name}: уровней ${wind.windLevels} до ${fixed(wind.windTopM, 0)} м`
			+ ` · апогей ${fixed(answer.flight.apogeeM, 1)} м`
			+ ` · расчёт ${answer.millis} мс · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/** Возвращает средний ветер: числа полосы условий описывают именно его, а не таблицу высот. */
async function clearWindTable() {
	const started = performance.now();
	setStatus('возвращаю средний ветер…');
	try {
		const response = await fetch('/api/wind', { method: 'DELETE' });
		const text = await response.text();
		if (!response.ok) {
			setStatus(text, true);
			return;
		}
		const answer = JSON.parse(text);
		renderFlight(answer);
		setStatus(`ветер средний · апогей ${fixed(answer.flight.apogeeM, 1)} м`
			+ ` · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Changes the launch conditions on the server and flies again. One request does both, so the numbers on
 * the screen can never be the numbers of a wind other than the one the inputs above them show.
 */
async function applyConditions(changed) {
	const started = performance.now();
	setStatus('расчёт…');
	try {
		const response = await fetch(`/api/simulate?${new URLSearchParams(changed)}`);
		const text = await response.text();
		if (!response.ok) {
			setStatus(text, true);
			return;
		}
		const answer = JSON.parse(text);
		renderFlight(answer);
		// Статус называет то, что человек только что changed, иначе пересчёт неотличим от моргания:
		// апогей от высоты старта сдвигается на десятки метров, а все прочие строки остаются такими же.
		const [changedName, changedValue] = Object.entries(changed)[0];
		const changedLabel = changedName === 'configuration' ? 'конфигурация'
			: changedName === 'simulation' ? 'симуляция'
			: [...conditionFields, ...conditionSwitches].find((field) => field.name === changedName)?.label
				?? changedName;
		setStatus(`${changedLabel} ${changedValue} · апогей ${fixed(answer.flight.apogeeM, 1)} м`
			+ ` · расчёт ${answer.millis} мс · всего ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Short labels for the events the core records, keyed by the core's own names for them. They mark the
 * bends of the curve, which is what makes a trajectory readable: the top of the climb and the moment the
 * parachute leaves the tube are the two points a person looks for first.
 */
const momentLabels = {
	LAUNCH: 'пуск',
	IGNITION: 'зажигание',
	LIFTOFF: 'отрыв',
	LAUNCHROD: 'рельс',
	BURNOUT: 'выгорание',
	EJECTION_CHARGE: 'порох',
	STAGE_SEPARATION: 'разделение',
	APOGEE: 'апогей',
	RECOVERY_DEVICE_DEPLOYMENT: 'спасатель',
	GROUND_HIT: 'земля'
};

/**
 * Those of the labelled events that also get a name on the plot itself; the rest are only marked and
 * are listed with their time in the caption line under the plot.
 */
const plottedMoments = new Set(['APOGEE', 'RECOVERY_DEVICE_DEPLOYMENT', 'GROUND_HIT']);

/**
 * Линейка пролёта. Максимум ползунка — время, которое посчитал движок, а не круглое число: конец
 * пролёта это касание земли, и оно не круглое. Данные для линейки те же, что рисуют график, поэтому
 * линейка не способна разойтись с графиком.
 */
function setupFlightPlayer(flight) {
	stopFlight();
	flightCursor = null;
	const hasSeries = (flight?.series?.length ?? 0) > 1;
	flyRange.max = String(Math.max(0, flight?.flightTimeS ?? 0));
	flyRange.value = '0';
	flyRange.disabled = !hasSeries;
	flyButton.disabled = !hasSeries;
	flyCsv.disabled = !hasSeries;
	// Число строк выгрузки читается щупом: кнопка при ряде из двухсот точек и пустом файле означала бы,
	// что ряд до выгрузки не доходит, и заметить это иначе нечем.
	flyCsv.dataset.rows = String(flight?.series?.length ?? 0);
	flyReadout.textContent = hasSeries ? 'пролёт: 0 с' : 'пролёт: данных нет';
}

/** Значения пролёта в момент t. */
function sampleFlight(series, t) {
	let previous = null;
	for (const sample of series) {
		if (sample[0] >= t) {
			if (!previous || sample[0] === t) {
				return sample;
			}
			// Между точками ряда значение берётся линейно: шаг движка — десятые доли секунды, и без
			// этого значок двигался бы по ступеням, оставляя между ними пустые кадры.
			const span = sample[0] - previous[0];
			const ratio = span > 0 ? (t - previous[0]) / span : 0;
			return [t, previous[1] + (sample[1] - previous[1]) * ratio,
				previous[2] + (sample[2] - previous[2]) * ratio,
				(previous[3] ?? 0) + ((sample[3] ?? 0) - (previous[3] ?? 0)) * ratio];
		}
		previous = sample;
	}
	return previous;
}

/** Последнее событие полёта к моменту t, названное самим ядром, а не догадкой страницы. */
function lastMoment(flight, t) {
	let name = '';
	for (const [type, time] of flight?.moments ?? []) {
		if (time <= t && momentLabels[type]) {
			name = momentLabels[type];
		}
	}
	return name;
}

function chuteDeployedBy(flight, t) {
	return (flight?.moments ?? []).some(([type, time]) =>
		type === 'RECOVERY_DEVICE_DEPLOYMENT' && time <= t);
}

function showFlightTime() {
	if (!lastFlight || flightCursor === null) {
		return;
	}
	const point = sampleFlight(lastFlight.series ?? [], flightCursor);
	const event = lastMoment(lastFlight, flightCursor);
	flyReadout.textContent = `${flightCursor.toFixed(1)} с`
		+ (point ? ` · высота ${Math.max(0, point[1]).toFixed(1)} м · скорость ${point[2].toFixed(1)} м/с` : '')
		+ (event ? ` · ${event}` : '');
	// Линейка и 3D двигаются одним движением: readout и мир пролёта читают один и тот же момент.
	placeFlightWorld();
}

/**
 * Пролёт в CSV теми же колонками, что рисуют график: ряд пролёта — тот же, что и кривая, поэтому
 * выгруженные числа сверяются с картинкой без второй пересчётной цепочки. Разделитель — точка с
 * запятой, десятильный знак — запятая: файл открывают в Excel русской локали, где от CSV с запятыми
 * колонки склеиваются в одну.
 */
function flightCsv(flight) {
	const rows = ['время, с;высота, м;скорость, м/с;снос, м'];
	for (const sample of flight?.series ?? []) {
		rows.push([sample[0], sample[1], sample[2], sample[3] ?? 0]
			.map((value) => String(value).replace('.', ',')).join(';'));
	}
	return rows.join('\n') + '\n';
}

/** Выгружает пролёт файлом: имя берёт у ветви, чей это пролёт, чтобы скачанных не пришлось различать. */
function downloadFlightCsv() {
	const text = flightCsv(lastFlight);
	const link = document.createElement('a');
	link.href = URL.createObjectURL(new Blob([text], { type: 'text/csv;charset=utf-8' }));
	link.download = `пролёт ${lastFlight?.branchName || 'rocket'}.csv`;
	link.click();
	flyCsv.dataset.exported = `${text.split('\n').length} строк · ${text.length} байт`;
	// Ссылка живёт в вкладки браузера, а не в странице: снимать адрес сразу после клика — значит
	// в одном браузере получить пустую выгрузку.
	setTimeout(() => URL.revokeObjectURL(link.href), 4000);
	return text;
}

function startFlight() {
	if (flightPlaying || !lastFlight || flyButton.disabled) {
		return;
	}
	flightPlaying = true;
	flightStamp = performance.now();
	flightCursor = flightCursor ?? 0;
	flyButton.textContent = 'Пауза';
	requestAnimationFrame(flightStep);
}

function stopFlight() {
	flightPlaying = false;
	if (flyButton) {
		flyButton.textContent = 'Полёт';
	}
}

function flightStep(stamp) {
	if (!flightPlaying) {
		return;
	}
	const duration = Number(flyRange.max) || 0;
	flightCursor = Math.min(duration,
		(flightCursor ?? 0) + (stamp - flightStamp) / 1000 * (Number(flySpeed.value) || 1));
	flightStamp = stamp;
	flyRange.value = String(flightCursor);
	showFlightTime();
	drawTrajectory(lastFlight);
	if (flightCursor >= duration) {
		stopFlight();
		return;
	}
	requestAnimationFrame(flightStep);
}

/**
 * Значок ракеты на графике: стрелка в 14 px, носом вверх, пока скорость положительна, и с куполом,
 * если спасательное устройство уже вылетело. Это указатель, а не второй расчёт: собственного масштаба
 * у него нет — на шкале в 300 м ракета вписалась бы в один пиксель.
 */
function drawFlightGlyph(ctx, x, y, noseUp, chute) {
	const size = 14;
	ctx.save();
	ctx.translate(x, y);
	if (!noseUp) {
		ctx.rotate(Math.PI);
	}
	ctx.fillStyle = '#ffdca8';
	ctx.beginPath();
	ctx.moveTo(0, -size / 2);
	ctx.lineTo(size * 0.34, size / 2);
	ctx.lineTo(-size * 0.34, size / 2);
	ctx.closePath();
	ctx.fill();
	if (chute) {
		ctx.strokeStyle = '#ffdca8';
		ctx.beginPath();
		ctx.arc(0, -size / 2 - 5, 5, Math.PI, 0);
		ctx.stroke();
	}
	ctx.restore();
}

/** Клик по графику ставит линейку пролёта ровно туда, куда показали. */
function pickFlightTime(event) {
	if (!lastFlight || !trajectoryMap) {
		return;
	}
	const rect = trajectoryEl.getBoundingClientRect();
	const at = (event.clientX - rect.left - trajectoryMap.left) / trajectoryMap.width
		* trajectoryMap.timeMax;
	if (!isFinite(at) || at < 0) {
		return;
	}
	stopFlight();
	flightCursor = Math.min(trajectoryMap.timeMax, at);
	flyRange.value = String(flightCursor);
	showFlightTime();
	drawTrajectory(lastFlight);
}

/** Unit vectors of the three axes: the flight world is built along whichever of them the mesh uses. */
const AXES = [new THREE.Vector3(1, 0, 0), new THREE.Vector3(0, 1, 0), new THREE.Vector3(0, 0, 1)];
/**
 * Как поставить орбиту и вдоль какой оси считать снос для каждой из трёх осей, вдоль которых сетка
 * может лежать ракета. Кадр подобран так, чтобы направление «−ось» смотрело вверх экрана: нос в данных
 * сетки лежит у нулевой границы оси, а вверх по пролёту — как раз туда, где нос. Проверено матрицей
 * поворота: при старом `{x: π/2, y: π/2}` модельный +X приходил на экран как «вверх», то есть нос
 * смотрел вниз, и земля в пролёте оказывалась над ракетой.
 */
const FLIGHT_FRAMES = [
	{ x: Math.PI / 2, y: -Math.PI / 2, side: 2 },
	{ x: Math.PI, y: 0, side: 0 },
	{ x: -Math.PI / 2, y: Math.PI, side: 0 }
];
/** Сколько единиц сцены в пролёте занимает вся его высота: из этого считается сжатие высоты. */
let flightSpan = 0;
/** Сколько единиц сцены в одном метре пролёта — одна шкала для земли и для пути, иначе путь соврёт. */
let flightUnits = 1;
/** Путь пролёта целиком и его пролетевшая часть; обе лежат в мире пролёта в одних координатах. */
let flightTrail = null;
let flightChute = null;
let flightCord = null;
let flightFlown = null;
/** Центр модели в её собственных координатах: в пролёте модель носит по пути, и её надо ставить по центру. */
let modelCentre = new THREE.Vector3();
/** Orbit the page had before the flight view took it over, so that switching off gives it back. */
let orbitBeforeFlight = null;

/**
 * Собирает мир пролёта: землю, рельс, весь путь, пролетевшую его часть и купол с фалом. Мир стоит на
 * месте, а ракета по нему летает — как это видит человек, который смотрит на запуск с поля.
 *
 * Весь пролёт вписан в восемь длин ракеты: при настоящем масштабе 305 м разбросали бы модель в один
 * пиксель, и пролёт пришлось бы угадывать. Путь и земля остаются в одной шкале друг с другом, так что
 * наклон пути честный, а не потому что одну ось растянули.
 */
function buildFlightWorld(flight) {
	for (const child of [...flightWorld.children]) {
		flightWorld.remove(child);
		child.geometry.dispose();
		child.material.dispose();
	}
	flightTrail = null;
	flightFlown = null;
	const series = flight?.series ?? [];
	if (series.length < 2) {
		flightWorld.visible = false;
		return;
	}
	const top = series.reduce((highest, sample) => Math.max(highest, sample[1]), 1);
	// Весь пролёт в восемь длин ракеты: при двадцати камера уезжает так, что ракета вписывается в
	// двадцать пикселей, и пролёт становится не видно.
	flightSpan = Math.max(modelSpan, 1) * 8;
	flightUnits = flightSpan / top;
	// Верх пролёта — это сторона, куда смотрит нос: в данных сетки нос лежит у нулевой границы оси, а
	// хвост и отстреливаемая ступень — у максимальной, так что «вверх» для земли, рельса и пути есть
	// минус ось. Без этого ракета летела бы хвостом вперёд, а отделившаяся ступень уезжала бы вперёд,
	// а не назад.
	const up = AXES[axialAxis].clone().negate();
	const side = AXES[FLIGHT_FRAMES[axialAxis].side];

	// Сетка земли стоит перпендикулярно вертикали пролёта и поперёк кадра в полпролёта: меньше — пол
	// читается лоскутом под ракетой, больше — заполняет кадр и путается с путём.
	const ground = new THREE.GridHelper(flightSpan / 2, 8, 0x7d8894, 0x3a424b);
	ground.quaternion.setFromUnitVectors(AXES[1], up);
	// Рельс у старта: один отрезок вдоль вертикали, чтобы было видно, откуда начался пролёт.
	const rod = new THREE.Line(new THREE.BufferGeometry().setFromPoints(
		[new THREE.Vector3(), up.clone().multiplyScalar(3 * flightUnits)]),
	new THREE.LineBasicMaterial({ color: 0x93a0ac }));
	const path = series.map((sample) => side.clone().multiplyScalar(sample[3] * flightUnits)
		.add(up.clone().multiplyScalar(sample[1] * flightUnits)));
	flightTrail = new THREE.Line(new THREE.BufferGeometry().setFromPoints(path),
		new THREE.LineBasicMaterial({ color: 0x5f6b76 }));
	flightFlown = new THREE.Line(new THREE.BufferGeometry().setFromPoints(path),
		new THREE.LineBasicMaterial({ color: 0xffc36b }));
	flightFlown.geometry.setDrawRange(0, 1);
	// Купол с фалом живут в мире пролёта, а не в модели: модель в пролёте наклоняется вместе с путём,
	// а купол обязан оставаться вертикальным — висящий «куда попало» купол читается как ошибка.
	// Настоящего купола в сетке нет (до раскрытия это не геометрия), поэтому конус поперечником в
	// полтора поперечника ракеты — показатель по секунде события, а не второй расчёт.
	const bounds = lastFigure ?? { boundsMin: [0, 0, 0], boundsMax: [0, 0, 0] };
	const lateral = Math.max(bounds.boundsMax[1] - bounds.boundsMin[1],
		bounds.boundsMax[2] - bounds.boundsMin[2], 0.05) * 3;
	const canopyHeight = lateral * 0.6;
	flightChute = new THREE.Mesh(new THREE.ConeGeometry(lateral * 0.8, canopyHeight, 16, 1, true),
		new THREE.MeshBasicMaterial({ color: 0xffdca8, transparent: true, opacity: 0.45,
			side: THREE.DoubleSide }));
	flightChute.userData.height = canopyHeight;
	// Вершина конуса смотрит вниз, к ракете, основание — вверх по вертикали мира.
	flightChute.quaternion.setFromUnitVectors(AXES[1], up.clone().negate());
	flightChute.visible = false;
	flightCord = new THREE.Line(new THREE.BufferGeometry().setFromPoints(
		[new THREE.Vector3(), new THREE.Vector3()]),
	new THREE.LineBasicMaterial({ color: 0xffdca8 }));
	flightCord.visible = false;
	flightWorld.add(ground, rod, flightTrail, flightFlown, flightChute, flightCord);
	// Мир стоит на месте и только сдвинут на половину высоты пролёта, чтобы весь пролёт был в кадре, а
	// не начинался у его верхнего края. Поворота у мира больше нет: наклоняется ракета, а не земля.
	flightWorld.quaternion.identity();
	flightWorld.position.copy(up).multiplyScalar(-flightSpan / 2);
}

/**
 * Уводит отделившуюся ступень назад вдоль оси ракеты. Номер ступени приходит с сервера вместе с
 * деревом компонентов, а момент разделения — из событий полёта, поэтому ступень отстаёт ровно с той
 * секунды, с какой её отцепило, а не с той, которую выбрала картинка. Отставание схематичное: оно
 * растёт, как растёт отставание тормозящего в воздухе корпуса, и обрезано по половине видимого пролёта,
 * чтобы ступень не ушла за кадр, где её всё равно не видно. Собственной траектории отделившейся ступени
 * расчёт для основной ветви не даёт, поэтому здесь именно показатель, а не второй полёт.
 */
function placeStages() {
	if (!model) {
		return;
	}
	const separations = (lastFlight?.moments ?? [])
		.filter(([type]) => type === 'STAGE_SEPARATION')
		.map(([, time]) => time)
		.sort((left, right) => left - right);
	const up = AXES[axialAxis].clone().negate();
	// Метки центра тяжести и центра давления — тоже дети модели, но их ставит addCentreMarkers, и их
	// положение обнулять нельзя.
	const falling = [];
	for (const piece of model.children) {
		if (piece.userData.marker || piece.userData.chute) {
			continue;
		}
		const stage = piece.userData.stage ?? 0;
		const moment = stage >= 2 ? separations[stage - 2] : undefined;
		const since = flightWorld.visible && moment !== undefined ? flightCursor - moment : -1;
		// Предел отставания берётся в единицах кадра, а не в метрах полёта: за двадцать секунд корпус
		// отстаёт на сотни метров и улетает за край экрана, где его не видно. Восьмая часть пролёта
		// оставляет ступень рядом с ракетой, так что разделение читается глазом.
		const lag = since >= 0
			? Math.min(flightSpan / 8, (20 * since + 3 * since * since) * (flightUnits || 1))
			: 0;
		piece.position.copy(up).multiplyScalar(-lag);
		if (lag > 0 && !falling.some((entry) => entry.stage === stage)) {
			const row = parts.find((candidate) => candidate.stage === stage
				&& (candidate.type === 'AxialStage' || candidate.type === 'ParallelStage'));
			falling.push({ stage, name: row?.name ?? `ступень ${stage - 1}`, lag, moment });
		}
	}
	sceneEl.dataset.stages = falling.length
		? falling.map((entry) => `«${entry.name}» отстала на ${(entry.lag / (flightUnits || 1)).toFixed(0)} м (${entry.lag.toFixed(1)} ед кадра) с ${entry.moment.toFixed(1)} с`).join(' · ')
		: separations.length
			// Разделение расчёт зафиксировал, а в дереве ему соответствует только ступень верхнего уровня:
			// параллельная ступень сидит внутри другой и её номер совпадает с номером хозяйки. Врать, что
			// «ждём», нельзя — оно уже было, просто страница не знает, какая именно часть отцепилась.
			? (separations[separations.length - 1] <= (flightCursor ?? 0)
				? 'разделение было, а какая ступень — из дерева не видно'
				: 'разделений ждём')
			: 'ступеней нет';
	// Купол раскрывается с той секунды, которую назвал расчёт, и только в пролёте в 3D: в обычном виде
	// модели купол только запутал бы, там человек смотрит на геометрию, а не на полёт.
	const opened = deployedAt();
	if (flightChute) {
		flightChute.visible = flightWorld.visible && opened !== null && flightCursor >= opened;
	}
	sceneEl.dataset.chute = opened === null ? 'раскрытия не было'
		: (flightChute?.visible ? 'раскрыт с ' : 'ждёт ') + opened.toFixed(1) + ' с';
}

/**
 * Ставит ракету в момент линейки: она летит по пути, а земля, рельс и путь стоят на своих местах.
 * Наклон берётся из тех же точек ряда, что рисуют график, поэтому 3D неспособен показать другой полёт,
 * чем подписи под графиком.
 */
function placeFlightWorld() {
	placeStages();
	if (!flightWorld.visible || !flightFlown || !lastFlight || !model) {
		return;
	}
	const series = lastFlight.series ?? [];
	const at = sampleFlight(series, Math.min(flightCursor ?? 0, lastFlight.flightTimeS ?? 0));
	const later = sampleFlight(series, Math.min((flightCursor ?? 0) + 0.5, lastFlight.flightTimeS ?? 0));
	if (!at || !later) {
		return;
	}
	const up = AXES[axialAxis].clone().negate();
	const side = AXES[FLIGHT_FRAMES[axialAxis].side];
	// Угол пути считается по шагу в полсекунды: точка ряда идёт через 0,3 с, и по соседним точкам угол
	// скакал бы на каждом кадре. Отрицательную разность высот как раз надо оставить: это спуск, и
	// ракета на нём разворачивается носом вниз, а не замирает горизонтально.
	const gamma = Math.atan2((later[3] ?? 0) - (at[3] ?? 0), (later[1] ?? 0) - (at[1] ?? 0));
	const direction = side.clone().multiplyScalar(Math.sin(gamma)).addScaledVector(up, Math.cos(gamma));
	const position = side.clone().multiplyScalar(at[3] * flightUnits)
		.addScaledVector(up, Math.max(0, at[1]) * flightUnits);
	// Точка пути — это центр ракеты, а координаты модели считаются от начала сетки, да и прибрана она в
	// пролёте втрое, поэтому поправка на центр идёт с учётом масштаба. Смещена модель ровно на столько же,
	// на сколько смещён мир, чтобы ракета лежала на своём пути, а не рядом с ним.
	model.position.copy(position).add(flightWorld.position)
		.addScaledVector(modelCentre, -model.scale.x);
	// Нос разворачивается по направлению пути. На спуске направление почти противоположно вертикали, и
	// именно поэтому ракета видна летящей носом вниз, а не застывшей как в обычном виде.
	model.quaternion.setFromUnitVectors(up, direction);
	// Купол держится за вертикаль мира, а не за ось ракеты: как бы ни наклонилась ракета, купол остаётся
	// над ней, потому что парашют висит против силы тяжести, а не вдоль корпуса.
	if (flightChute?.visible) {
		const base = modelSpan * 1.8;
		flightChute.position.copy(position).addScaledVector(up, base + flightChute.userData.height / 2);
		flightCord.geometry.setFromPoints([
			position.clone().addScaledVector(up, modelSpan),
			position.clone().addScaledVector(up, base)]);
	}
	const flown = series.filter((sample) => sample[0] <= (flightCursor ?? 0)).length;
	flightFlown.geometry.setDrawRange(0, Math.max(1, flown));
	flyReadout.dataset.height = Math.max(0, at[1]).toFixed(1);
	flyReadout.dataset.tilt = (gamma * 180 / Math.PI).toFixed(1);
}

/** Включает и выключает пролёт в 3D, возвращая камере расстояние, которое ей положено в этом режиме. */
function applyFlightView() {
	const on = fly3dEl?.checked ?? false;
	flightWorld.visible = on && !!flightFlown;
	// Камера отстоит ровно настолько, чтобы в кадр влез весь пролёт вместе с куполом над ракетой:
	// половина видимой высоты на таком расстоянии равна distance·tan(fov/2), поэтому distance считается
	// от угла зрения, а не подбирается на глаз. На глаз получалось 1.25 и 1.45 ширины пролёта, и в обоих
	// случаях апогей с куполом стояли впритык к верхнему краю.
	distance = on && flightSpan
		? (flightSpan / 2 + modelSpan * 3) / Math.tan(camera.fov * Math.PI / 360)
		: modelDistance;
	if (on && !orbitBeforeFlight) {
		// Ось ракеты в данных сетки не совпадает с вертикалью экрана: без поворота орбиты горизонт уезжал
		// бы вбок, а ракета легла бы поперёк кадра. Поворот берётся из той же таблицы, из которой берут
		// ось сноса, — иначе пролёт и картинка разошлись бы по осям. Плюс 13° вниз, чтобы земля осталась
		// плоскостью с клетками, а не линией.
		const frame = FLIGHT_FRAMES[axialAxis];
		orbitBeforeFlight = { x: rotation.x, y: rotation.y };
		rotation.x = frame.x + 0.22;
		rotation.y = frame.y;
	} else if (!on && orbitBeforeFlight) {
		rotation.x = orbitBeforeFlight.x;
		rotation.y = orbitBeforeFlight.y;
		orbitBeforeFlight = null;
	}
	// Модель в пролёте приближают втрое: на фоне пролёта в 300 м она и в самом деле точка, но точку
	// высотой в восемь пикселей человек не увидит и решит, что пролёт не работает.
	if (model) {
		model.scale.setScalar(on ? 3 : 1);
		if (!on) {
			// В пролёте модель носило по пути и наклоняло; выключенный пролёт обязан вернуть ей покоящуюся
			// позу, иначе она останется висеть в той точке, где её застал переключатель.
			model.position.copy(modelCentre).negate();
			model.quaternion.identity();
		}
	}
	// Числа режима читаются щупом со страницы: по ним видно, что пролёт в 3D действительно сжал высоту
	// и отодвинул камеру, а не остался обычным видом модели.
	sceneEl.dataset.flight = on
		? `ось ${axialAxis} · высота сжата до ${flightSpan.toFixed(0)} ед · ${flightUnits.toFixed(3)} ед/м · камера ${distance.toFixed(0)} ед`
		: 'нет';
	applyTransform();
	placeFlightWorld();
	// Подпись под графиком принадлежит ему, а не переключателю, поэтому дописывается там; здесь
	// достаточно перерисовать график, чтобы она появилась вместе с режимом.
	if (lastFlight) {
		drawTrajectory(lastFlight);
	}
}

/**
 * Draws the trajectory the server sampled: altitude and total velocity against time, each scaled to its
 * own maximum, with the events of the flight marked on the same time axis. The two curves answer two
 * different questions, so they do not share a scale; the caption above names which is which, because a
 * second axis in this space would be unreadable.
 */
function drawTrajectory(flight) {
	const ratio = window.devicePixelRatio || 1;
	const width = Math.max(320, trajectoryEl.clientWidth);
	const height = trajectoryEl.clientHeight || 150;
	if (trajectoryEl.width !== Math.round(width * ratio) || trajectoryEl.height !== Math.round(height * ratio)) {
		trajectoryEl.width = Math.round(width * ratio);
		trajectoryEl.height = Math.round(height * ratio);
	}
	const ctx = trajectoryEl.getContext('2d');
	ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
	ctx.clearRect(0, 0, width, height);
	ctx.font = '10px ui-monospace, Consolas, monospace';

	const series = flight?.series ?? [];
	if (series.length < 2) {
		ctx.fillStyle = '#93a0ac';
		ctx.fillText('траектории нет', 12, 18);
		trajectoryMap = null;
		return;
	}

	const pad = { left: 46, right: 12, top: 14, bottom: 18 };
	const plotWidth = width - pad.left - pad.right;
	const plotHeight = height - pad.top - pad.bottom;
	let timeMax = 0;
	let altitudeMax = 0;
	let velocityMax = 0;
	for (const [time, altitude, velocity] of series) {
		timeMax = Math.max(timeMax, time);
		altitudeMax = Math.max(altitudeMax, altitude);
		velocityMax = Math.max(velocityMax, velocity);
	}
	// Другая ветвь летит по своей шкале времени, но по той же шкале высоты: иначе две кривые на одном
	// графике сравнивали бы уже перерисованное, а не одно и то же.
	for (const [, branch] of flight.otherBranches ?? []) {
		for (const [time, altitude] of branch) {
			timeMax = Math.max(timeMax, time);
			altitudeMax = Math.max(altitudeMax, altitude);
		}
	}
	timeMax = timeMax || 1;
	altitudeMax = altitudeMax || 1;
	velocityMax = velocityMax || 1;

	const xOf = (time) => pad.left + (time / timeMax) * plotWidth;
	trajectoryMap = { left: pad.left, width: plotWidth, timeMax };
	const yOfAltitude = (altitude) => pad.top + plotHeight - (altitude / altitudeMax) * plotHeight;
	const yOfVelocity = (velocity) => pad.top + plotHeight - (velocity / velocityMax) * plotHeight;

	ctx.strokeStyle = '#3a424b';
	ctx.beginPath();
	ctx.moveTo(pad.left, pad.top);
	ctx.lineTo(pad.left, pad.top + plotHeight);
	ctx.lineTo(pad.left + plotWidth, pad.top + plotHeight);
	ctx.stroke();

	ctx.fillStyle = '#93a0ac';
	ctx.fillText(`${Math.round(altitudeMax)} м`, 6, pad.top + 8);
	ctx.fillText(`${timeMax.toFixed(1)} с`, width - pad.right - 34, height - 5);

	// The events the core named go under the curves: a marker read as a place on the timeline, not a wall.
	const marked = (flight.moments ?? []).filter(([type]) => momentLabels[type]);
	for (const [, time] of marked) {
		const x = xOf(time);
		ctx.strokeStyle = '#5a6570';
		ctx.setLineDash([2, 3]);
		ctx.beginPath();
		ctx.moveTo(x, pad.top);
		ctx.lineTo(x, pad.top + plotHeight);
		ctx.stroke();
		ctx.setLineDash([]);
	}

	ctx.fillStyle = '#93a0ac';
	// Подписи расставляются по четырём строкам с проверкой наложений: конструктор упаковывает четыре
	// события в одну десятую секунды, а на шкале минуты это несколько пикселей, где две подписи рядом
	// Подписи ставятся только у этих событий: на шкале в минуту восемь событий первых четырёх секунд
	// стоят в нескольких пикселях друг от друга, и восемь подписей превращали левый край в нечитаемую
	// кашу. Остальные остаются штрихами и перечисляются со своим временем в строке под графиком.
	const rows = [];
	for (const [type, time] of marked) {
		if (!plottedMoments.has(type)) {
			continue;
		}
		const text = momentLabels[type];
		const textWidth = ctx.measureText(text).width;
		let x = Math.min(xOf(time) + 3, width - pad.right - textWidth - 2);
		let row = 0;
		while (row < 2 && rows[row] !== undefined && x + textWidth > rows[row]) {
			row++;
		}
		if (row >= 2) {
			continue;
		}
		ctx.fillText(text, x, pad.top + 9 + row * 11);
		rows[row] = x + textWidth + 6;
	}

	ctx.strokeStyle = '#b6c2cf';
	ctx.beginPath();
	series.forEach(([time, altitude], index) => {
		const x = xOf(time);
		const y = yOfAltitude(altitude);
		index === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y);
	});
	ctx.stroke();

	ctx.strokeStyle = '#7fb6d8';
	ctx.setLineDash([4, 3]);
	ctx.beginPath();
	series.forEach(([time, , velocity], index) => {
		const x = xOf(time);
		const y = yOfVelocity(velocity);
		index === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y);
	});
	ctx.stroke();
	ctx.setLineDash([]);

	// Отделившаяся ступень: числа про неё молчат, потому что считает другая ветвь, но на timeline её
	// полезно видеть — янтарным, отличным и по цвету, и по яркости от обеих основных линий.
	for (const [, branch] of flight.otherBranches ?? []) {
		ctx.strokeStyle = '#d9a441';
		ctx.beginPath();
		branch.forEach(([time, altitude], index) => {
			const x = xOf(time);
			const y = yOfAltitude(altitude);
			index === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y);
		});
		ctx.stroke();
	}

	// Линейка пролёта поверх кривых: вертикаль в выбранном моменте и значок ракеты на кривой высоты.
	// Бледным янтарным, а не тем же цветом, чем рисется вторая ветвь: линия и так вертикальна, но
	// различаться им надо и по тону, и по яркости — на случай цветовой слепоты.
	if (flightCursor !== null && flightCursor >= 0 && flightCursor <= timeMax) {
		const cursorX = xOf(flightCursor);
		const point = sampleFlight(series, flightCursor);
		ctx.strokeStyle = '#ffdca8';
		ctx.lineWidth = 1.5;
		ctx.beginPath();
		ctx.moveTo(cursorX, pad.top);
		ctx.lineTo(cursorX, pad.top + plotHeight);
		ctx.stroke();
		ctx.lineWidth = 1;
		if (point) {
			drawFlightGlyph(ctx, cursorX, yOfAltitude(point[1]), point[2] >= 0,
				chuteDeployedBy(flight, flightCursor));
		}
	}

	// Подпись под графиком делает две работы: называет линии и перечисляет события со временем. В тексте
	// им тесно не бывает, в отличие от нескольких пикселей шкалы, и список читается целиком.
	const curveNames = [(flight.otherBranches ?? []).length
		? 'высота основной ветви над стартом сплошной · скорость пунктиром · '
			+ `${(flight.otherBranches ?? []).map(([name]) => name).join(', ')} — янтарным`
		: 'высота над стартом сплошной · скорость пунктиром'];
	if (marked.length) {
		curveNames.push('события, с: ' + marked.map(([type, time]) => `${momentLabels[type]} ${time.toFixed(1)}`).join(', '));
	}
	// Пролёт в 3D иначе не объяснить: высота сжата, модель приближена, и без подписи человек примет
	// одну шкалу за другую, а модель — на нарисованную, а не на настоящую.
	trajectoryCaptionEl.textContent = curveNames.join(' · ')
		+ (flightWorld.visible
			? ' · пролёт в 3D: весь пролёт вписан в 8 длин ракеты, модель приближена втрое, отделившаяся ступень и купол показаны по секундам из событий расчёта — это показатель, а не второй расчёт'
			: '');
}

/**
 * 2D-схема — боковой вид того же дизайна, что рисует 3D-вид: те же треугольники, спроецированные на
 * плоскость оси. Отдельной модели у схемы нет, поэтому её габариты обязаны совпадать с габаритами
 * сетки, и проверяется это числами, а не глазом.
 *
 * <p>Осью схемы берётся самое длинное направление габарита, вертикалью — следующее за ним: ракета —
 * стержень, и при таком выборе стабилизаторы попадают на вид целиком. Масштаб один на оба направления,
 * иначе схема врёт о пропорциях, а высота поля диктуется не шириной, а поперечником — он меньше.</p>
 */
function drawFigure() {
	const ratio = window.devicePixelRatio || 1;
	const width = Math.max(320, figureEl.clientWidth);
	const height = figureEl.clientHeight || 200;
	if (figureEl.width !== Math.round(width * ratio) || figureEl.height !== Math.round(height * ratio)) {
		figureEl.width = Math.round(width * ratio);
		figureEl.height = Math.round(height * ratio);
	}
	const ctx = figureEl.getContext('2d');
	ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
	ctx.clearRect(0, 0, width, height);
	ctx.font = '10px ui-monospace, Consolas, monospace';

	const data = lastFigure;
	const spans = [0, 1, 2].map((axis) => (data ? data.boundsMax[axis] - data.boundsMin[axis] : 0));
	const axes = [0, 1, 2].sort((a, b) => spans[b] - spans[a]);
	const axial = axes[0];
	const vertical = axes[1];
	if (!data || spans[axial] <= 0 || spans[vertical] <= 0) {
		ctx.fillStyle = '#93a0ac';
		ctx.fillText('схемы нет', 12, 18);
		figureCaptionEl.textContent = '';
		figureMap = null;
		return;
	}

	const pad = { left: 54, right: 18, top: 28, bottom: 30 };
	const plotWidth = width - pad.left - pad.right;
	const plotHeight = height - pad.top - pad.bottom;
	const pxPerUnit = Math.min(plotWidth / spans[axial], plotHeight / spans[vertical]);
	// Габаритный бокс центрируется в поле по середине своего размаха, а ось ракеты ищется тем же
	// преобразованием: из-за стабилизаторов геометрия вокруг оси несимметрична, и центр бокса осью не
	// является. Считается именно середина бокса, а не половина его размаха: при несимметричном боксе
	// размах поставил бы рисунок за нижний край canvas, и нижняя половина корпуса пропала бы.
	const offset = {
		x: pad.left + (plotWidth - spans[axial] * pxPerUnit) / 2,
		y: pad.top + plotHeight / 2
			+ (data.boundsMin[vertical] + data.boundsMax[vertical]) / 2 * pxPerUnit
	};
	const xOf = (along) => offset.x + (along - data.boundsMin[axial]) * pxPerUnit;
	const yOf = (across) => offset.y - across * pxPerUnit;
	figureMap = { axial, vertical, pxPerUnit, offset, boundsMin: data.boundsMin };

	// Крайние контуры считаются по колонкам: по корзинке на пиксель ширины, в них заносятся крайние
	// точки каждой спроецированной стороны. Заливать сами треугольники нельзя: замкнутая поверхность
	// проецируется обеими своими сторонами, передняя и задняя половины дают противоположную обводку, и
	// по правилу nonzero они гасят друг друга — внутри силуэта оставалась бы дыра.
	const columns = Math.max(2, Math.round(plotWidth));
	const top = new Float64Array(columns).fill(Infinity);
	const bottom = new Float64Array(columns).fill(-Infinity);
	const positions = data.positions;
	const indices = data.indices;
	projectEdges(positions, indices, 0, indices.length, axial, vertical, xOf, yOf, top, bottom, columns, pad.left);

	ctx.fillStyle = 'rgba(159, 199, 176, 0.35)';
	ctx.strokeStyle = '#b6c2cf';
	traceEnvelope(ctx, top, bottom, columns, pad.left);
	ctx.fill();
	ctx.stroke();

	// Выбранная деталь подсвечивается своим контуром поверх силуэта: без этого выбор был бы виден только
	// в дереве, а на схеме деталь терялась бы внутри корпуса — ровно как в жизни.
	const piece = parts.find((candidate) => candidate.id === selectedId);
	let pieceText = '';
	if (piece) {
		const pieceTop = new Float64Array(columns).fill(Infinity);
		const pieceBottom = new Float64Array(columns).fill(-Infinity);
		for (const [, , indexStart, indexCount] of piece.slices) {
			projectEdges(positions, indices, indexStart, indexCount, axial, vertical, xOf, yOf,
				pieceTop, pieceBottom, columns, pad.left);
		}
		ctx.fillStyle = 'rgba(255, 195, 107, 0.5)';
		traceEnvelope(ctx, pieceTop, pieceBottom, columns, pad.left);
		ctx.fill();

		// Размеры выбранной детали считаются по её собственным вершинам: схема обязана показать те же
		// 150 мм длины и 40 мм диаметра, что стоят в полях панели, иначе она рисует не тот дизайн.
		const along = [Infinity, -Infinity];
		const across = [Infinity, -Infinity];
		for (const [vertexStart, vertexCount] of piece.slices) {
			for (let vertex = vertexStart; vertex < vertexStart + vertexCount; vertex++) {
				const at = vertex * 3;
				along[0] = Math.min(along[0], positions[at + axial]);
				along[1] = Math.max(along[1], positions[at + axial]);
				across[0] = Math.min(across[0], positions[at + vertical]);
				across[1] = Math.max(across[1], positions[at + vertical]);
			}
		}
		// У самой ракеты своей геометрии нет — её рисуют дети, — и из пустого среза размеры вышли бы
		// «-Infinity × -Infinity»: деталь без треугольников остаётся без размеров, но с именем. Для неё
		// числа выше и есть её размеры, поэтому вслух говорится это, а не диагноз про геометрию.
		if (isFinite(along[0])) {
			pieceText = ` · ${piece.name}: ${((along[1] - along[0]) / meshScale * 1000).toFixed(1)}`
				+ ` × ${((across[1] - across[0]) / meshScale * 1000).toFixed(1)} мм`;
		} else {
			pieceText = ` · ${piece.name}: габариты всей ракеты`;
		}
	}

	// Ось корпуса — штрихом: она объясняет, почему силуэт сверху и снизу зеркален, и служит базой для
	// меток CG и CP, которые ставятся не от края поля, а от нуля поперечной координаты.
	const axisY = yOf(0);
	ctx.strokeStyle = '#5a6570';
	ctx.setLineDash([4, 3]);
	ctx.beginPath();
	ctx.moveTo(pad.left, axisY);
	ctx.lineTo(pad.left + plotWidth, axisY);
	ctx.stroke();
	ctx.setLineDash([]);

	const stats = report?.stats;
	// CG и CP различаются не только цветом, но и яркостью, штрихом и формой подписи: цвет один в пару
	// таких меток не читается ни у кого, кто различает цвета плохо.
	if (stats) {
		const cgLabel = `CG ${millimeters(stats.cgX)}`;
		const cpLabel = `CP ${millimeters(stats.cpX)}`;
		const cgAt = data.boundsMin[axial] + stats.cgX * meshScale;
		const cpAt = data.boundsMin[axial] + stats.cpX * meshScale;
		markCentre(ctx, xOf(cgAt), axisY, pad.left, plotWidth, '#ffdca8', 'CG', millimeters(stats.cgX), 0);
		// Запас устойчивости в 36 мм — это 24 px, а подпись «CG 189 мм» шире: вторая метка уходит на
		// строку ниже, иначе две подписи сливаются в «CG 189 ммCP 225 мм», как это и было.
		const crowded = Math.abs(xOf(cpAt) - xOf(cgAt)) < ctx.measureText(cgLabel).width + 8;
		markCentre(ctx, xOf(cpAt), axisY, pad.left, plotWidth, '#7fb6d8', 'CP', millimeters(stats.cpX),
			crowded ? 1 : 0);
	}

	// Размерная линия общей длины внизу: она единственная даёт масштабу опору — без числа рядом схему
	// нельзя ни проверить, ни перенести на бумагу.
	const lengthMm = spans[axial] / meshScale * 1000;
	const acrossMm = spans[vertical] / meshScale * 1000;
	const dimY = height - pad.bottom + 14;
	ctx.strokeStyle = '#93a0ac';
	ctx.beginPath();
	ctx.moveTo(xOf(data.boundsMin[axial]), dimY);
	ctx.lineTo(xOf(data.boundsMax[axial]), dimY);
	ctx.moveTo(xOf(data.boundsMin[axial]), dimY - 4);
	ctx.lineTo(xOf(data.boundsMin[axial]), dimY + 4);
	ctx.moveTo(xOf(data.boundsMax[axial]), dimY - 4);
	ctx.lineTo(xOf(data.boundsMax[axial]), dimY + 4);
	ctx.stroke();
	ctx.fillStyle = '#b6c2cf';
	ctx.textAlign = 'center';
	ctx.fillText(`${lengthMm.toFixed(1)} мм`, (xOf(data.boundsMin[axial]) + xOf(data.boundsMax[axial])) / 2, dimY - 7);

	// Поперечник — той же размерной логикой, но у левого края: он отвечает на вопрос «пройдёт ли в
	// трубу» и его удобно сравнивать с калибром из строки чисел.
	ctx.beginPath();
	ctx.moveTo(pad.left - 16, yOf(data.boundsMax[vertical]));
	ctx.lineTo(pad.left - 16, yOf(data.boundsMin[vertical]));
	ctx.moveTo(pad.left - 20, yOf(data.boundsMax[vertical]));
	ctx.lineTo(pad.left - 12, yOf(data.boundsMax[vertical]));
	ctx.moveTo(pad.left - 20, yOf(data.boundsMin[vertical]));
	ctx.lineTo(pad.left - 12, yOf(data.boundsMin[vertical]));
	ctx.stroke();
	ctx.textAlign = 'right';
	ctx.fillText(`${acrossMm.toFixed(1)}`, pad.left - 22, (yOf(data.boundsMax[vertical]) + yOf(data.boundsMin[vertical])) / 2 + 3);

	// Числа схемы дублируются в DOM: сверять их надо с числами сервера, а не с картинкой на глаз.
	document.documentElement.dataset.figure = `${lengthMm.toFixed(1)}x${acrossMm.toFixed(1)}`;
	figureCaptionEl.textContent = `длина ${lengthMm.toFixed(1)} мм · поперечник ${acrossMm.toFixed(1)} мм`
		+ ` · CG ${millimeters(stats?.cgX)} · CP ${millimeters(stats?.cpX)}` + pieceText;
}

/** Заносит треугольники диапазона индексов в крайние контуры колонок проекции. */
/**
 * Клик по схеме выбирает деталь. Под точкой курсора их лежит несколько — стабилизатор внутри корпуса,
 * корпус внутри ступени, — поэтому берётся самая маленькая из накрывших точку: именно в неё человек и
 * целился. Габариты берутся по вершинам срезов, то есть по тем же числам, что рисуют схему.
 */
function pickFromFigure(event) {
	if (!lastFigure || !figureMap) {
		return;
	}
	const rect = figureEl.getBoundingClientRect();
	const along = (event.clientX - rect.left - figureMap.offset.x) / figureMap.pxPerUnit
		+ figureMap.boundsMin[figureMap.axial];
	const across = (figureMap.offset.y - (event.clientY - rect.top)) / figureMap.pxPerUnit;
	const positions = lastFigure.positions;

	let chosen = null;
	let smallest = Infinity;
	for (const part of parts) {
		let alongMin = Infinity;
		let alongMax = -Infinity;
		let acrossMin = Infinity;
		let acrossMax = -Infinity;
		for (const [vertexStart, vertexCount] of part.slices) {
			for (let vertex = vertexStart; vertex < vertexStart + vertexCount; vertex++) {
				const at = vertex * 3;
				const alongValue = positions[at + figureMap.axial];
				const acrossValue = positions[at + figureMap.vertical];
				alongMin = Math.min(alongMin, alongValue);
				alongMax = Math.max(alongMax, alongValue);
				acrossMin = Math.min(acrossMin, acrossValue);
				acrossMax = Math.max(acrossMax, acrossValue);
			}
		}
		if (!isFinite(alongMin) || along < alongMin || along > alongMax
				|| across < acrossMin || across > acrossMax) {
			continue;
		}
		const area = (alongMax - alongMin) * (acrossMax - acrossMin);
		if (area < smallest) {
			smallest = area;
			chosen = part;
		}
	}
	if (chosen) {
		selectPart(chosen.id);
	}
}

function projectEdges(positions, indices, indexStart, indexCount, axial, vertical, xOf, yOf, top, bottom,
	columns, left) {
	for (let i = indexStart; i < indexStart + indexCount; i += 3) {
		const x = [0, 0, 0];
		const y = [0, 0, 0];
		for (let k = 0; k < 3; k++) {
			const at = indices[i + k] * 3;
			x[k] = xOf(positions[at + axial]);
			y[k] = yOf(positions[at + vertical]);
		}
		for (let k = 0; k < 3; k++) {
			recordEdge(top, bottom, columns, left, x[k], y[k], x[(k + 1) % 3], y[(k + 1) % 3]);
		}
	}
}

/**
 * Замыкает крайние контуры в путь: верх идёт слева направо, низ — обратно. Пустая колонка означает
 * разрыв, и следующий силуэт начинается с нового пера, а не тянется через пропуск.
 */
function traceEnvelope(ctx, top, bottom, columns, left) {
	ctx.beginPath();
	let start = -1;
	for (let column = 0; column <= columns; column++) {
		const covered = column < columns && isFinite(top[column]);
		if (covered && start < 0) {
			start = column;
			continue;
		}
		if (covered || start < 0) {
			continue;
		}
		ctx.moveTo(left + start + 0.5, top[start]);
		for (let filled = start + 1; filled < column; filled++) {
			ctx.lineTo(left + filled + 0.5, top[filled]);
		}
		for (let filled = column - 1; filled >= start; filled--) {
			ctx.lineTo(left + filled + 0.5, bottom[filled]);
		}
		ctx.closePath();
		start = -1;
	}
}

/** Заносит спроецированную сторону силуэта в крайние контуры покрываемых ею колонок. */
function recordEdge(top, bottom, columnCount, left, x1, y1, x2, y2) {
	const c1 = Math.min(columnCount - 1, Math.max(0, Math.floor(x1 - left)));
	const c2 = Math.min(columnCount - 1, Math.max(0, Math.floor(x2 - left)));
	recordEdgePoint(top, bottom, c1, y1);
	recordEdgePoint(top, bottom, c2, y2);

	const dx = x2 - x1;
	if (dx === 0) {
		return;
	}
	for (let column = Math.min(c1, c2); column <= Math.max(c1, c2); column++) {
		const t = (left + column + 0.5 - x1) / dx;
		if (t <= 0 || t >= 1) {
			continue;
		}
		recordEdgePoint(top, bottom, column, y1 + (y2 - y1) * t);
	}
}

function recordEdgePoint(top, bottom, column, y) {
	if (column < 0 || column >= top.length) {
		return;
	}
	if (y < top[column]) {
		top[column] = y;
	}
	if (y > bottom[column]) {
		bottom[column] = y;
	}
}

/**
 * Метка центра тяжести или центра давления: штрих от оси вверх и подпись над силуэтом. Значение вне
 * корпуса меткой не показывается — на схеме его всё равно не видно, а число подписи говорит само за себя.
 */
function markCentre(ctx, x, axisY, plotLeft, plotWidth, color, caption, label, row) {
	if (!isFinite(x) || x < plotLeft || x > plotLeft + plotWidth) {
		return;
	}
	ctx.strokeStyle = color;
	ctx.beginPath();
	ctx.moveTo(x, axisY);
	ctx.lineTo(x, 16);
	ctx.stroke();
	ctx.fillStyle = color;
	ctx.textAlign = 'left';
	ctx.fillText(`${caption} ${label}`, x + 3, 12 + (row || 0) * 11);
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
		const answer = await response.json();
		// В адресную строку попадает тот размер, который сервер подтвердил, а не тот, который просил
		// ползунок: значение вне диапазона ядро вправе не принять, и ссылка тогда ведёт к настоящему дизайну.
		const applied = answer.dimensions.find((entry) => entry.name === name);
		if (applied) {
			setUrlParam(name, String(applied.value));
		}
		await redrawAfterChange(answer, started);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

/**
 * Redraws everything a change on the server touches — the numbers, the sliders, the model, the panel of
 * the selected component and the flight. {@code /api/param} and {@code /api/component} answer with the
 * same statics, so both come through here. The flight goes last because the engine costs more than all
 * the rest together, and a redrawn model is worth more to the person at the control than the new apogee.
 */
async function redrawAfterChange(answer, started, rereadPanel = false) {
	report = answer;
	const statsMillis = Math.round(performance.now() - started);

	renderStats(answer);
	renderControls(answer.dimensions);
	setUndoState(answer.undo);
	const data = await fetchMesh();
	parts = await fetchTree();
	applyMesh(data, parts);
	renderTree(parts);
	drawFigure();
	// У panel уже готовые значения в том же ответе; после ползунка их там нет, и панель перечитывается.
	// После мотора — перечитывается всегда: ответ описывает деталь-монт, а человек стоит на узле
	// «двигатель», и ряд этого узла живёт своим запросом.
	if (answer.component && !rereadPanel) {
		addableTypes = answer.addable ?? [];
		drawParams(answer.component);
	} else {
		await renderComponentPanel(selectedId);
	}
	const flight = await fetchFlight();
	renderFlight(flight);
	setStatus(`${data.vertexCount} вершин / ${data.indexCount / 3} треугольников · `
		+ `статика ${statsMillis} мс`
		+ (flight.millis !== undefined ? ` · полёт ${flight.millis} мс` : '')
		+ ` · всего ${Math.round(performance.now() - started)} мс`);
}

/**
 * Кнопки отмены по состоянию сервера: ядро знает, есть ли что отменять и что именно, и подпись позиции
 * уходит в подсказку — «Отменить» вслепую на телефоне означает «нажми и посмотри».
 */
function setUndoState(state) {
	if (!state) {
		undoButton.disabled = true;
		redoButton.disabled = true;
		undoButton.title = '';
		redoButton.title = '';
		historySelect.textContent = '';
		historySelect.disabled = true;
		undoPosition = 0;
		return;
	}
	undoButton.disabled = !state.canUndo;
	redoButton.disabled = !state.canRedo;
	// Ядро отдаёт подпись позиции равной null, когда шаг истории есть, а подписать ему нечего (например,
	// сразу после отмены). Пустая подсказка на телефоне читается как «кнопка сломалась», поэтому у неё
	// есть нейтральный текст.
	undoButton.title = state.undo || 'прежнее состояние';
	redoButton.title = state.redo || 'следующее состояние';
	// Список шагов — те же подписи, что ядро копит для меню настолки, только рядом с курсором: человек
	// откатывается туда, где помнил ошибку, а не жмёт «Отменить» наугад пять раз. Строка списка отвечает
	// на вопрос «сколько перемен применено», поэтому у списка есть нижняя строка с нулём — «исходный
	// дизайн», в него тоже надо уметь откатиться. Строки без подписи сервер не отдаёт: показывать их
	// нечем, а человек считал бы, что же там было.
	const steps = state.steps ?? [];
	undoPosition = state.applied ?? 0;
	historySelect.textContent = '';
	for (let index = steps.length; index >= 1; index--) {
		const option = document.createElement('option');
		option.value = String(index);
		option.textContent = `${steps[index - 1][2] ? '↻' : '·'} ${steps[index - 1][1]}`;
		historySelect.append(option);
	}
	const origin = document.createElement('option');
	origin.value = '0';
	origin.textContent = 'исходный дизайн';
	historySelect.append(origin);
	historySelect.disabled = steps.length < 1;
	historySelect.value = String(undoPosition);
	historySelect.title = `применено ${undoPosition} из ${steps.length}`
		+ '; ↻ помечает то, что уже отменено и ждёт возврата';
}

/**
 * Переход к выбранному шагу истории. Ядро умеет ходить только по одному состоянию, но шаганием занимается
 * сервер: страница отдаёт ему строку списка одним запросом и получает один ответ, а проверяет по числу из
 * ответа сервера, а не по своему счёту — отмена может схлопнуться, и тогда шагов окажется меньше, чем
 * казалось выбранной строке.
 */
async function jumpToStep(target) {
	await undoRedo('/api/undo', `переход к шагу ${target + 1}`, target);
	if (undoPosition !== target) {
		setStatus(`история не дошла до шага ${target + 1}`, true);
	}
}

/**
 * Один шаг назад или вперёд, либо переход к строке списка, если передан номер {@to}. Ответ — тот же отчёт,
 * что после правки, поэтому и перерисовка общая. Если сервер говорит, что шагать некуда, это не ошибка:
 * кнопка лишь успела быть нажатой, пока состояние не дошло до страницы.
 */
async function undoRedo(path, caption, to) {
	const started = performance.now();
	try {
		const response = await fetch(`${path}?component=${encodeURIComponent(selectedId ?? '')}`
			+ (to === undefined ? '' : `&to=${to}`), { method: 'POST' });
		if (response.status === 409) {
			setUndoState(null);
			setStatus(await response.text());
			return;
		}
		if (!response.ok) {
			setStatus(await response.text(), true);
			return;
		}
		const answer = await response.json();
		// Отмена может вернуть компонент, которого выбор уже не имеет (добавленную деталь отменили),
		// поэтому выбор берётся из ответа, а не остаётся тем, что было до нажатия.
		if (answer.component) {
			selectedId = answer.component.id;
			setUrlParam('sel', selectedId);
		}
		await redrawAfterChange(answer, started, true);
		setStatus(`${caption} · ${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		setStatus(`ошибка: ${error.message}`, true);
	}
}

async function loadModel(path) {
	loadButton.disabled = true;
	setStatus('загрузка…');
	// Новый файл — новая история: сервер при загрузке получает другой документ, и отменять в нём нечего.
	setUndoState(null);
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
		// Открытие дизайна сбрасывает условия на дефолт ядра, поэтому адресная строка — источник истины:
		// перезагрузка страницы или ссылка на прогон обязаны вернуть именно тот ветер и ту высоту, а не
		// молча начать считать заново с настройками запуска.
		// Файл туда же: ссылка без него открывала бы модель по умолчанию и применяла параметры к ней.
		if (!uploadEl.files[0] && path) {
			setUrlParam('file', path);
		}
		const query = new URLSearchParams(window.location.search);
		// Какой компонент выбран — тоже в адресе: ссылка обязана вернуть не только те же размеры, но и
		// открытую панель той же детали. Без него выбирается сама ракета, как это делает настолка.
		const wanted = query.get('sel');
		selectedId = parts.some((part) => part.id === wanted) ? wanted : '';
		applySelection();
		drawFigure();
		await renderComponentPanel(selectedId);
		pendingConfiguration = query.get('conf');
		const flight = await fetchFlight(conditionsFromQuery(query));
		renderFlight(flight);
		setStatus(`${data.vertexCount} вершин / ${data.indexCount / 3} треугольников · ${source} · `
			+ `${Math.round(performance.now() - started)} мс`);
	} catch (error) {
		// Пустая страница после ошибки без подсказки выглядит сломанной: человек не обязан догадываться,
		// что путь в поле можно заменить целиком, а не починять то, что в нём написано.
		setStatus(`ошибка: ${error.message} · дизайн можно выбрать в списке`, true);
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
 * Списки дизайнов, которые сервер видит сам. Абсолютный путь пальцем не набрать, а опечатка в нём
 * оставляла страницу с ошибкой и пустой моделью — со списком путь можно не печатать вовсе.
 */
async function fillDesignList() {
	try {
		const answer = await (await fetch('/api/files')).json();
		for (const group of answer.directories ?? []) {
			const folder = document.createElement('optgroup');
			folder.label = group.role === 'examples' ? 'примеры ядра' : 'файлы в корне репозитория';
			for (const design of group.designs) {
				const option = document.createElement('option');
				option.value = design.path;
				option.textContent = design.name;
				folder.appendChild(option);
			}
			examplesEl.appendChild(folder);
		}
		// Открытый файл лежит не только в этих двух каталогах: это может быть фикстура или то, что
		// прислала ссылка. Своей строкой он попадает в список, и список показывает правду о том,
		// что сейчас открыто, а не только о том, что удалось угадать по каталогу.
		if (inputEl.value && !Array.from(examplesEl.options).some((option) => option.value === inputEl.value)) {
			const option = document.createElement('option');
			option.value = inputEl.value;
			option.textContent = inputEl.value.split(/[\\/]/).pop() + ' (открыт)';
			examplesEl.insertBefore(option, examplesEl.options[1]);
		}
	} catch (error) {
		// Список — только удобство: если его нет, поле пути работает как раньше.
		examplesEl.disabled = true;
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
		const response = await fetch('/api/save?write=1', { method: 'POST' });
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
		// Запись в файл не блокируется: если то же окно держит кто-то ещё, побеждает последнее
		// сохранение, и об этом человек должен узнать сразу, а не по пропавшим числам.
		const viewers = Number(response.headers.get('X-Ork-Viewers') || 0);
		// Номер формата пишет ядро, и всегда текущий (сегодня это 1.11), а не тот, который достаточно:
		// релизная настолка 1.10 такой файл откроет, но предупредит. Число в статусе — чтобы человек не
		// узнавал об этом по чужому «файл сохранён из более новой версии».
		const format = response.headers.get('X-Ork-Version');
		const written = response.headers.get('X-Ork-Written') || '';
		setStatus(`сохранено ${name} · ${(blob.size / 1024).toFixed(0)} КБ`
			+ (written ? ` · записано в ${written}` : ' · файл загружен, на сервер не писано')
			+ (format ? ` · формат ${format}` : '')
			+ (viewers > 0 ? ` · файл открыт ещё в ${viewers} ${viewers === 1 ? 'окне' : 'окнах'}` : ''));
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
		// Второй палец — не продолжение жеста: иначе он утаскивает вращение за собой на пустом месте.
		if (!event.isPrimary || dragging) {
			return;
		}
		dragging = true;
		lastX = event.clientX;
		lastY = event.clientY;
		canvas.setPointerCapture(event.pointerId);
	});
	canvas.addEventListener('pointermove', (event) => {
		if (!dragging) {
			return;
		}
		// Палец между кадрами прилетает пакетом, и в событии лежит только его последняя точка: без
		// сожжённых промежуточных точек путь жеста теряется, и вращение идёт ступенями. Мышь так
		// не работает — она отдаёт по одному событию на кадр, поэтому ею всё выглядит плавнее.
		const samples = event.getCoalescedEvents ? event.getCoalescedEvents() : [];
		for (const sample of samples.length ? samples : [event]) {
			rotation.y += (sample.clientX - lastX) * 0.01;
			rotation.x += (sample.clientY - lastY) * 0.01;
			lastX = sample.clientX;
			lastY = sample.clientY;
		}
		applyTransform();
	});
	// Палец уходит не только кистью: жест снимает сама страница, и без этого обработчика следующий
	// тащится рывком — старые координаты переживают отмену.
	const endDrag = () => {
		dragging = false;
	};
	canvas.addEventListener('pointerup', endDrag);
	canvas.addEventListener('pointercancel', endDrag);
	canvas.addEventListener('wheel', (event) => {
		event.preventDefault();
		distance *= event.deltaY > 0 ? 1.1 : 0.9;
		applyTransform();
	}, { passive: false });

	const query = new URLSearchParams(window.location.search);
	loadButton.addEventListener('click', () => loadModel(inputEl.value.trim()));
	uploadEl.addEventListener('change', () => loadModel(inputEl.value.trim()));
	saveButton.addEventListener('click', saveDesign);
	undoButton.addEventListener('click', () => undoRedo('/api/undo', 'отменено'));
	redoButton.addEventListener('click', () => undoRedo('/api/redo', 'вернуто'));
	historySelect.addEventListener('change', () => jumpToStep(Number(historySelect.value)));
	// Клавиатура та же, что в настолке: пять правок подряд без отмены — и дизайн уже не тот, что хотел.
	window.addEventListener('keydown', (event) => {
		// В поле работает собственный отменитель браузера: отменять текст, когда человек чинит число,
		// означает потерять набранное и не тронуть дизайн.
		if (/^(INPUT|SELECT|TEXTAREA)$/.test(event.target.tagName)) {
			return;
		}
		if (!event.ctrlKey && !event.metaKey) {
			return;
		}
		const key = event.key.toLowerCase();
		if (key !== 'z' && key !== 'y') {
			return;
		}
		// «Ctrl+Shift+Z» наравне с «Ctrl+Y»: жесты расходятся по браузерам, и помнить, какой из них
		// перехватил именно этот браузер, человек не должен.
		const forward = key === 'y' || event.shiftKey;
		event.preventDefault();
		undoRedo(forward ? '/api/redo' : '/api/undo', forward ? 'вернуто' : 'отменено');
	});
	// Курсор-указатель схема носила с самого своего появления: теперь клик по ней и выбирает деталь.
	figureEl.addEventListener('click', pickFromFigure);
	// Пролёт: кнопка пускает время, ползунок ставит его руками, клик по графику — туда же, но по
	// месту, куда показали. Кнопка при этом снимает «Паузу», иначе её надпись врёт о состоянии.
	flyButton.addEventListener('click', () => (flightPlaying ? stopFlight() : startFlight()));
	flyRange.addEventListener('input', () => {
		stopFlight();
		flightCursor = Number(flyRange.value);
		showFlightTime();
		drawTrajectory(lastFlight);
	});
	trajectoryEl.addEventListener('click', pickFlightTime);
	// Пролёт в 3D включается той же линейкой, что и график: галка меняет только то, чем линейка
	// управляет, — где показать ракету.
	fly3dEl?.addEventListener('change', applyFlightView);
	flyCsv?.addEventListener('click', downloadFlightCsv);
	seeThroughEl.addEventListener('change', applySeeThrough);
	applySeeThrough();

	// A ?file= in the page URL makes a rendered design a shareable link.
	inputEl.value = query.get('file') || await defaultPath();
	await fillDesignList();
	// Отметить в списке то, что уже открыто: если файл пришёл из списка, человек видит какой именно.
	examplesEl.value = inputEl.value;
	examplesEl.addEventListener('change', () => {
		if (examplesEl.value) {
			inputEl.value = examplesEl.value;
			loadModel(examplesEl.value);
		}
	});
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
