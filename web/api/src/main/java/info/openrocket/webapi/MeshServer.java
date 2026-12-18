package info.openrocket.webapi;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.file.GeneralRocketLoader;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.startup.OpenRocketCore;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Serves the triangle data of a design plus the debug page, on the JDK's built-in HTTP server:
 * {@code /} for the page, {@code /api/mesh} for the geometry, {@code /api/health} for diagnostics.
 *
 * <p>The mesh body is big-endian and fixed-layout, so the client needs no JSON parsing for the
 * coordinates: {@code "ORM1"}, int32 vertexCount, int32 indexCount, float32 boundsMin[3],
 * float32 boundsMax[3], float32 positions[vertexCount*3], float32 normals[vertexCount*3],
 * uint32 indices[indexCount].</p>
 */
public final class MeshServer {

	private static final String DEFAULT_INPUT = "../../lvl 2 rocket design.ork";
	private static final String DEFAULT_WEB_ROOT = "web";
	private static final int DEFAULT_PORT = 8081;

	private final Path webRoot;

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
		http.createContext("/api/health", exchange -> server.handleText(exchange, server.health(defaultInput)));
		http.createContext("/", server::handleStatic);
		http.setExecutor(Executors.newFixedThreadPool(2));
		http.start();

		System.out.println("listening: http://127.0.0.1:" + port + "/");
		Thread.currentThread().join();
	}

	private String health(Path defaultInput) {
		return "java=" + System.getProperty("java.version")
				+ "\ndefaultInput=" + defaultInput
				+ "\ndefaultInputReadable=" + Files.isReadable(defaultInput)
				+ "\nwebRoot=" + webRoot;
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

		Path input = upload == null ? resolveInput(queryParam(exchange), defaultInput) : null;
		if (input != null && !Files.isReadable(input)) {
			sendText(exchange, 404, "input not readable: " + input.toAbsolutePath());
			return;
		}

		Path temp = null;
		try {
			if (upload != null) {
				// The loader wants a file with an .ork suffix, not a stream.
				temp = Files.createTempFile("openrocket-upload-", ".ork");
				Files.write(temp, upload);
				input = temp;
			}

			OpenRocketDocument document = new GeneralRocketLoader(input.toFile()).load();
			Rocket rocket = document.getRocket();
			MeshBuffers buffers = MeshBuffers.from(rocket);

			exchange.getResponseHeaders().set("Cache-Control", "no-store");
			exchange.getResponseHeaders().set("X-Mesh-Vertices", String.valueOf(buffers.positions().length / 3));
			exchange.getResponseHeaders().set("X-Mesh-Triangles", String.valueOf(buffers.indices().length / 3));
			exchange.getResponseHeaders().set("X-Mesh-Bounds", formatBounds(buffers));
			exchange.sendResponseHeaders(200, bodyLength(buffers));

			try (OutputStream out = exchange.getResponseBody()) {
				writeBody(out, buffers);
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

		byte[] content = Files.readAllBytes(file);
		exchange.getResponseHeaders().set("Content-Type", contentType(file.getFileName().toString()));
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		exchange.sendResponseHeaders(200, content.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(content);
		}
	}

	private void handleText(HttpExchange exchange, String body) throws IOException {
		sendText(exchange, 200, body);
	}

	private static void sendText(HttpExchange exchange, int status, String body) throws IOException {
		byte[] content = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
		exchange.sendResponseHeaders(status, content.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(content);
		}
	}

	private static long bodyLength(MeshBuffers buffers) {
		return 4 + 4 + 4L + (long) buffers.positions().length * 2 * Integer.BYTES
				+ (long) buffers.indices().length * Integer.BYTES + 6L * Float.BYTES;
	}

	private static void writeBody(OutputStream out, MeshBuffers buffers) throws IOException {
		java.io.DataOutputStream data = new java.io.DataOutputStream(out);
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

	private static Path resolveInput(String query, Path defaultInput) {
		Map<String, String> params = parseQuery(query);
		String file = params.get("file");
		return Path.of((file == null || file.isBlank()) ? defaultInput.toString() : file).toAbsolutePath();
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
