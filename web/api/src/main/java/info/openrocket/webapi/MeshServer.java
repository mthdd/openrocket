package info.openrocket.webapi;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import info.openrocket.core.startup.OpenRocketCore;
import info.openrocket.swing.gui.figure3d.constants.RenderingConstants;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Serves the triangle data of a design plus the debug page, on the JDK's built-in HTTP server:
 * {@code /} for the page, {@code /api/mesh} for the geometry, {@code /api/stats} for the static
 * numbers together with the dimensions that can be edited, {@code /api/param} to change one of them,
 * {@code /api/component} to read and change the parameters of one component of the tree,
 * {@code /api/add} and {@code /api/remove} to build the design up and take it apart again,
 * {@code /api/simulations} for the simulations a design carries, {@code /api/files} for the designs
 * the page can open without typing a path, and
 * {@code /api/health} for diagnostics. The design stays open in memory between requests, so a
 * dimension change does not reload the file.
 *
 * <p>The mesh body is big-endian and fixed-layout, so the client needs no JSON parsing for the
 * coordinates: {@code "ORM1"}, int32 vertexCount, int32 indexCount, float32 boundsMin[3],
 * float32 boundsMax[3], float32 positions[vertexCount*3], float32 normals[vertexCount*3],
 * uint32 indices[indexCount].</p>
 */
public final class MeshServer {

	// The same tracked sample the tests open; the server starts with this module as its working directory.
	private static final String DEFAULT_INPUT = "src/test/resources/lvl 2 rocket design.ork";
	private static final String DEFAULT_WEB_ROOT = "web";
	private static final int DEFAULT_PORT = 8081;

	private final Path webRoot;
	private final Sessions sessions = new Sessions();

	private MeshServer(Path webRoot) {
		this.webRoot = webRoot.toAbsolutePath();
	}

