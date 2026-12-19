package info.openrocket.webapi;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.document.Simulation;
import info.openrocket.core.file.GeneralRocketLoader;
import info.openrocket.core.file.GeneralRocketSaver;
import info.openrocket.core.file.RocketLoadException;
import info.openrocket.core.logging.Warning;
import info.openrocket.core.logging.WarningSet;
import info.openrocket.core.models.wind.MultiLevelPinkNoiseWindModel;
import info.openrocket.core.models.wind.WindModelType;
import info.openrocket.core.preferences.ApplicationPreferences;
import info.openrocket.core.startup.Application;
import info.openrocket.core.rocketcomponent.AxialStage;
import info.openrocket.core.rocketcomponent.BodyTube;
import info.openrocket.core.rocketcomponent.EllipticalFinSet;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.FlightConfigurationId;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.rocketcomponent.TrapezoidFinSet;
import info.openrocket.core.simulation.SimulationOptions;
import info.openrocket.core.simulation.exception.SimulationException;
import info.openrocket.core.util.DecalNotFoundException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
	 * How far one jump across the history list may walk. The core keeps a bounded stack, so this only
	 * stops a jump from spinning when the row a page picked no longer exists.
	 */
	private static final int MAX_HISTORY_STEPS = 200;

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

	/**
	 * Which simulation of the open design the page is looking at.
	 *
	 * <p>Launch conditions belong to a simulation here rather than to the session, exactly as they do in
	 * the desktop, and that is what makes a list of simulations worth having: two rows are two sets of
	 * conditions flown over one airframe, so a page that kept a single set of its own would report one
	 * flight while showing another. The conditions are therefore read and written on
	 * {@link Simulation#getOptions()}, which the core fills from the launch preferences for a simulation
	 * that is new and from the file for a design that carried one. A bare {@code new
	 * SimulationOptions()} instead flattens those preferences to its own zeros and flies a different
	 * flight — on the sample design 182&nbsp;m where the core's conditions reach 37&nbsp;m — and taking
	 * them from the core is what keeps a harness number comparable with the desktop number.</p>
	 */
	private int simulationIndex;

	// На что ядро пожаловалось, когда читало файл: настолка показывает это окном предупреждений при
	// открытии, и страница обязана показать то же самое, иначе дизайн открывается молча.
	private List<String> loadWarnings = List.of();

	synchronized void open(Path file) throws RocketLoadException {
		GeneralRocketLoader loader = new GeneralRocketLoader(file.toFile());
		document = loader.load();
		source = file;
		loadWarnings = openedWarnings(loader.getWarnings());
		lastMesh = null;
		simulationIndex = 0;
		// A design that carries no simulation has nothing to list and nothing to fly, so it gets the one
		// the desktop gives a new design, under the name the core hands out for it.
		if (document.getSimulationCount() == 0) {
			Simulation created = new Simulation(document, requireRocket());
			created.setName(document.getNextSimulationName());
			document.addSimulation(created);
		}
		bindDimensions();
	}

	synchronized boolean isOpen() {
		return document != null;
	}

	synchronized Path source() {
		return source;
	}

	/**
	 * На что ядро пожаловалось при чтении файла, его же словами. Повторы убираются: дизайн с десятью
	 * одинаково плохими деталями говорит одно и то предложение десять раз, и страница показывала бы его
	 * десять раз подряд.
	 */
	private static List<String> openedWarnings(WarningSet warnings) {
		Set<String> texts = new LinkedHashSet<>();
		for (List<Warning> group : List.of(warnings.getCriticalWarnings(),
				warnings.getNormalWarnings(), warnings.getInformationalWarnings())) {
			for (Warning warning : group) {
				texts.add(warning.getMessageDescription());
			}
		}
		return List.copyOf(texts);
	}

	/** Те же жалобы массивом JSON — страница показывает их в строке статики. */
	synchronized String loadWarningsJson() {
		List<String> escaped = new ArrayList<>(loadWarnings.size());
		for (String warning : loadWarnings) {
			escaped.add(Json.string(warning));
		}
		return "[" + String.join(",", escaped) + "]";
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
	 * Flies the selected simulation of the open design through the simulation engine of the core.
	 * Synchronized like the rest: the engine walks the component tree, and a mesh request must not
	 * reshape it at the same moment.
	 */
	synchronized SimulationReport simulate() throws SimulationException {
		return SimulationReport.of(selectedSimulation());
	}

	/**
	 * Flies every simulation the open design carries, the way «Run all» does on the desktop, and reports
	 * the selected one afterwards: the point of the call is a table in which every row owns its numbers,
	 * while the page still needs one flight to draw its graph and its readout from.
	 */
	synchronized SimulationReport simulateAll() throws SimulationException {
		Simulation chosen = selectedSimulation();
		for (Simulation simulation : document.getSimulations()) {
			if (simulation != chosen) {
				SimulationReport.of(simulation);
			}
		}
		return SimulationReport.of(chosen);
	}

	/** The simulations of the open design as the desktop's table shows them. */
	synchronized String simulationsJson() {
		return SimulationTable.json(document, selectedSimulation());
	}

	/**
	 * Points the page at one simulation of the design, named by its row in {@link #simulationsJson()}.
	 *
	 * @return false when the design carries no simulation with that row
	 * @throws IllegalArgumentException when the row is not a number
	 */
	synchronized boolean selectSimulation(String row) {
		int index = rowIndex(row);
		if (index < 0 || index >= document.getSimulationCount()) {
			return false;
		}
		simulationIndex = index;
		return true;
	}

	/**
	 * Points the page at a row of the list, named the way {@link #simulationsJson()} numbers them. A row
	 * out of range is clamped rather than refused, because the caller here is usually an address bar: a
	 * page opened from a link reads its design again from disk, so the row the link remembered may no
	 * longer exist, and the answer names the row it actually flew — which the page writes back.
	 *
	 * @throws IllegalArgumentException when the row is not a number at all
	 */
	private void selectRow(String row) {
		simulationIndex = Math.max(0, Math.min(rowIndex(row), document.getSimulationCount() - 1));
	}

	/** @throws IllegalArgumentException when the text is not a row number */
	private static int rowIndex(String row) {
		try {
			return Integer.parseInt(row.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("simulation is not a number: " + row);
		}
	}

	/**
	 * Duplicates the selected simulation the way the desktop duplicates one, and makes the copy the
	 * selected one: whoever asked for it came to change its conditions, not to look at the original.
	 * The copy arrives without flight data, so its row reads as not yet calculated until it is flown.
	 */
	synchronized Simulation duplicateSimulation() {
		undoPosition("duplicate " + selectedSimulation().getName());
		Simulation original = selectedSimulation();
		int index = document.getSimulationIndex(original);
		Simulation copy = original.copy();
		copy.setName(document.getNextSimulationName());
		document.addSimulation(copy, index + 1);
		simulationIndex = index + 1;
		return copy;
	}

	/**
	 * Removes the selected simulation. A design is never left without one, the way the desktop keeps it:
	 * the last row gives way to a fresh empty simulation, so the page always has a row to show and a
	 * flight to recalculate rather than an empty table.
	 *
	 * @return the simulation the page looks at afterwards
	 */
	synchronized Simulation removeSimulation() {
		Simulation victim = selectedSimulation();
		undoPosition("удаление «" + victim.getName() + "»");
		int index = document.getSimulationIndex(victim);
		document.removeSimulation(victim);
		List<Simulation> rest = document.getSimulations();
		if (rest.isEmpty()) {
			Simulation created = new Simulation(document, requireRocket());
			created.setName(document.getNextSimulationName());
			document.addSimulation(created);
			simulationIndex = 0;
			return created;
		}
		simulationIndex = Math.min(index, rest.size() - 1);
		return rest.get(simulationIndex);
	}

	/** The simulation the page is looking at, kept inside the list the open design carries. */
	private Simulation selectedSimulation() {
		List<Simulation> simulations = document.getSimulations();
		if (simulations.isEmpty()) {
			Simulation created = new Simulation(document, requireRocket());
			created.setName(document.getNextSimulationName());
			document.addSimulation(created);
			return created;
		}
		return simulations.get(Math.min(simulationIndex, simulations.size() - 1));
	}

	/**
	 * Changes one launch condition of the selected simulation, named as {@code /api/simulate} names it in
	 * its answer so that the page reads and writes one spelling. {@code configuration} takes the key of a
	 * configuration the design offers rather than a number, and {@code simulation} moves the page to
	 * another row of the list without changing any condition.
	 *
	 * @return false when no condition has that name, which the caller reports as a bad request
	 * @throws IllegalArgumentException when a value is not a number, or names a configuration the open
	 *                                  design does not carry
	 */
	synchronized boolean setCondition(String name, String value) {
		if (!"simulation".equals(name)) {
			undoPosition("условие «" + name + "»");
		}
		Simulation simulation = selectedSimulation();
		SimulationOptions options = simulation.getOptions();
		switch (name) {
			case "launchRodLengthM" -> options.setLaunchRodLength(number(name, value));
			case "launchAltitudeM" -> options.setLaunchAltitude(number(name, value));
			case "windAverageMs" -> options.setWindSpeedAverage(number(name, value));
			case "windDeviationMs" -> options.setWindSpeedDeviation(number(name, value));
			case "turbulenceIntensity" -> options.setWindTurbulenceIntensity(number(name, value));
			case "launchIntoWind" -> options.setLaunchIntoWind(yesNo(name, value));
			case "standardAtmosphere" -> options.setISAAtmosphere(yesNo(name, value));
			case "configuration" -> simulation.setFlightConfigurationId(withConfiguration(value));
			case "simulation" -> selectRow(value);
			default -> {
				return false;
			}
		}
		return true;
	}

	/** @throws IllegalArgumentException when the open design carries no configuration with that key */
	private FlightConfigurationId withConfiguration(String key) {
		FlightConfigurationId id = new FlightConfigurationId(key);
		for (FlightConfiguration option : requireRocket().getFlightConfigurations()) {
			if (id.equals(option.getFlightConfigurationID())) {
				return id;
			}
		}
		throw new IllegalArgumentException("no flight configuration with key: " + key);
	}

	private static double number(String name, String value) {
		try {
			return Double.parseDouble(value);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(name + " is not a number: " + value);
		}
	}

	/**
	 * Loads a wind-versus-altitude table from CSV text into the selected simulation, the way the wind
	 * table of the desktop does it: the rows of the file replace the assumed average wind for this row of
	 * the simulation list, and the answer is the flight flown under that wind, so the numbers on the
	 * screen belong to the sounding rather than to the guess that stood before it.
	 *
	 * <p>Column names, the header and the units come from the preferences of the core, which is what the
	 * import dialog of the desktop hands over, so one and the same file reads identically in both. The
	 * text is parsed into a model of its own first: the core clears the levels before it reads them, so a
	 * file missing its header must stay a refusal rather than become a simulation whose wind was stolen.</p>
	 *
	 * @param csv       the text of the file as the browser read it
	 * @param separator the field separator the file was written with, {@code ,} or {@code ;}
	 * @return the flight flown under the wind table
	 * @throws IllegalArgumentException when the text has no usable rows, which the caller reports as a
	 *                                  bad request
	 */
	synchronized SimulationReport importWindLevels(String csv, String separator) throws SimulationException {
		ApplicationPreferences prefs = Application.getPreferences();
		Path file;
		try {
			file = Files.createTempFile("openrocket-wind-", ".csv");
			Files.writeString(file, csv, StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalArgumentException("wind csv could not be stored: " + e.getMessage());
		}
		try {
			MultiLevelPinkNoiseWindModel parsed = new MultiLevelPinkNoiseWindModel();
			parsed.importLevelsFromCSV(file.toFile(), separator,
					prefs.getMultiLevelWindCsvImportAltitudeColumn(),
					prefs.getMultiLevelWindCsvImportSpeedColumn(),
					prefs.getMultiLevelWindCsvImportDirectionColumn(),
					prefs.getMultiLevelWindCsvImportStddevColumn(),
					prefs.getMultiLevelWindCsvImportAltitudeUnit(),
					prefs.getMultiLevelWindCsvImportSpeedUnit(),
					prefs.getMultiLevelWindCsvImportDirectionUnit(),
					prefs.getMultiLevelWindCsvImportStddevUnit(),
					prefs.isMultiLevelWindCsvImportHeader());
			SimulationOptions options = selectedSimulation().getOptions();
			undoPosition("ветер по высотам");
			MultiLevelPinkNoiseWindModel model = options.getMultiLevelWindModel();
			model.clearLevels();
			for (MultiLevelPinkNoiseWindModel.LevelWindModel level : parsed.getLevels()) {
				model.addWindLevel(level.getAltitude(), level.getSpeed(), level.getDirection(),
						level.getStandardDeviation());
			}
			model.setAltitudeReference(parsed.getAltitudeReference());
			options.setWindModelType(WindModelType.MULTI_LEVEL);
			return SimulationReport.of(selectedSimulation());
		} finally {
			try {
				Files.deleteIfExists(file);
			} catch (IOException left) {
				// Ядро заберёт временный файл за собой; из-за этого отказывать человеку в полёте не стоит.
			}
		}
	}

	/** Back to the average wind that the numbers of the condition bar describe. */
	synchronized SimulationReport clearWindLevels() throws SimulationException {
		undoPosition("ветер средний");
		selectedSimulation().getOptions().setWindModelType(WindModelType.AVERAGE);
		return SimulationReport.of(selectedSimulation());
	}

	private static boolean yesNo(String name, String value) {
		if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
			return true;
		}
		if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
			return false;
		}
		throw new IllegalArgumentException(name + " is not true or false: " + value);
	}

	/**
	 * The component tree as a browser needs it to draw a list and to pick one component out of the
	 * merged mesh: an identifier, a name, a type, the depth for indentation, which top-level stage owns
	 * the component, and the slices of the vertex and index buffers the component owns.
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
		Rocket rocket = requireRocket();
		// Components walk the tree depth first, so the stage entered last owns every component that
		// follows it until the next top-level stage begins. The sustainer comes first in the tree, so
		// it is 1 and the stages that let go are 2, 3, …; 0 belongs to the rocket itself.
		int stage = 0;
		for (RocketComponent component : rocket) {
			if (component.getParent() == rocket && component instanceof AxialStage) {
				stage++;
			}
			String id = MeshBuffers.treeId(component);
			rows.add(row(id, component.getName(), component.getClass().getSimpleName(), stage,
					slicesByComponent.get(id)));
			List<MeshBuffers.Part> motor = slicesByMotorMount.get(id);
			if (motor != null) {
				rows.add(row(id + MOTOR_SUFFIX, motor.get(0).name(), motor.get(0).type(), stage, motor));
			}
		}
		return "[" + String.join(",", rows) + "]";
	}

	private static String row(String id, String name, String type, int stage,
			List<MeshBuffers.Part> slices) {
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
				+ ",\"stage\":" + stage
				+ ",\"slices\":[" + ranges + "]"
				+ "}";
	}

	/**
	 * The parameters of one component, named by the tree id the page already holds, or {@code null} when
	 * the open design carries no component with that id.
	 */
	synchronized String componentJson(String id) {
		RocketComponent component = findComponent(id);
		return component == null ? null : ComponentPanel.of(component).json();
	}

	/**
	 * Changes one field of one component. The field is looked up the way the panel listed it, so a name
	 * the page was never shown is refused instead of reaching some other setter on the component.
	 *
	 * @return false when the design has no such component or the component has no such field
	 * @throws IllegalArgumentException when the core rejects the value, which the caller reports as a
	 *                                  bad request rather than as a design in an unknown state
	 */
	synchronized boolean setComponentField(String id, String name, String value) {
		RocketComponent component = findComponent(id);
		if (component == null) {
			return false;
		}
		undoPosition("поле «" + name + "» у «" + component.getName() + "»");
		return ComponentPanel.of(component).set(name, value);
	}

	/**
	 * Everything the page needs after any change to one component: its panel, the parts it may carry,
	 * the editable dimensions and the static numbers. Answered as one body so that adding a component
	 * redraws the model, the panel and the numbers in a single round trip.
	 *
	 * @return {@code null} when the open design carries no component with that id
	 */
	synchronized String componentReportJson(String id) {
		RocketComponent component = findComponent(id);
		if (component == null) {
			return null;
		}
		// The statics before the panel: the mass a panel line shows is the one the last mass
		// calculation left on the component, and asking for the statics is what runs that calculation.
		ModelStats stats = stats();
		return "{\"component\":" + ComponentPanel.of(component).json()
				+ ",\"addable\":" + ComponentPalette.optionsJson(component)
				+ ",\"motor\":" + MotorPanel.json(component, flightConfigurationId(), null)
				+ ",\"dimensions\":" + dimensionsJson()
				+ ",\"stats\":" + stats.toJson()
				+ ",\"undo\":" + undoJson() + "}";
	}

	/**
	 * The motor block of one component on its own, for a search that must not redraw the rest of the page.
	 *
	 * @return {@code null} when the open design carries no component with that id
	 */
	synchronized String motorJson(String id, String search) {
		RocketComponent component = findComponent(mountId(id));
		return component == null ? null : MotorPanel.json(component, flightConfigurationId(), search == null ? "" : search);
	}

	/**
	 * Puts a motor of the thrust-curve database into the mount named by its tree id.
	 *
	 * @param delay ejection delay in seconds, or a negative value to leave it as it stands
	 * @return the report of {@link #componentReportJson(String)}, which now carries the new motor and the
	 *         mass and CG it moved
	 * @throws IllegalArgumentException when there is no such component or mount, or the core refused the
	 *                                  motor (a motor wider than the mount is reported here, not stored)
	 */
	synchronized String setMotor(String id, String digest, String manufacturer, String designation, double delay) {
		String mount = mountId(id);
		requireComponent(mount);
		String label = MotorPanel.label(digest, manufacturer, designation);
		undoPosition("мотор «" + (label == null ? "?" : label) + "» в «" + findComponent(mount).getName() + "»");
		String refusal = MotorPanel.assign(findComponent(mount), flightConfigurationId(), digest, manufacturer,
				designation, delay);
		if (refusal != null) {
			throw new IllegalArgumentException(refusal);
		}
		return componentReportJson(mount);
	}

	/**
	 * Лётная конфигурация, под которой летит выбранная симуляция. Мотор читается и пишется именно для неё:
	 * у дизайна с двумя конфигурациями у одного монтa две разные записи, и панель, показавшая одну, а
	 * изменившая другую, показала бы полёт, которого человек не делал.
	 */
	private FlightConfigurationId flightConfigurationId() {
		FlightConfiguration configuration = selectedSimulation().getActiveConfiguration();
		return configuration == null ? null : configuration.getId();
	}

	/** The tree id of a mount, given either it or the id of the motor node hanging under it. */
	private static String mountId(String id) {
		return id.endsWith(MOTOR_SUFFIX) ? id.substring(0, id.length() - MOTOR_SUFFIX.length()) : id;
	}

	/**
	 * Adds a part of the palette under the component named by its tree id.
	 *
	 * @return the tree id of the new component, which is what the page then selects
	 */
	synchronized String addComponent(String parentId, String type) {
		RocketComponent parent = requireComponent(parentId);
		undoPosition("добавить «" + type + "» в «" + parent.getName() + "»");
		return MeshBuffers.treeId(ComponentPalette.create(type, parent));
	}

	/**
	 * Removes one component with everything hanging under it, as the desktop's delete does.
	 *
	 * @return the tree id of its parent, which is where the page is left afterwards
	 * @throws IllegalArgumentException when there is no such component, or it is the rocket itself
	 */
	synchronized String removeComponent(String id) {
		RocketComponent component = requireComponent(id);
		RocketComponent parent = component.getParent();
		if (parent == null) {
			throw new IllegalArgumentException("the rocket itself cannot be removed");
		}
		undoPosition("удалить «" + component.getName() + "»");
		parent.removeChild(component);
		return MeshBuffers.treeId(parent);
	}

	/**
	 * Копирует деталь вместе со всем, что под ней, и ставит копию следом за оригиналом. Буфера обмена здесь
	 * нет намеренно: в браузере человек размножает деталь в том же дереве, а не переносит её между окнами,
	 * и копия, которая не появляется рядом, выглядела бы поломкой, а не вырезанием.
	 *
	 * @return отчёт о копии, на который страница и переходит
	 * @throws IllegalArgumentException когда детали нет или это сама ракета
	 */
	synchronized String duplicateReportJson(String id) {
		RocketComponent component = requireComponent(id);
		RocketComponent parent = component.getParent();
		if (parent == null) {
			throw new IllegalArgumentException("the rocket itself cannot be duplicated");
		}
		undoPosition("дублировать «" + component.getName() + "»");
		RocketComponent copy = component.copy();
		// Следом за оригиналом, а не в конец: человек, дублирующий стабилизатор, хочет править его рядом,
		// а не искать его в конце списка после того, как дерево переставило ветки местами.
		parent.addChild(copy, Math.min(parent.getChildPosition(component) + 1, parent.getChildCount()));
		return componentReportJson(MeshBuffers.treeId(copy));
	}

	/**
	 * Переставляет деталь на одну позицию в пределах родителя — то, что в настолке делается перетаскиванием
	 * в дереве. На телефоне перетаскивание по дереву стоит пальца в слепую, поэтому две кнопки, и на краю
	 * списка они просто ничего не делают: ошибка тут означала бы, что человек боялся нажать.
	 *
	 * @param delta {@code -1} выше, {@code +1} ниже остальных деталей родителя
	 * @return отчёт о детали; порядок меняет адреса веток, поэтому дерево перечитывается целиком
	 */
	synchronized String moveReportJson(String id, int delta) {
		RocketComponent component = requireComponent(id);
		RocketComponent parent = component.getParent();
		if (parent == null) {
			throw new IllegalArgumentException("the rocket itself cannot be moved");
		}
		int position = parent.getChildPosition(component);
		int target = position + delta;
		if (target < 0 || target >= parent.getChildCount()) {
			return componentReportJson(id);
		}
		undoPosition("передвинуть «" + component.getName() + "»");
		parent.removeChild(component);
		// Индекс считается после снятия: то, что было ниже, подъехало на строку вверх, и вставка по
		// прежнему числу поставила бы деталь на то же самое место.
		parent.addChild(component, target);
		return componentReportJson(MeshBuffers.treeId(component));
	}

	/**
	 * Отменяет последнее изменение дизайна — ровно то, что делает панель настолки: ядро помнит и дерево
	 * компонентов, и симуляции, поэтому отмена возвращает и числа, и строки списка.
	 *
	 * <p>Выбранный компонент после отмены может исчезнуть (так отмена добавленной детали и выглядит),
	 * поэтому отчёт отдаётся о нём, если он ещё есть, иначе о самой ракете — страница в обоих случаях
	 * перерисовывается по ответу, а не по тому, что было выбрано до нажатия.</p>
	 *
	 * @return отчёт о компоненте, которого отмена касалась, либо {@code null}, если отменять нечего
	 */
	synchronized String undo(String id) {
		if (!document.isUndoAvailable()) {
			return null;
		}
		document.undo();
		return reportOfTouched(id);
	}

	/** Возвращает то, что отменили. @return отчёт о компоненте или {@code null}, если возвращать нечего */
	synchronized String redo(String id) {
		if (!document.isRedoAvailable()) {
			return null;
		}
		document.redo();
		return reportOfTouched(id);
	}

	/**
	 * Переход к строке списка истории — туда, где человек помнил ошибку, а не на один шаг. Ядро умеет
	 * ходить только по одному состоянию, поэтому шаганием занимается сервер и отдаёт один отчёт: странице
	 * не придётся дёргать endpoints по числу шагов и перерисовываться на каждом.
	 *
	 * <p>Считается по числу применённых строк, а не по сырому курсору ядра: список страницы показывает
	 * только подписанные шаги, и строка в нём означает «столько-то перемен применено». Шагов без подписи
	 * ядро тоже копит, поэтому переход может сделать лишний шаг молча — ради строки, что видит человек.</p>
	 *
	 * @param target     сколько строк списка должно остаться применённым, от нуля («исходный дизайн»)
	 *                   до самого свежего шага
	 * @param component  id выбранного компонента, о котором отдаётся отчёт
	 * @return отчёт о дизайне после перехода — всегда, даже если идти было некуда
	 */
	synchronized String jumpToHistory(String component, int target) {
		if (document != null) {
			for (int guard = 0; guard < MAX_HISTORY_STEPS && historyApplied() != target; guard++) {
				boolean forward = historyApplied() < target;
				if (forward ? !document.isRedoAvailable() : !document.isUndoAvailable()) {
					break;
				}
				if (forward) {
					document.redo();
				} else {
					document.undo();
				}
			}
		}
		return reportOfTouched(component);
	}

	/**
	 * Отчёт о компоненте, которого касался шаг истории: узел «двигатель» — это не компонент, а часть
	 * монтa, поэтому суффикс снимается, а если компонента после отмены вовсе нет (так отменяется
	 * добавленная деталь), отчёт отдаётся о самой ракете.
	 */
	private String reportOfTouched(String id) {
		String known = mountId(id);
		return componentReportJson(findComponent(known) == null ? "" : known);
	}

	/**
	 * Состояние кнопок отмены: можно ли отменить и вернуть, и что именно — ядро хранит подпись позиции,
	 * и страница показывает её подсказкой, чтобы «Отменить» не было вслепую.
	 *
	 * <p>Список шагов — те же подписи, что ядро копит для меню настолки, от древнего состояния к свежему,
	 * и курсор между ними. Страница рисует его выбором: человек откатывается не на один шаг, а туда, где
	 * помнил ошибку, и видит, какие шаги уже сняты и ждут возврата.</p>
	 */
	String undoJson() {
		StringBuilder steps = new StringBuilder();
		boolean canUndo = document != null && document.isUndoAvailable();
		boolean canRedo = document != null && document.isRedoAvailable();
		int applied = 0;
		if (document != null) {
			List<String> descriptions = document.getUndoDescriptions();
			// Строки без подписи — состояния, которые ядро записало молча (само загружение, путь отмены).
			// В списке их показать нечем, и человек не должен считать, что же там было.
			int named = 0;
			int cursor = historyCursor();
			for (int index = 0; index < descriptions.size(); index++) {
				String text = descriptions.get(index);
				if (text == null || text.isBlank()) {
					continue;
				}
				if (index < cursor) {
					applied++;
				}
				if (steps.length() > 0) {
					steps.append(',');
				}
				steps.append('[').append(named).append(',').append(Json.string(text)).append(',')
						.append(Json.bool(index >= cursor)).append(']');
				named++;
			}
		}
		return "{\"canUndo\":" + Json.bool(canUndo) + ",\"canRedo\":" + Json.bool(canRedo)
				+ ",\"undo\":" + Json.string(document == null || document.getUndoDescription() == null
				? "" : document.getUndoDescription())
				+ ",\"redo\":" + Json.string(document == null || document.getRedoDescription() == null
				? "" : document.getRedoDescription())
				+ ",\"applied\":" + applied + ",\"steps\":[" + steps + "]}";
	}

	/**
	 * Курсор истории так, как его понимает список: ядро пишет подпись перемены в то состояние, из
	 * которого она выросла, и последняя подпись лежит под курсором, пока под переменой нет отдельного
	 * состояния. Значит документ уже содержит эту перемену, хотя курсор ещё не сдвинулся.
	 */
	private int historyCursor() {
		int position = document.getUndoPosition();
		List<String> descriptions = document.getUndoDescriptions();
		if (!document.isRedoAvailable() && position < descriptions.size() && descriptions.get(position) != null) {
			return position + 1;
		}
		return position;
	}

	/**
	 * Сколько подписанных строк списка применено — ровно то число, что страница читает как
	 * {@code applied} и строит по нему выбор строки.
	 */
	private int historyApplied() {
		if (document == null) {
			return 0;
		}
		int cursor = historyCursor();
		List<String> descriptions = document.getUndoDescriptions();
		int applied = 0;
		for (int index = 0; index < cursor && index < descriptions.size(); index++) {
			String text = descriptions.get(index);
			if (text != null && !text.isBlank()) {
				applied++;
			}
		}
		return applied;
	}

	/**
	 * Позиция отмены <em>до</em> изменения: ядро снимает состояние дизайна в момент вызова, и позиция,
	 * поставленная после правки, отменяла бы уже следующую. Повторные вызовы без изменений ядро схлопывает,
	 * поэтому их можно ставить на каждом пути, который что-то меняет, не глядя, изменилось ли на самом деле.
	 */
	private void undoPosition(String description) {
		if (document != null) {
			document.addUndoPosition(description);
		}
	}

	/** Finds a component by the identifier {@link #treeJson()} hands out; the rocket itself is {@code ""}. */
	private RocketComponent findComponent(String id) {
		for (RocketComponent component : requireRocket()) {
			if (MeshBuffers.treeId(component).equals(id)) {
				return component;
			}
		}
		return null;
	}

	/** @throws IllegalArgumentException when the open design carries no component with that id */
	private RocketComponent requireComponent(String id) {
		RocketComponent component = findComponent(id);
		if (component == null) {
			throw new IllegalArgumentException("no component with id: " + id);
		}
		return component;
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
				undoPosition("размер «" + dimension.label() + "»");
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
			byte[] archive = Files.readAllBytes(temp);
			return new Saved(archive, saver.getWarnings().size(), formatVersion(archive));
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	/**
	 * Какую версию формата ядро записало в архив. Вынимается из самих байтов, а не из константы:
	 * `OpenRocketSaver.calculateNecessaryFileVersion` возвращает текущую версию всегда, независимо от
	 * содержания, и единственное надёжное свидетельство о том, что ушло в файл, — заголовок внутри него.
	 *
	 * @return версия из `<openrocket version="…">` или пустая строка, если заголовка не нашлось
	 */
	static String formatVersion(byte[] archive) {
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
			for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
				if (!entry.getName().endsWith(".ork")) {
					continue;
				}
				// Хватит начала: заголовок `<openrocket …>` идёт вторым объявлением после `<?xml …?>`,
				// и читатель (`OpenRocketHandler`) смотрит только на него.
				byte[] head = new byte[256];
				int read = zip.read(head);
				if (read <= 0) {
					return "";
				}
				Matcher version = VERSION_IN_HEADER.matcher(new String(head, 0, read, StandardCharsets.UTF_8));
				return version.find() ? version.group(1) : "";
			}
		} catch (IOException e) {
			return "";
		}
		return "";
	}

	private static final Pattern VERSION_IN_HEADER = Pattern.compile("<openrocket\\s+version=\"([^\"]+)\"");

	/** The archive, what the core had to say about writing it, and the file format it was written in. */
	record Saved(byte[] content, int warnings, String formatVersion) {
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
