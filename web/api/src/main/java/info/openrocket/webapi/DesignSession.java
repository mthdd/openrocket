package info.openrocket.webapi;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.file.GeneralRocketLoader;
import info.openrocket.core.file.GeneralRocketSaver;
import info.openrocket.core.file.RocketLoadException;
import info.openrocket.core.rocketcomponent.BodyTube;
import info.openrocket.core.rocketcomponent.EllipticalFinSet;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.rocketcomponent.TrapezoidFinSet;
import info.openrocket.core.simulation.exception.SimulationException;
import info.openrocket.core.util.DecalNotFoundException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;

/**
 * The design the server has open, with a couple of its dimensions editable in place.
 *
 * <p>Holding the model between requests is the point rather than a convenience: it is what the
 * "state lives in Java, the browser is thin" assumption costs and buys. Every method is
 * synchronized because the HTTP executor has more than one thread and the rocket tree is mutable.</p>
 */
final class DesignSession {

	/** Last path element of a motor part, which is not a component of the tree. */
	private static final String MOTOR_SUFFIX = "/motor";

	/**
	 * One editable dimension of the open design.
	 *
	 * @param min lower bound the slider may not cross, chosen around the value at load time
	 * @param max upper bound, likewise
	 */
	private record Dimension(String name, String label, String unit, String component, double min, double max,
			DoubleSupplier getter, DoubleConsumer setter) {
	}

	private final List<Dimension> dimensions = new ArrayList<>();

	private OpenRocketDocument document;
	private Path source;
	/** The mesh last handed out, so that {@link #treeJson()} cannot disagree with what the client drew. */
	private MeshBuffers lastMesh;

	synchronized void open(Path file) throws RocketLoadException {
		document = new GeneralRocketLoader(file.toFile()).load();
		source = file;
		lastMesh = null;
		bindDimensions();
	}

	synchronized boolean isOpen() {
		return document != null;
	}

	synchronized Path source() {
		return source;
	}

	synchronized MeshBuffers mesh() {
		lastMesh = MeshBuffers.from(requireRocket());
		return lastMesh;
	}

	/** Static numbers of the open design. */
	synchronized ModelStats stats() {
		return ModelStats.of(requireRocket());
	}

	/**
	 * Flies the open design once through the simulation engine of the core. Synchronized like the rest:
	 * the engine walks the component tree, and a mesh request must not reshape it at the same moment.
	 */
	synchronized SimulationReport simulate() throws SimulationException {
		return SimulationReport.of(requireRocket());
	}

	/**
	 * The component tree as a browser needs it to draw a list and to pick one component out of the
	 * merged mesh: an identifier, a name, a type, the depth for indentation, and the slices of the vertex
	 * and index buffers the component owns.
	 *
	 * <p>A component may own several slices, because the renderer emits one instance per fin of a fin
	 * set; a row therefore lists them all and the client highlights the whole set together.</p>
	 *
	 * <p>Answered from the mesh that was built last, not from a fresh one: the client pairs this answer
	 * with the buffers it already holds, so rebuilding here would describe slices of a geometry it never
	 * received. A component without geometry gets an empty list — it is still part of the design — and
	 * the motors, which are not components, hang under the mount that carries them.</p>
	 */
	synchronized String treeJson() {
		MeshBuffers buffers = lastMesh != null ? lastMesh : MeshBuffers.from(requireRocket());

		Map<String, List<MeshBuffers.Part>> slicesByComponent = new LinkedHashMap<>();
		Map<String, List<MeshBuffers.Part>> slicesByMotorMount = new LinkedHashMap<>();
		for (MeshBuffers.Part part : buffers.parts()) {
			if (part.id().endsWith(MOTOR_SUFFIX)) {
				slicesByMotorMount
						.computeIfAbsent(part.id().substring(0, part.id().length() - MOTOR_SUFFIX.length()),
								key -> new ArrayList<>())
						.add(part);
			} else {
				slicesByComponent.computeIfAbsent(part.id(), key -> new ArrayList<>()).add(part);
			}
		}

		List<String> rows = new ArrayList<>();
		for (RocketComponent component : requireRocket()) {
			String id = MeshBuffers.treeId(component);
			rows.add(row(id, component.getName(), component.getClass().getSimpleName(),
					slicesByComponent.get(id)));
			List<MeshBuffers.Part> motor = slicesByMotorMount.get(id);
			if (motor != null) {
				rows.add(row(id + MOTOR_SUFFIX, motor.get(0).name(), motor.get(0).type(), motor));
			}
		}
		return "[" + String.join(",", rows) + "]";
	}