	public static void main(String[] args) throws Exception {
		int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
		Path defaultInput = Path.of(args.length > 1 ? args[1] : DEFAULT_INPUT).toAbsolutePath();
		Path webRoot = Path.of(args.length > 2 ? args[2] : DEFAULT_WEB_ROOT);

		System.out.println("java: " + System.getProperty("java.version") + " ("
				+ System.getProperty("java.vendor") + ")");
		System.out.println("default input: " + defaultInput);
		System.out.println("web root: " + webRoot.toAbsolutePath() + " (readable=" + Files.isDirectory(webRoot) + ")");

		OpenRocketCore.initialize();

		MeshServer server = new MeshServer(webRoot);
		HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
		http.createContext("/api/mesh", exchange -> server.handleMesh(exchange, defaultInput));
		http.createContext("/api/stats", exchange -> server.handleStats(exchange, defaultInput));
		http.createContext("/api/tree", exchange -> server.handleTree(exchange, defaultInput));
		http.createContext("/api/component", exchange -> server.handleComponent(exchange, defaultInput));
		http.createContext("/api/add", exchange -> server.handleAdd(exchange, defaultInput));
		http.createContext("/api/remove", exchange -> server.handleRemove(exchange, defaultInput));
		http.createContext("/api/duplicate", exchange -> server.handleDuplicate(exchange, defaultInput));
		http.createContext("/api/move", exchange -> server.handleMove(exchange, defaultInput));
		http.createContext("/api/motor", exchange -> server.handleMotor(exchange, defaultInput));
		http.createContext("/api/undo", exchange -> server.handleUndoRedo(exchange, defaultInput, true));
		http.createContext("/api/redo", exchange -> server.handleUndoRedo(exchange, defaultInput, false));
		http.createContext("/api/param", exchange -> server.handleParam(exchange, defaultInput));
		http.createContext("/api/simulate", exchange -> server.handleSimulate(exchange, defaultInput));
		http.createContext("/api/simulations", exchange -> server.handleSimulations(exchange, defaultInput));
		http.createContext("/api/wind", exchange -> server.handleWind(exchange, defaultInput));
		http.createContext("/api/save", exchange -> server.handleSave(exchange, defaultInput));
		http.createContext("/api/files", exchange -> server.handleFiles(exchange));
		http.createContext("/api/health", exchange -> server.handleText(exchange, server.health(defaultInput)));
		http.createContext("/", server::handleStatic);
		http.setExecutor(Executors.newFixedThreadPool(2));
		http.start();

		System.out.println("listening: http://127.0.0.1:" + port + "/");

		// Закрытая вкладка не обязана сообщать серверу, что её закрыли, — поэтому дизайны отдаёт
		// таймер: раз в минуту смотрим, кто молчал дольше лимита, и забываем таких.
		ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread watcher = new Thread(runnable, "web-api-sessions");
			watcher.setDaemon(true);
			return watcher;
		});
		janitor.scheduleWithFixedDelay(() -> {
			int givenUp = server.sessions.expireIdle();
			if (givenUp > 0) {
				System.out.println("sessions idle: +" + givenUp + " ушло, осталось "
						+ server.sessions.size());
			}
		}, 1, 1, TimeUnit.MINUTES);

		Thread.currentThread().join();
	}

	private String health(Path defaultInput) {
		return "java=" + System.getProperty("java.version")
				+ "\ndefaultInput=" + defaultInput
				+ "\ndefaultInputReadable=" + Files.isReadable(defaultInput)
				+ "\nsessions=" + sessions.size() + " " + sessions
				+ "\nwebRoot=" + webRoot;
	}

	/**
	 * Открытые дизайны — по одному на окно браузера. Ядро не разбирается в параллельных правках:
	 * компоненты не потокобезопасны, и два клиента, мирящиеся с одним документом, сбивают числа друг
	 * друга. Держим не больше восьми: сессия — это дерево с сеткой и симуляциями, и окна, о которых
	 * браузер забыл, не должны копить их до перезапуска сервера. Вытеснение тихое: следующий запрос
	 * такого окна откроет файл заново, как если бы человек открыл его второй раз.
	 */
	static final class Sessions {

		static final int MAX_SESSIONS = 8;

		/** Сколько минут окно может молчать, прежде чем сервер отдаст его дизайн другому. */
		static final long MAX_IDLE_MINUTES = 30;

		/** Порядок доступа, чтобы вытеснять ту, что молчала дольше всех, а не ту, что старше. */
		private final Map<String, Held> opened = new LinkedHashMap<>(4, 0.75f, true);
		private final long idleMillis;
		private final LongSupplier clock;

		Sessions() {
			this(MAX_IDLE_MINUTES * 60_000L, System::currentTimeMillis);
		}

		Sessions(long idleMillis, LongSupplier clock) {
			this.idleMillis = idleMillis;
			this.clock = clock;
		}

		/** Дизайн окна и момент, когда сервер видел про него последний запрос. */
		private static final class Held {
			private final DesignSession session = new DesignSession();
			private long lastSeen;

			private Held(long now) {
				this.lastSeen = now;
			}
		}

		DesignSession get(String key) {
			synchronized (opened) {
				long now = clock.getAsLong();
				Held held = opened.get(key);
				if (held != null) {
					held.lastSeen = now;
					return held.session;
				}
				held = new Held(now);
				opened.put(key, held);
				while (opened.size() > MAX_SESSIONS) {
					opened.remove(opened.keySet().iterator().next());
				}
				return held.session;
			}
		}

		/**
		 * Забывает дизайны окон, которые молчали дольше лимита: закрытая вкладка не должна держать
		 * дерево с сеткой и симуляциями до перезапуска сервера. Возвращает, сколько ушло.
		 */
		int expireIdle() {
			synchronized (opened) {
				long now = clock.getAsLong();
				int before = opened.size();
				opened.entrySet().removeIf(entry -> now - entry.getValue().lastSeen > idleMillis);
				return before - opened.size();
			}
		}

		/**
		 * Сколько чужих окон держат тот же файл. Запись не блокируется — побеждает последняя, — но
		 * человек должен видеть, что сохраняет поверх кого-то.
		 */
		int otherViewers(Path file, DesignSession mine) {
			if (file == null) {
				return 0;
			}
			synchronized (opened) {
				int count = 0;
				for (Held held : opened.values()) {
					if (held.session != mine && file.equals(held.session.source())) {
						count++;
					}
				}
				return count;
			}
		}

		int size() {
			synchronized (opened) {
				return opened.size();
			}
		}

		/** Для диагностики: какие окна сейчас держат дизайны (пустой ключ — окно без id). */
		@Override
		public String toString() {
			synchronized (opened) {
				return opened.keySet().toString();
			}
		}
	}

	/** Сессия окна по id из запроса. Пустой id — окно без id: под ним ходят щупы и тесты. */
	private DesignSession sessionFor(Map<String, String> query) {
		return sessions.get(query.getOrDefault("session", ""));
	}

	private DesignSession sessionFor(HttpExchange exchange) {
		return sessionFor(parseQuery(queryParam(exchange)));
	}

	private void handleMesh(HttpExchange exchange, Path defaultInput) throws IOException {
		// A POST carries the file itself; a GET names a file on this server's disk.
		byte[] upload = "POST".equalsIgnoreCase(exchange.getRequestMethod())
				? exchange.getRequestBody().readAllBytes()
				: null;
		if (upload != null && upload.length == 0) {
			sendText(exchange, 400, "empty upload body");
			return;
		}

		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String fileParam = query.get("file");
		boolean namesFile = fileParam != null && !fileParam.isBlank();
		Path requested = namesFile ? Path.of(fileParam).toAbsolutePath() : defaultInput;
		if (upload == null && namesFile && !Files.isReadable(requested)) {
			sendText(exchange, 404, "input not readable: " + requested.toAbsolutePath());
			return;
		}

		Path temp = null;
		try {
			if (upload != null) {
				// The loader wants a file with an .ork suffix, not a stream.
				temp = Files.createTempFile("openrocket-upload-", ".ork");
				Files.write(temp, upload);
				session.open(temp);
			} else if (namesFile || !session.isOpen()) {
				session.open(requested);
			}

			MeshBuffers buffers = session.mesh();

			exchange.getResponseHeaders().set("Cache-Control", "no-store");
			exchange.getResponseHeaders().set("X-Mesh-Vertices", String.valueOf(buffers.positions().length / 3));
			exchange.getResponseHeaders().set("X-Mesh-Triangles", String.valueOf(buffers.indices().length / 3));
			exchange.getResponseHeaders().set("X-Mesh-Bounds", formatBounds(buffers));
			// Scene units per metre, so the client can put metres-from-the-nose numbers (CG, CP) on the
			// drawing without repeating the renderer's constant.
			exchange.getResponseHeaders().set("X-Mesh-Scale", String.valueOf(RenderingConstants.WORLD_SCALE));
			// Coordinates are already 32-bit, so the only byte left to save is the one gzip takes: the
			// heaviest sample costs 3.1 MB raw and 0.6 MB packed. Body first, headers second — the length
			// has to be the length of whatever is actually going out.
			byte[] body = bodyBytes(buffers);
			if (acceptsGzip(exchange.getRequestHeaders().getFirst("Accept-Encoding"))) {
				body = gzip(body);
				exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			}
			exchange.sendResponseHeaders(200, body.length);

			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
		} catch (Exception e) {
			// Distinguishable from a server fault: the client shows this text as a load error.
			sendText(exchange, 400, "load failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		} finally {
			if (temp != null) {
				Files.deleteIfExists(temp);
			}
		}
	}

	/**
	 * Static numbers of the open design plus the dimensions the harness can edit, which is what the
	 * page needs in order to redraw both the table and the sliders.
	 */
	private void handleStats(HttpExchange exchange, Path defaultInput) throws IOException {
		DesignSession session = sessionFor(exchange);
		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			sendJson(exchange, 200, report(session, session.stats()));
		} catch (Exception e) {
			sendText(exchange, 400, "stats failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * The component tree of the design that is open, with the slice of the mesh each component owns.
	 * Answers about the open design rather than about a file, because the slices are only meaningful
	 * next to the buffers the client already downloaded.
	 */
	private void handleTree(HttpExchange exchange, Path defaultInput) throws IOException {
		DesignSession session = sessionFor(exchange);
		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			sendJson(exchange, 200, "{\"parts\":" + session.treeJson() + "}");
		} catch (Exception e) {
			sendText(exchange, 400, "tree failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * The parameters of one component, named by the tree id the page holds. With {@code name} and
	 * {@code value} the field is changed first and the same body answers, so that an edit in the panel
	 * refreshes the model exactly as a slider does and the page never asks twice for what it just moved.
	 */
	private void handleComponent(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String id = query.get("component");
		if (id == null) {
			sendText(exchange, 400, "component is required");
			return;
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			String name = query.get("name");
			String value = query.get("value");
			if (name != null && !name.isBlank() && value != null && !value.isBlank()
					&& !session.setComponentField(id, name, value)) {
				sendText(exchange, 404, "no component " + id + " with field " + name);
				return;
			}
			String body = session.componentReportJson(id);
			if (body == null) {
				sendText(exchange, 404, "no component with id: " + id);
				return;
			}
			sendJson(exchange, 200, body);
		} catch (Exception e) {
			sendText(exchange, 400, "component failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * Adds a part of the palette under {@code component} and answers with the body of the new
	 * component, so the page moves its selection to the part it just made — which is what the desktop
	 * does, and what a person on a phone needs: a new part starts with nothing in it, and the panel is
	 * where those numbers get typed.
	 */
	private void handleAdd(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String parent = query.get("component");
		String type = query.get("type");
		if (parent == null || type == null || type.isBlank()) {
			sendText(exchange, 400, "component and type are required");
			return;
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			sendJson(exchange, 200, session.componentReportJson(session.addComponent(parent, type)));
		} catch (Exception e) {
			sendText(exchange, 400, "add failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/** Removes one component with everything under it, and answers about its parent. */
	private void handleRemove(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String id = query.get("component");
		if (id == null) {
			sendText(exchange, 400, "component is required");
			return;
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			sendJson(exchange, 200, session.componentReportJson(session.removeComponent(id)));
		} catch (Exception e) {
			sendText(exchange, 400, "remove failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * Копирует деталь со всем, что под ней, и отвечает о копии: страница переходит на неё, как переходит
	 * после добавления.
	 */
	private void handleDuplicate(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String id = query.get("component");
		if (id == null) {
			sendText(exchange, 400, "component is required");
			return;
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			sendJson(exchange, 200, session.duplicateReportJson(id));
		} catch (Exception e) {
			sendText(exchange, 400, "duplicate failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * Переставляет деталь внутри родителя на {@code delta} позиций — по одному шагу, как это делают кнопки
	 * «выше» и «ниже». За край списка деталь не уходит: на краю шаг ничего не меняет, и это ответ, а не
	 * ошибка, иначе человек на телефоне боялся бы нажать.
	 */
	private void handleMove(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String id = query.get("component");
		if (id == null) {
			sendText(exchange, 400, "component is required");
			return;
		}
		int delta;
		try {
			delta = Integer.parseInt(query.getOrDefault("delta", "-1"));
		} catch (NumberFormatException e) {
			sendText(exchange, 400, "delta is not a number: " + query.get("delta"));
			return;
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			sendJson(exchange, 200, session.moveReportJson(id, delta));
		} catch (Exception e) {
			sendText(exchange, 400, "move failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * Отменяет и возвращает одно изменение дизайна. Ответ — то же тело, что отдаёт `/api/component` после
	 * правки (панель, детали, размеры, статика и состояние самих кнопок), потому что отмена меняет ровно
	 * то же, что правка. Выбранный компонент в адресе необязателен: отмена может его стереть, и тогда
	 * отчёт отдаётся о самой ракете.
	 *
	 * <p>Число {@code to} превращает шаг в переход: сервер сам доводит историю до выбранной строки списка
	 * и отвечает один раз, а не по ответу на каждый шаг. Направление по числу и обратный путь одинаковы,
	 * поэтому адрес перехода остаётся `/api/undo`.</p>
	 */
	private void handleUndoRedo(HttpExchange exchange, Path defaultInput, boolean undo) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String id = query.getOrDefault("component", "");
		String what = undo ? "undo" : "redo";
		String jump = query.get("to");
		int target = 0;
		if (jump != null) {
			try {
				target = Integer.parseInt(jump);
			} catch (NumberFormatException e) {
				sendText(exchange, 400, "to is not a step number: " + jump);
				return;
			}
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			String body = jump == null ? (undo ? session.undo(id) : session.redo(id))
					: session.jumpToHistory(id, target);
			if (body == null) {
				sendText(exchange, 409, "nothing to " + what);
				return;
			}
			sendJson(exchange, 200, body);
		} catch (Exception e) {
			sendText(exchange, 400, what + " failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * The motor block of a mount: what is in it and which motors of the thrust-curve database fit it.
	 * A {@code GET} answers the block alone, so a search rewrites only the list; with {@code designation}
	 * it is a request to <em>fit</em> that motor, and the answer is the whole body of the component —
	 * panel, statics and the new motor list — because a motor is the one part that moves the mass, the CG
	 * and the flight of the whole design, not just the component holding it.
	 */
	private void handleMotor(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String id = query.get("component");
		if (id == null) {
			sendText(exchange, 400, "component is required");
			return;
		}
		boolean fit = "POST".equals(exchange.getRequestMethod());

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			if (!fit) {
				String body = session.motorJson(id, query.get("search"));
				if (body == null) {
					sendText(exchange, 404, "no component with id: " + id);
					return;
				}
				sendJson(exchange, 200, body);
				return;
			}
			String digest = query.get("digest");
			String designation = query.get("designation");
			if ((designation == null || designation.isBlank()) && (digest == null || digest.isBlank())) {
				sendText(exchange, 400, "digest or designation is required");
				return;
			}
			String delay = query.get("delay");
			double seconds = delay == null || delay.isBlank() ? -1 : Double.parseDouble(delay);
			sendJson(exchange, 200, session.setMotor(id, digest, query.get("manufacturer"), designation, seconds));
		} catch (Exception e) {
			sendText(exchange, 400, "motor failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * Flies the open design once and answers with the numbers of that flight. Slower than the statics
	 * because the engine integrates the trajectory, and it says so in the response so that the page can
	 * show which of its numbers cost what.
	 *
	 * <p>Any query parameter names a launch condition and is applied before flying, so one request both
	 * changes the conditions and reports what they were; with no parameters the session's stored
	 * conditions stand, which is why the answer carries them.</p>
	 */
	/**
	 * The wind of the selected simulation, read from a CSV table of altitude levels the way the wind
	 * table of the desktop reads it. A {@code POST} carries the text of the file as its body and answers
	 * with the flight flown under that wind; a {@code DELETE} takes the table away and flies the average
	 * wind again — the only way back, since the numbers of the condition bar describe the average model
	 * and not the table.
	 *
	 * <p>The columns, the header and their units are the ones the core keeps in its own preferences, so a
	 * file written for the desktop imports here without a second dialect.</p>
	 */
	private void handleWind(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		boolean drop = "DELETE".equals(exchange.getRequestMethod());
		String csv = drop ? "" : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		if (!drop && csv.isBlank()) {
			sendText(exchange, 400, "empty wind table");
			return;
		}
		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			long started = System.nanoTime();
			SimulationReport flight = drop ? session.clearWindLevels()
					: session.importWindLevels(csv, query.getOrDefault("separator", ","));
			long millis = (System.nanoTime() - started) / 1_000_000;
			sendJson(exchange, 200, "{\"flight\":" + flight.toJson()
					+ ",\"simulations\":" + session.simulationsJson() + ",\"millis\":" + millis + "}");
		} catch (IllegalArgumentException e) {
			// Файл человек принёс чужой или без шапки: это его ошибка, а не поломка сервера.
			sendText(exchange, 400, "wind table: " + e.getMessage());
		} catch (Exception e) {
			sendText(exchange, 400, "wind failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	private void handleSimulate(HttpExchange exchange, Path defaultInput) throws IOException {
		DesignSession session = sessionFor(exchange);
		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			Map<String, String> asked = parseQuery(queryParam(exchange));
			for (Map.Entry<String, String> parameter : asked.entrySet()) {
				// Идентификатор окна приписывается к каждому запросу, а здесь каждый параметр — условие
				// пролёта, так что его надо пропустить: пролёт «session» ядро не знает. По той же цене
				// пропускается «all» — это не условие, а просьба посчитать все строки таблицы.
				if ("session".equals(parameter.getKey()) || "all".equals(parameter.getKey())) {
					continue;
				}
				if (!session.setCondition(parameter.getKey(), parameter.getValue())) {
					sendText(exchange, 400, "no condition named: " + parameter.getKey());
					return;
				}
			}
			sendJson(exchange, 200, simulateBody(session, "1".equals(asked.get("all"))));
		} catch (Exception e) {
			sendText(exchange, 400, "simulate failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * The simulations the open design carries, in the table the desktop shows them in. With {@code sim}
	 * the row is selected first, and a {@code POST} duplicates it — which is the point of the list: a
	 * second row is a second set of conditions over the same airframe, so the two can be compared instead
	 * of one of them being edited away. Duplicating flies the copy and answers with the body of
	 * {@code /api/simulate}, so the new row arrives with its own numbers under it rather than empty.
	 * A {@code DELETE} removes the selected row and answers the same way: the row that took its place is
	 * flown, so the page has numbers to show for the removal too, and the undo stack holds both moves.
	 */
	private void handleSimulations(HttpExchange exchange, Path defaultInput) throws IOException {
		DesignSession session = sessionFor(exchange);
		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			String row = parseQuery(queryParam(exchange)).get("sim");
			if (row != null && !session.selectSimulation(row)) {
				sendText(exchange, 404, "no simulation row: " + row);
				return;
			}
			if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
				// Убранная строка оставляет после себя пустую, если других не осталось, поэтому ответ
				// тот же, что и на дублирование: пролёт строки, на которую переехала страница.
				session.removeSimulation();
				sendJson(exchange, 200, simulateBody(session));
				return;
			}
			if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
				sendJson(exchange, 200, "{\"simulations\":" + session.simulationsJson() + "}");
				return;
			}
			session.duplicateSimulation();
			sendJson(exchange, 200, simulateBody(session));
		} catch (Exception e) {
			sendText(exchange, 400, "simulations failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/** The flight just flown, together with the list of simulations it belongs to. */
	private String simulateBody(DesignSession session)
			throws info.openrocket.core.simulation.exception.SimulationException {
		return simulateBody(session, false);
	}

	/** With {@code every} the whole table is calculated first, and the answer reports the selected row. */
	private String simulateBody(DesignSession session, boolean every)
			throws info.openrocket.core.simulation.exception.SimulationException {
		long started = System.nanoTime();
		SimulationReport flight = every ? session.simulateAll() : session.simulate();
		long millis = (System.nanoTime() - started) / 1_000_000;
		return "{\"flight\":" + flight.toJson() + ",\"simulations\":" + session.simulationsJson()
				+ ",\"millis\":" + millis + "}";
	}

	/**
	 * Changes one dimension of the open design and answers with the same body as {@code /api/stats},
	 * so that the client refreshes the numbers and the slider labels from a single response.
	 */
	private void handleParam(HttpExchange exchange, Path defaultInput) throws IOException {
		Map<String, String> query = parseQuery(queryParam(exchange));
		DesignSession session = sessionFor(query);
		String name = query.get("name");
		String text = query.get("value");
		if (name == null || name.isBlank() || text == null || text.isBlank()) {
			sendText(exchange, 400, "name and value are required");
			return;
		}

		double value;
		try {
			value = Double.parseDouble(text);
		} catch (NumberFormatException e) {
			sendText(exchange, 400, "value is not a number: " + text);
			return;
		}

		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			if (!session.setDimension(name, value)) {
				sendText(exchange, 404, "no dimension named: " + name);
				return;
			}
			sendJson(exchange, 200, report(session, session.stats()));
		} catch (Exception e) {
			sendText(exchange, 400, "param failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	private String report(DesignSession session, ModelStats stats) {
		return "{\"dimensions\":" + session.dimensionsJson() + ",\"stats\":" + stats.toJson()
				+ ",\"undo\":" + session.undoJson()
				// Жалобы ядра на прочитанный файл: у настолки для них отдельное окно, у страницы — строка
				// статики, но текст тот же, из того же ответа загрузчика.
				+ ",\"warnings\":" + session.loadWarningsJson() + "}";
	}

	/**
	 * Writes the open design back to the .ork format and hands the archive to the browser. The
	 * download is the side effect; the point is the round trip — what comes back out must load back
	 * in with the same numbers.
	 */
	private void handleSave(HttpExchange exchange, Path defaultInput) throws IOException {
		DesignSession session = sessionFor(exchange);
		try {
			if (!session.isOpen()) {
				session.open(defaultInput);
			}
			DesignSession.Saved saved = session.save();
			// «Сохранить» в браузере — это загрузка файла, а не запись на место, а настолка пишет именно
			// в свой файл, и человек ждёт того же. Пишем обратно по явной просьбе страницы и только когда
			// дизайн пришёл из файла: то, что загрузили телом запроса, писать на диск некуда.
			String written = "";
			if (parseQuery(queryParam(exchange)).containsKey("write") && session.source() != null) {
				Files.write(session.source(), saved.content());
				written = session.source().getFileName().toString();
			}
			exchange.getResponseHeaders().set("Content-Type", "application/zip");
			exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + saveName(session) + '"');
			exchange.getResponseHeaders().set("X-Ork-Warnings", String.valueOf(saved.warnings()));
			// В каком формате получился файл: ядро всегда пишет свою текущую версию, и человек должен
			// видеть, что именно ушло в загрузку, — релизная настолка старше неё и откроет с предупреждением.
			exchange.getResponseHeaders().set("X-Ork-Version", saved.formatVersion());
			// Запись не блокируется: если файл держит ещё одно окно, победит последняя сохранение, и
			// человек должен увидеть это в статусе, а не узнать по числа, которые пропали.
			exchange.getResponseHeaders().set("X-Ork-Viewers",
					String.valueOf(sessions.otherViewers(session.source(), session)));
			exchange.getResponseHeaders().set("X-Ork-Written", written);
			exchange.sendResponseHeaders(200, saved.content().length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(saved.content());
			}
		} catch (Exception e) {
			sendText(exchange, 400, "save failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/** Download name: the open file with a {@code -web} suffix, so a saved design is recognisable. */
	private String saveName(DesignSession session) {
		Path source = session.source();
		String name = source == null ? "design" : source.getFileName().toString();
		int dot = name.lastIndexOf('.');
		return (dot > 0 ? name.substring(0, dot) : name) + "-web.ork";
	}

	/**
	 * Designs the page can offer instead of a path the person has to type: the {@code .ork} files at
	 * the repository root and the examples the core ships. A phone keyboard is a poor instrument for
	 * {@code D:\laragon\www\openrocket\...}, and a mistyped path used to leave the page with nothing
	 * on it but an error.
	 */
	private void handleFiles(HttpExchange exchange) throws IOException {
		List<String> groups = new ArrayList<>(2);
		for (Map.Entry<String, Path> directory : designDirectories().entrySet()) {
			Path dir = directory.getValue();
			List<String> entries = new ArrayList<>();
			try (Stream<Path> listed = Files.list(dir)) {
				listed.filter(MeshServer::isDesignFile)
						.sorted(Comparator.comparing(path -> path.getFileName().toString(),
								String.CASE_INSENSITIVE_ORDER))
						.forEach(path -> entries.add("{\"path\":" + Json.string(path.toString())
								+ ",\"name\":" + Json.string(path.getFileName().toString()) + "}"));
			}
			if (!entries.isEmpty()) {
				// Роль, а не подпись: текст на странице пишет страница, а путь сюда только для диагностики.
				groups.add("{\"role\":" + Json.string(directory.getKey())
						+ ",\"directory\":" + Json.string(dir.toString()) + ",\"designs\":["
						+ String.join(",", entries) + "]}");
			}
		}
		sendJson(exchange, 200, "{\"directories\":[" + String.join(",", groups) + "]}");
	}

	private static boolean isDesignFile(Path path) {
		return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".ork");
	}

	/**
	 * The two directories worth offering, found from the working directory rather than hard-coded: the
	 * ancestor holding {@code settings.gradle} is the repository root, and the examples live inside the
	 * core's resources. Either may be absent in an odd checkout, so the caller skips what is missing.
	 */
	private static Map<String, Path> designDirectories() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isReadable(root.resolve("settings.gradle"))) {
			root = root.getParent();
		}
		if (root == null) {
			return Map.of();
		}
		Map<String, Path> directories = new LinkedHashMap<>(2);
		directories.put("root", root);
		directories.put("examples", root.resolve("core").resolve("src/main/resources/datafiles/examples"));
		return directories;
	}

	private void handleStatic(HttpExchange exchange) throws IOException {
		String requestPath = exchange.getRequestURI().getPath();
		if (requestPath.contains("..")) {
			sendText(exchange, 400, "path not accepted: " + requestPath);
			return;
		}
		String relative = "/".equals(requestPath) ? "/index.html" : requestPath;
		Path file = webRoot.resolve(relative.substring(1)).normalize();
		if (!file.startsWith(webRoot) || !Files.isReadable(file)) {
			sendText(exchange, 404, "static not found: " + relative);
			return;
		}

		// Страница не кэшируется намеренно (no-store), поэтому весь app.js уезжает заново на каждой
		// перезагрузке — и именно поэтому ему полезен gzip: 137 КБ кода сжимаются вчетверо.
		sendBody(exchange, 200, Files.readAllBytes(file),
				contentType(file.getFileName().toString()), true);
	}

	private void handleText(HttpExchange exchange, String body) throws IOException {
		sendText(exchange, 200, body);
	}

	private static void sendText(HttpExchange exchange, int status, String body) throws IOException {
		sendBody(exchange, status, body.getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8", false);
	}

	private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
		sendBody(exchange, status, body.getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8", true);
	}

	/**
	 * Writes a body, packing it first when the client asked for gzip. The browser unpacks it without being
	 * asked to, and a probe that named no encoding still reads the bytes it was built to read.
	 */
	private static void sendBody(HttpExchange exchange, int status, byte[] content, String type, boolean noStore)
			throws IOException {
		if (acceptsGzip(exchange.getRequestHeaders().getFirst("Accept-Encoding"))) {
			content = gzip(content);
			exchange.getResponseHeaders().set("Content-Encoding", "gzip");
		}
		exchange.getResponseHeaders().set("Content-Type", type);
		if (noStore) {
			exchange.getResponseHeaders().set("Cache-Control", "no-store");
		}
		exchange.sendResponseHeaders(status, content.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(content);
		}
	}

	/** Exact size of the packed-so-far body, so the buffer is allocated once. */
	private static long bodyLength(MeshBuffers buffers) {
		return 4 + 4 + 4L + (long) buffers.positions().length * 2 * Integer.BYTES
				+ (long) buffers.indices().length * Integer.BYTES + 6L * Float.BYTES;
	}

	static byte[] bodyBytes(MeshBuffers buffers) throws IOException {
		// Buffered because each writeFloat would otherwise reach the socket on its own: without this,
		// writing the body of a 5823-vertex design costs about half a second.
		ByteArrayOutputStream raw = new ByteArrayOutputStream((int) bodyLength(buffers));
		java.io.DataOutputStream data = new java.io.DataOutputStream(raw);
		data.write("ORM1".getBytes(StandardCharsets.US_ASCII));
		data.writeInt(buffers.positions().length / 3);
		data.writeInt(buffers.indices().length);
		for (float value : buffers.boundsMin()) {
			data.writeFloat(value);
		}
		for (float value : buffers.boundsMax()) {
			data.writeFloat(value);
		}
		for (float value : buffers.positions()) {
			data.writeFloat(value);
		}
		for (float value : buffers.normals()) {
			data.writeFloat(value);
		}
		for (int value : buffers.indices()) {
			data.writeInt(value);
		}
		data.flush();
		return raw.toByteArray();
	}

	/** True only when the client asked for gzip; a probe that did not still receives raw bytes. */
	static boolean acceptsGzip(String acceptEncoding) {
		return acceptEncoding != null && acceptEncoding.toLowerCase(Locale.US).contains("gzip");
	}

	/** Packs the body so a phone on a real link downloads a quarter of it instead of all of it. */
	static byte[] gzip(byte[] raw) throws IOException {
		ByteArrayOutputStream packed = new ByteArrayOutputStream(raw.length / 4);
		try (java.util.zip.GZIPOutputStream zip = new java.util.zip.GZIPOutputStream(packed)) {
			zip.write(raw);
		}
		return packed.toByteArray();
	}

	private static String formatBounds(MeshBuffers buffers) {
		StringBuilder text = new StringBuilder();
		for (float value : buffers.boundsMin()) {
			text.append(String.format(java.util.Locale.US, "%.4f,", value));
		}
		for (float value : buffers.boundsMax()) {
			text.append(String.format(java.util.Locale.US, "%.4f,", value));
		}
		return text.toString();
	}

	private static String queryParam(HttpExchange exchange) {
		return exchange.getRequestURI().getQuery();
	}

	private static Map<String, String> parseQuery(String query) {
		Map<String, String> params = new LinkedHashMap<>();
		if (query == null || query.isBlank()) {
			return params;
		}
		for (String pair : query.split("&")) {
			int equals = pair.indexOf('=');
			if (equals > 0) {
				params.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
						URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
			}
		}
		return params;
	}

	private static String contentType(String name) {
		if (name.endsWith(".html")) {
			return "text/html; charset=utf-8";
		}
		if (name.endsWith(".js")) {
			return "text/javascript; charset=utf-8";
		}
		return "application/octet-stream";
	}
}