	private static String row(String id, String name, String type, List<MeshBuffers.Part> slices) {
		StringBuilder ranges = new StringBuilder();
		for (MeshBuffers.Part part : slices == null ? List.<MeshBuffers.Part>of() : slices) {
			if (ranges.length() > 0) {
				ranges.append(',');
			}
			ranges.append('[').append(part.vertexStart()).append(',')
					.append(part.vertexEnd() - part.vertexStart()).append(',')
					.append(part.indexStart()).append(',')
					.append(part.indexEnd() - part.indexStart()).append(']');
		}

		int depth = id.isEmpty() ? 0 : (int) id.chars().filter(character -> character == '/').count() + 1;
		return "{"
				+ "\"id\":" + Json.string(id)
				+ ",\"name\":" + Json.string(name)
				+ ",\"type\":" + Json.string(type)
				+ ",\"depth\":" + depth
				+ ",\"slices\":[" + ranges + "]"
				+ "}";
	}

	/** The editable dimensions with their current values, as a JSON array. */
	synchronized String dimensionsJson() {
		StringBuilder json = new StringBuilder("[");
		for (int i = 0; i < dimensions.size(); i++) {
			if (i > 0) {
				json.append(',');
			}
			json.append(dimensionJson(dimensions.get(i)));
		}
		return json.append(']').toString();
	}

	/** @return false when no dimension has that name, which the caller reports as a bad request */
	synchronized boolean setDimension(String name, double value) {
		for (Dimension dimension : dimensions) {
			if (dimension.name().equals(name)) {
				dimension.setter().accept(Math.max(dimension.min(), Math.min(dimension.max(), value)));
				return true;
			}
		}
		return false;
	}

	/**
	 * Writes the open design back to the .ork format. GeneralRocketSaver is not the stream-oriented
	 * {@code RocketSaver} — its public path goes through a file — so the archive is written to a
	 * temporary file and handed back as bytes for the browser to download.
	 *
	 * @param warnings number of warnings the saver recorded, which the caller reports to the client
	 */
	synchronized Saved save() throws IOException, DecalNotFoundException {
		GeneralRocketSaver saver = new GeneralRocketSaver();
		Path temp = Files.createTempFile("openrocket-save-", ".ork");
		try {
			saver.save(temp.toFile(), document);
			return new Saved(Files.readAllBytes(temp), saver.getWarnings().size());
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	/** The archive and what the core had to say about writing it. */
	record Saved(byte[] content, int warnings) {
	}

	private Rocket requireRocket() {
		if (document == null) {
			throw new IllegalStateException("no design is open");
		}
		return document.getRocket();
	}

	/**
	 * Picks the dimensions the harness exposes: the longest body tube and the first fin set found in
	 * the tree. Only trapezoidal and elliptical fin sets are editable, because those are the ones
	 * whose span is a single stored number; a freeform fin set leaves the slider out.
	 */
	private void bindDimensions() {
		dimensions.clear();
		Rocket rocket = requireRocket();

		BodyTube longestTube = null;
		TrapezoidFinSet trapezoidFinSet = null;
		EllipticalFinSet ellipticalFinSet = null;
		for (RocketComponent component : rocket) {
			if (component instanceof BodyTube tube
					&& (longestTube == null || tube.getLength() > longestTube.getLength())) {
				longestTube = tube;
			} else if (trapezoidFinSet == null && ellipticalFinSet == null) {
				if (component instanceof TrapezoidFinSet finSet) {
					trapezoidFinSet = finSet;
				} else if (component instanceof EllipticalFinSet finSet) {
					ellipticalFinSet = finSet;
				}
			}
		}

		if (longestTube != null) {
			double base = longestTube.getLength();
			dimensions.add(new Dimension("bodyTubeLength", "Длина корпуса", "м", longestTube.getName(),
					base / 4, base * 2, longestTube::getLength, longestTube::setLength));
		}
		if (trapezoidFinSet != null) {
			double base = trapezoidFinSet.getSpan();
			dimensions.add(new Dimension("finSpan", "Размах стабилизатора", "м", trapezoidFinSet.getName(),
					base / 4, base * 2, trapezoidFinSet::getSpan, trapezoidFinSet::setHeight));
		} else if (ellipticalFinSet != null) {
			double base = ellipticalFinSet.getSpan();
			dimensions.add(new Dimension("finSpan", "Размах стабилизатора", "м", ellipticalFinSet.getName(),
					base / 4, base * 2, ellipticalFinSet::getSpan, ellipticalFinSet::setHeight));
		}
	}

	private static String dimensionJson(Dimension dimension) {
		return "{"
				+ "\"name\":" + Json.string(dimension.name())
				+ ",\"label\":" + Json.string(dimension.label())
				+ ",\"unit\":" + Json.string(dimension.unit())
				+ ",\"component\":" + Json.string(dimension.component())
				+ ",\"min\":" + Json.number(dimension.min())
				+ ",\"max\":" + Json.number(dimension.max())
				+ ",\"value\":" + Json.number(dimension.getter().getAsDouble())
				+ "}";
	}
}
