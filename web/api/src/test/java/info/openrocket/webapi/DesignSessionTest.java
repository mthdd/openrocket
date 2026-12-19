package info.openrocket.webapi;

import info.openrocket.core.startup.OpenRocketCore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the path a browser takes on the debug page: open a design, read its numbers, change one
 * dimension and see both the geometry and the numbers move.
 */
class DesignSessionTest {

	private static Path sample;

	@BeforeAll
	static void requireSample() {
		OpenRocketCore.initialize();
		String path = System.getProperty("openrocket.sampleFile");
		sample = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(sample != null && Files.isReadable(sample), "sample design not present: " + path);
	}

	@Test
	void loadComplaintsAreKeptForThePage() throws Exception {
		DesignSession clean = new DesignSession();
		clean.open(sample);
		assertEquals("[]", clean.loadWarningsJson(), "the sample should open without complaints");

		// Written by a newer desktop, so the core says it does not know the version and reads the file
		// anyway. The page has to show that sentence, not open the design in silence.
		DesignSession future = new DesignSession();
		future.open(sample.resolveSibling("future-version.ork"));
		assertTrue(future.loadWarningsJson().contains("Unsupported document version 99.99"),
				"a file from a newer version must say so: " + future.loadWarningsJson());
	}

	@Test
	void dimensionChangeMovesGeometryAndNumbers() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		MeshBuffers before = session.mesh();
		double cgBefore = session.stats().cgX();

		// Far below any lower bound: the session clamps it, so the tube ends up as short as allowed.
		assertTrue(session.setDimension("bodyTubeLength", 0.001), "the sample design should have a body tube");
		assertFalse(session.setDimension("noSuchDimension", 1.0), "an unknown dimension should be refused");

		MeshBuffers after = session.mesh();
		assertTrue(after.boundsMax()[0] < before.boundsMax()[0], "a shorter tube must shorten the model");
		assertNotEquals(cgBefore, session.stats().cgX(), "the centre of gravity must follow the dimension");
	}

	@Test
	void dimensionListCarriesWhatTheClientNeeds() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		String dimensions = session.dimensionsJson();
		assertTrue(dimensions.startsWith("[") && dimensions.endsWith("]"), "the list must be a JSON array");
		assertTrue(dimensions.contains("\"name\":\"bodyTubeLength\""), "the body tube length should be editable");
		assertTrue(dimensions.contains("\"min\":") && dimensions.contains("\"max\":"),
				"the client builds its slider from min and max");
	}

	@Test
	void savedDesignLoadsBackWithTheSameNumbers() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);
		session.setDimension("bodyTubeLength", 0.001);

		MeshBuffers before = session.mesh();
		double massBefore = session.stats().massKg();

		DesignSession.Saved saved = session.save();
		assertTrue(saved.content().length > 0, "the archive should not be empty");

		Path temp = Files.createTempFile("web-api-roundtrip-", ".ork");
		try {
			Files.write(temp, saved.content());
			DesignSession reloaded = new DesignSession();
			reloaded.open(temp);

			MeshBuffers after = reloaded.mesh();
			assertTrue(Arrays.equals(before.indices(), after.indices()), "the saved file must hold the same triangles");
			assertEquals(before.boundsMax()[0], after.boundsMax()[0], 1e-3, "the saved bounds must match the model");
			assertEquals(massBefore, reloaded.stats().massKg(), 1e-3, "the saved mass must match the model");
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	/**
	 * Версию формата выбирает ядро, и всегда свою текущую — `calculateNecessaryFileVersion` возвращает
	 * константу, а не подсчёт по содержанию. Если этот тест упал, ядро перешло на новую версию, и решение
	 * «показывать ли в браузере, что файл свежее релизной настолки» надо принять заново.
	 */
	@Test
	void savedFileSaysWhichFormatItWasWrittenIn() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		DesignSession.Saved saved = session.save();
		assertEquals("1.11", saved.formatVersion(),
				"страница обещает показать именно ту версию, что лежит в архиве");
	}

	@Test
	void twoLoadsOfOneFileProduceTheSameBytes() throws Exception {		DesignSession first = new DesignSession();
		first.open(sample);
		DesignSession second = new DesignSession();
		second.open(sample);

		MeshBuffers a = first.mesh();
		MeshBuffers b = second.mesh();
		assertTrue(Arrays.equals(a.positions(), b.positions()), "triangle order must not depend on the load");
		assertTrue(Arrays.equals(a.indices(), b.indices()), "index order must not depend on the load");
	}

	/**
	 * The browser slices one buffer into components, so the slices must tile the buffer: no gap, no
	 * overlap, nothing outside.
	 */
	@Test
	void partsCoverTheBuffersWithoutGaps() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);
		MeshBuffers buffers = session.mesh();

		int vertexCursor = 0;
		int indexCursor = 0;
		for (MeshBuffers.Part part : buffers.parts()) {
			assertEquals(vertexCursor, part.vertexStart(),
					"the vertex slice of " + part.name() + " must start where the previous one ended");
			assertEquals(indexCursor, part.indexStart(),
					"the index slice of " + part.name() + " must start where the previous one ended");
			assertTrue(part.vertexEnd() >= part.vertexStart(), "a slice must not run backwards");
			vertexCursor = part.vertexEnd();
			indexCursor = part.indexEnd();
		}

		assertEquals(buffers.positions().length / 3, vertexCursor, "the slices must cover every vertex");
		assertEquals(buffers.indices().length, indexCursor, "the slices must cover every index");
	}

	/**
	 * The tree is how a client names a component, so it must account for exactly the geometry the mesh
	 * endpoint handed out — every instance, including each fin of a fin set and the motor, which is not
	 * a component of the tree.
	 */
	@Test
	void treeRowsAddUpToTheMesh() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);
		MeshBuffers buffers = session.mesh();

		String tree = session.treeJson();
		System.out.println("component tree: " + tree);
		assertTrue(tree.startsWith("[{\"id\":\"\""), "the rocket itself must be the first row");
		assertTrue(tree.contains("/motor\""), "the motor must hang under its mount");

		java.util.regex.Matcher slices =
				java.util.regex.Pattern.compile("\\[(\\d+),(\\d+),(\\d+),(\\d+)\\]").matcher(tree);
		int vertices = 0;
		int indices = 0;
		int sliceCount = 0;
		while (slices.find()) {
			vertices += Integer.parseInt(slices.group(2));
			indices += Integer.parseInt(slices.group(4));
			sliceCount++;
		}

		assertEquals(buffers.parts().size(), sliceCount, "every instance of the mesh must belong to a row");
		assertEquals(buffers.positions().length / 3, vertices, "the rows must account for every vertex");
		assertEquals(buffers.indices().length, indices, "the rows must account for every index");
	}

	/**
	 * The flight numbers the page shows, pinned for the sample design the way {@code CoreNumbersTest}
	 * pins the statics: an 8.3&nbsp;kg rocket on the thrust curve stored in the file reaches about
	 * 37&nbsp;m and 67&nbsp;m/s within the 1.07&nbsp;s the engine integrated.
	 *
	 * <p>That trajectory is short for a reason worth naming, because it looks wrong until it is
	 * explained: the design has no recovery device and its stability margin is negative, so the engine
	 * stopped right after burnout with the rocket still climbing at 64&nbsp;m/s and an angle of attack of
	 * 100&deg;. Both complaints come back in {@link SimulationReport#warnings()} — which is exactly why
	 * they are part of the answer rather than something the reader has to guess. The timings are printed
	 * because they decide whether the browser may ask for a simulation after every slider change.</p>
	 */
	@Test
	void simulationFliesTheDesignAndRepeatsItself() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		long started = System.nanoTime();
		SimulationReport first = session.simulate();
		long firstMillis = (System.nanoTime() - started) / 1_000_000;

		started = System.nanoTime();
		SimulationReport second = session.simulate();
		long secondMillis = (System.nanoTime() - started) / 1_000_000;
		System.out.printf("simulated %s in %d ms, repeated in %d ms%n", first, firstMillis, secondMillis);

		assertEquals(36.875, first.apogeeM(), 0.05, "the highest point of the sample design");
		assertEquals(66.88, first.maxVelocityMs(), 0.05, "the velocity peak of the sample design");
		assertTrue(first.timeToApogeeS() > 0, "the climb must take time");
		assertFalse(first.recoveryDeployed(), "the sample design has no recovery device");
		assertEquals(first.timeToApogeeS(), first.flightTimeS(), 1e-9,
				"the trajectory ends where the highest point is, the flight being cut short");
		assertTrue(first.maxAccelerationG() > 1, "the rocket must accelerate faster than gravity falls");
		// The text is the core's own, in the locale the tests run in.
		assertTrue(String.join(";", first.warnings()).contains("No recovery device"),
				"the engine's complaints must reach the page: " + first.warnings());
		assertEquals(first.apogeeM(), second.apogeeM(), 1e-9, "a pinned seed must repeat the flight");
		assertEquals(first.flightTimeS(), second.flightTimeS(), 1e-9, "a pinned seed must repeat the timing");
	}

	/**
	 * A staging design is what the single-stage numbers say nothing about: the core keeps flying the
	 * parent branch — the sustainer — and gives the separated booster a branch of its own, whose own
	 * apogee here is 144&nbsp;m against the sustainer's 305&nbsp;m. Mixing the two would be as wrong as
	 * hiding one, so the answer names the branch it counted ({@code branchName}) next to the count
	 * ({@code branches}), and this test holds both.
	 */
	@Test
	void twoStageFlightNamesTheBranchItDescribes() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		SimulationReport flight = session.simulate();
		System.out.println("two-stage flight " + flight);

		assertEquals(2, flight.branchCount(), "the separated booster gets its own branch");
		assertEquals("Sustainer", flight.branchName(), "the numbers must name the flight they describe");
		assertTrue(flight.recoveryDeployed(), "this design carries a parachute, so recovery must deploy");
		assertTrue(flight.warnings().isEmpty(), "a healthy design should fly without complaints: " + flight.warnings());
		assertEquals(305.03, flight.apogeeM(), 1.0, "the sustainer's apogee, in the range two C6 stages give");
		assertEquals(65.88, flight.flightTimeS(), 1.0, "the flight includes the descent under the parachute");
		assertTrue(flight.flightTimeS() > flight.timeToApogeeS(), "the descent must outlast the climb");
		// The two numbers the page shows next to them: a soft landing under the parachute, and the delay
		// that would have put the ejection at the top of the coast.
		assertEquals(5.81, flight.groundHitVelocityMs(), 0.5, "the landing speed under the parachute");
		assertEquals(4.80, flight.optimumDelayS(), 0.5, "the ejection delay that would give the highest apogee");

		// The curve the page draws comes from the same branch as the numbers above, so the two must agree
		// at both ends: it starts at ignition, ends where the engine stopped, and tops out at the apogee.
		assertTrue(flight.series().size() > 10, "a minute of flight must carry a curve worth drawing");
		assertTrue(flight.series().size() <= 201,
				"but the answer must stay small enough to send after every slider move");
		assertEquals(0.0, flight.series().get(0).timeS(), 1e-9, "the curve starts at ignition");
		assertEquals(flight.flightTimeS(), flight.series().get(flight.series().size() - 1).timeS(), 0.06,
				"the curve must reach the last step the engine integrated");
		double sampledApogee = flight.series().stream().mapToDouble(SimulationReport.Sample::altitudeM).max().orElse(0);
		assertEquals(flight.apogeeM(), sampledApogee, 1.0,
				"the sampled curve must top out where the answer says the apogee is");
		assertTrue(flight.moments().stream()
						.anyMatch(moment -> moment.type().equals("RECOVERY_DEVICE_DEPLOYMENT")),
				"the events must say when the parachute left the tube: " + flight.moments());
		assertEquals(1, flight.otherBranches().size(), "the separated stage must be drawable too");
		assertEquals("Booster", flight.otherBranches().get(0).name(), "and named as the core names it");
		assertTrue(flight.otherBranches().get(0).series().size() > 10, "with a curve of its own");
		// The wire format is what the page iterates, and it broke once on a missing bracket that no
		// assertion on the record could see.
		assertTrue(flight.toJson().contains("\"otherBranches\":[[\"Booster\",[["),
				"the points of a branch must be nested inside that branch's own array");
	}

	/**
	 * Conditions are part of the answer and of the session, not of the request that happened to carry
	 * them: the page changes one field at a time, so a value it set must still be in force — and visible
	 * — after every request that follows it.
	 *
	 * <p>The wind is what is changed here because it is what a person actually sets, and it is changed
	 * on the core's own wind model: the two trajectories differ by what the engine integrated, not by
	 * anything this harness estimates.</p>
	 */
	@Test
	void launchConditionsSurviveRequestsAndMoveTheFlight() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		SimulationReport calm = session.simulate();
		assertEquals(36.875, calm.apogeeM(), 0.05, "a new session must fly under the conditions the core "
				+ "gives a new simulation, which is the only way its numbers are comparable with the desktop");

		assertTrue(session.setCondition("windAverageMs", "8"));
		assertTrue(session.setCondition("launchAltitudeM", "1500"));
		assertFalse(session.setCondition("windy", "8"), "an unknown condition must be refused");

		SimulationReport gusty = session.simulate();
		assertEquals(8.0, gusty.conditions().windAverageMs(), 1e-9,
				"the answer must report the wind it was flown under");
		assertEquals(1500.0, gusty.conditions().launchAltitudeM(), 1e-9, "...and the altitude of the launch site");
		assertNotEquals(calm.apogeeM(), gusty.apogeeM(), 0.05, "the wind must change the flight, not just its label");
	}

	/**
	 * The page offers the configurations the design carries and sends back the key it was given, so a
	 * key must be accepted as it came out — and an unknown one must be refused rather than silently
	 * flying something else.
	 */
	@Test
	void answerOffersTheConfigurationsThePageCanChoose() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);
		SimulationReport flight = session.simulate();

		assertFalse(flight.configurations().isEmpty(), "every design carries at least its default configuration");
		assertTrue(flight.configurations().stream()
						.anyMatch(option -> option.key().equals(flight.configuration())),
				"the configuration that flew must be one of the offered ones: " + flight.configurations());
		assertFalse(flight.motors().isEmpty(), "a flight must be attributed to the motors that flew it");
		assertTrue(session.setCondition("configuration", flight.configuration()),
				"the key the page was given must be accepted back");
		assertEquals(flight.apogeeM(), session.simulate().apogeeM(), 1e-9,
				"re-selecting the configuration the design already chose must fly the same flight");

		IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
				() -> session.setCondition("configuration", "no-such-key"));
		assertTrue(unknown.getMessage().contains("no flight configuration"), unknown.getMessage());
	}

	/**
	 * The panel of a component is what a person edits on the page, so the fields it lists must be the
	 * ones the core really holds, and a number sent to it must mean what the label next to it says. The
	 * two dimensions the harness picked out of the tree are covered by
	 * {@link #dimensionChangeMovesGeometryAndNumbers()}; this covers every other component, which is
	 * named by its tree id and reaches the core through {@code /api/component}.
	 */
	@Test
	void componentPanelEditsTheComponentItDescribes() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		java.util.regex.Matcher row = java.util.regex.Pattern
				.compile("\\{\"id\":\"([^\"]*)\",\"name\":\"[^\"]*\",\"type\":\"BodyTube\"")
				.matcher(session.treeJson());
		assertTrue(row.find(), "the sample design must have a body tube in its tree");
		String tubeId = row.group(1);

		String panel = session.componentJson(tubeId);
		assertTrue(panel != null && panel.contains("\"name\":\"length\""),
				"the panel of a body tube must offer its length: " + panel);
		assertTrue(panel.contains("\"kind\":\"stat\""),
				"and show what the mass calculation makes of the component");

		double before = session.mesh().boundsMax()[0];
		assertTrue(session.setComponentField(tubeId, "length", "20"), "a listed field must be settable by name");
		assertFalse(session.setComponentField(tubeId, "noSuchField", "1"), "an unknown field must be refused");
		assertFalse(session.setComponentField("9/9/9", "length", "1"), "an unknown component must be refused");

		// Twenty means twenty millimetres, the unit printed next to the field — not twenty metres, and not
		// twenty divided by a thousand. The core stores metres, so this is where those two meet.
		java.util.regex.Matcher value = java.util.regex.Pattern
				.compile("\"name\":\"length\".*?\"value\":([0-9.eE+-]+)").matcher(session.componentJson(tubeId));
		assertTrue(value.find(), "the panel must report the length it kept");
		assertEquals(20.0, Double.parseDouble(value.group(1)), 0.01, "a field keeps the unit it was printed in");
		assertTrue(session.mesh().boundsMax()[0] < before, "a shorter tube must shorten the model");

		java.util.regex.Matcher cone = java.util.regex.Pattern
				.compile("\\{\"id\":\"([^\"]*)\",\"name\":\"[^\"]*\",\"type\":\"NoseCone\"")
				.matcher(session.treeJson());
		assertTrue(cone.find(), "the sample design must have a nose cone");
		String conePanel = session.componentJson(cone.group(1));
		assertTrue(conePanel != null && conePanel.contains("\"kind\":\"choice\"")
				&& conePanel.contains("\"options\":["),
				"a nose cone must offer the shapes the core knows, with the core's own names: " + conePanel);
	}

	/**
	 * Материал и способ позиции — те два поля, на которые в панели чаще всего натыкаются и которых в ней
	 * не было. Список материалов не переписан здесь, а пришёл из базы ядра, и проверка считает его строки
	 * так, чтобы выбранное значение обязательно стояло среди предложенных: иначе страница показала бы
	 * первую строку вместо материала, который в детали сейчас лежит.
	 */
	@Test
	void panelOffersTheCoreMaterialListAndThePositionMethod() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);

		java.util.regex.Matcher row = java.util.regex.Pattern
				.compile("\\{\"id\":\"([^\"]*)\",\"name\":\"[^\"]*\",\"type\":\"BodyTube\"")
				.matcher(session.treeJson());
		assertTrue(row.find(), "the sample design must have a body tube in its tree");
		String tubeId = row.group(1);

		String panel = session.componentJson(tubeId);
		assertTrue(panel.contains("\"name\":\"axialMethod\""),
				"the panel must offer the method the position is counted from: " + panel);
		assertTrue(panel.contains("\"name\":\"material\""), "and the material of the component");
		assertTrue(panel.contains("\"name\":\"density\""), "and its density");

		java.util.regex.Matcher list = java.util.regex.Pattern
				.compile("\"name\":\"material\".*?\"value\":\"([^\"]*)\",\"options\":\\[(.*?)\\]\\}")
				.matcher(panel);
		assertTrue(list.find(), "the material field must carry its list of options");
		String choices = list.group(2);
		int rows = choices.isEmpty() ? 0 : choices.split("\\],\\[").length;
		// Десятки строк — не украшение, а доказательство, что список пришёл из базы ядра: групп всего
		// тринадцать, и панель из групп никогда не набрала бы столько.
		assertTrue(rows > 20, "the material list must be the database of the core, not a guess: " + rows);
		assertTrue(choices.contains("[\"" + list.group(1) + "\","),
				"the material a component holds must be one of the options offered: " + list.group(1));
		// У объёмного материала плотность в кг/м³, и подпись поля обязана это говорить: у нитевого она
		// другая, и перепутать их значит прочитать 0.0018 как триста.
		assertTrue(panel.contains("\"unit\":\"кг/м³\""), "a bulk material must be priced in kg per cubic metre");
		assertTrue(choices.contains("8600"), "the core lists brass, so the web panel must too");

		java.util.regex.Matcher brass = java.util.regex.Pattern
				.compile("\\[\"(\\d+)\",\"[^\"]*8600[^\"]*\"\\]").matcher(choices);
		assertTrue(brass.find(), "the brass option must carry the number the page sends back: " + choices);
		session.stats();
		double before = statGrams(session.componentJson(tubeId));
		assertTrue(session.setComponentField(tubeId, "material", brass.group(1)),
				"the option number must name a material the panel listed");
		session.stats();
		double after = statGrams(session.componentJson(tubeId));
		assertTrue(after > before * 2,
				"a metal replacing a plastic must weigh more, which is the proof it reached the core: "
						+ before + " -> " + after);

		// Способ позиции ядро хранит перечислением, и сам по себе он деталь не двигает: при смене способа
		// ядро переписывает смещение так, чтобы место осталось прежнее. Поэтому панель обязана показать
		// новое число смещения при прежнем центре тяжести — это и есть доказательство, что поле живое.
		assertTrue(session.setComponentField(tubeId, "axialMethod", "TOP"), "a method the core knows must be accepted");
		assertTrue(session.componentJson(tubeId).matches("(?s).*\"name\":\"axialMethod\".*\"value\":\"TOP\".*"),
				"the panel must report the method it kept");
		double offsetFromTop = numberField(session.componentJson(tubeId), "axialOffset");
		double cgBefore = cgOf(session.stats().toJson());
		assertTrue(session.setComponentField(tubeId, "axialMethod", "BOTTOM"));
		double offsetFromBottom = numberField(session.componentJson(tubeId), "axialOffset");
		assertTrue(Math.abs(offsetFromTop - offsetFromBottom) > 1e-6,
				"the offset must be re-counted from the new reference: " + offsetFromTop + " -> " + offsetFromBottom);
		assertTrue(Math.abs(cgBefore - cgOf(session.stats().toJson())) < 1e-9,
				"and the part must stay where it was, which is how the core keeps a method change harmless");
		assertThrows(IllegalArgumentException.class, () -> session.setComponentField(tubeId, "material", "seven"),
				"a material the panel never listed must be refused, not guessed");
	}

	/** Число поля панели в той единице, в которой панель его напечатала. */
	private static double numberField(String panel, String name) {
		java.util.regex.Matcher value = java.util.regex.Pattern
				.compile("\"name\":\"" + name + "\".*?\"value\":([0-9.eE+-]+)").matcher(panel);
		assertTrue(value.find(), "the panel must report the field it kept: " + name + " in " + panel);
		return Double.parseDouble(value.group(1));
	}

	/** Масса детали из её панели: то, что оставил последний расчёт, поэтому перед чтением просят статику. */
	private static double statGrams(String panel) {
		return numberField(panel, "mass");
	}

	/** Центр тяжести из статики: туда, куда съезжает деталь, когда её двигаешь вдоль оси. */
	private static double cgOf(String statsJson) {
		java.util.regex.Matcher cg = java.util.regex.Pattern.compile("\"cgX\":([0-9.eE+-]+)").matcher(statsJson);
		assertTrue(cg.find(), "the statics must report the centre of gravity: " + statsJson);
		return Double.parseDouble(cg.group(1));
	}

	/**
	 * Building a design up is what the palette is for, and the rule of which part goes where is not
	 * this harness's: {@code isCompatible} of the core decides which buttons the desktop lights, so it
	 * decides which options the page lists, and {@code addChild} refuses what is left over.
	 */
	@Test
	void paletteAddsAndRemovesOnePart() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);

		String stageId = idOf(session.treeJson(), "AxialStage");
		String chuteId = idOf(session.treeJson(), "Parachute");
		int before = rows(session.treeJson());

		assertTrue(session.componentReportJson(stageId).contains("[[\""),
				"a stage must offer the parts the core lets it carry");
		assertTrue(session.componentReportJson(chuteId).contains("\"addable\":[]"),
				"a parachute carries nothing, and that is the core's rule, not a choice of this harness");

		String tubeId = session.addComponent(stageId, "BodyTube");
		assertEquals(before + 1, rows(session.treeJson()), "exactly one component must appear");
		assertTrue(session.componentJson(tubeId).contains("\"name\":\"length\""),
				"and its panel must be ready for the numbers a new part does not have yet");

		assertThrows(IllegalStateException.class, () -> session.addComponent(chuteId, "BodyTube"),
				"the core refuses a tube inside a parachute");
		assertThrows(IllegalArgumentException.class, () -> session.addComponent(stageId, "NoSuchPart"),
				"and an invented palette key");

		assertEquals(stageId, session.removeComponent(tubeId), "removing leaves the page on the parent");
		assertEquals(before, rows(session.treeJson()), "and the design is what it was");
	}

	/**
	 * Копия детали и её место в ряду: дублирование обязано поставить копию рядом с оригиналом, шаг вверх —
	 * переставить их местами, а шаг за край ряда — ничего не испортить. Дерево при этом перечитывается
	 * заново, потому что адреса веток состоят из позиций детей, и перестановка меняет их все.
	 */
	@Test
	void duplicateAndMoveRebuildTheTreeLikeTheDesktop() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		String stageId = idOf(session.treeJson(), "AxialStage");

		String tubeId = session.addComponent(stageId, "BodyTube");
		int withTube = rows(session.treeJson());
		String copyId = reportId(session.duplicateReportJson(tubeId));
		assertEquals(withTube + 1, rows(session.treeJson()), "a copy adds exactly one component");
		assertTrue(session.componentJson(copyId).contains("\"type\":\"BodyTube\""),
				"the copy must be a component of its own, with a panel of its own");
		assertEquals(positionOf(tubeId) + 1, positionOf(copyId),
				"the copy must sit right after the part it was made from");

		String moved = reportId(session.moveReportJson(copyId, -1));
		assertEquals(positionOf(tubeId), positionOf(moved),
				"one step up must swap the copy with the part that stood before it");
		assertEquals(withTube + 1, rows(session.treeJson()), "and a step must neither add nor lose a component");

		// За край ряда кнопка не ошибки, а ничего: на телефоне её нажимают не глядя, и сервер не имеет
		// права превращать такой тычок в отказ.
		assertEquals(positionOf(moved), positionOf(reportId(session.moveReportJson(moved, -99))),
				"a step past the top of the row must leave the part where it was");
		assertEquals(positionOf(moved), positionOf(reportId(session.moveReportJson(moved, 99))),
				"and the same below the last part of the row");
	}

	/** Адрес компонента из отчёта о нём: именно на него страница переходит после правки. */
	private static String reportId(String report) {
		java.util.regex.Matcher id = java.util.regex.Pattern
				.compile("\"component\":\\{\"id\":\"([^\"]*)\"").matcher(report);
		assertTrue(id.find(), "the report must name the component it describes: " + report);
		return id.group(1);
	}

	/** Which number a branch holds among the children of its parent — the last piece of its tree id. */
	private static int positionOf(String id) {
		return Integer.parseInt(id.substring(id.lastIndexOf('/') + 1));
	}

	/**
	 * The simulations a design carries, listed the way the desktop lists them. The rows are not this
	 * harness's invention: a design opened from a file brings its own simulation with the numbers that
	 * file stored, duplicating makes a second set of conditions to compare, and it is flying a row that
	 * puts numbers into it — which is also why a row reports its own flight rather than the last thing
	 * the page asked for.
	 */
	@Test
	void simulationsTableListsSelectsAndFliesRows() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);

		String listed = session.simulationsJson();
		assertTrue(listed.contains("\"Simulation 1\""), "the design's own simulation must be listed: " + listed);
		assertTrue(listed.contains("\"columns\":[[\""),
				"the table must carry its headers, and the page must not invent them");
		assertFalse(listed.contains("simpanel.col."),
				"the headers come out of the core's catalog; a bare key means the lookup missed");
		assertTrue(listed.contains("\"selected\":0"), "and the page starts on the first row");

		assertTrue(session.selectSimulation("0"));
		SimulationReport flown = session.simulate();
		assertTrue(session.simulationsJson().contains("\"statusKey\":\"UPTODATE\""),
				"a row flown here must read as current, as the desktop table marks it");

		session.duplicateSimulation();
		String copied = session.simulationsJson();
		assertTrue(copied.contains("\"Simulation 2\""), "duplicating names the copy the way the core names it");
		assertTrue(copied.contains("\"hasData\":false"), "the copy has not flown, and the row says so");
		assertTrue(copied.contains("\"selected\":1"), "and the page moves to it, since it was made to be edited");

		assertEquals(flown.apogeeM(), session.simulate().apogeeM(), 1e-9,
				"a copy flies the same conditions until someone changes them");
		assertTrue(session.selectSimulation("0"), "and a row of the list is selectable by its number");
		assertTrue(session.setCondition("simulation", "9"),
				"a link naming a row the reopened design lost is clamped, not refused");
		assertTrue(session.simulationsJson().contains("\"selected\":1"),
				"and the answer names the row it landed on, which is what the page writes back into the URL");
		assertFalse(session.selectSimulation("9"), "a row the design does not have is refused outright");
		assertThrows(IllegalArgumentException.class, () -> session.selectSimulation("first"),
				"and a row that is not a number is not silently the first one");
	}

	/**
	 * «Run all» of the desktop: a table in which only the row someone happened to click has numbers does
	 * not compare, so the call that flies every row has to leave every row holding numbers of its own —
	 * and the switches of the condition bar have to survive the round trip they are written with.
	 */
	@Test
	void runningEverySimulationFillsTheTableAndTheSwitchesRoundTrip() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		session.duplicateSimulation();
		assertTrue(session.simulationsJson().contains("\"hasData\":false"),
				"the copy has not flown before the call that is supposed to fly it");

		SimulationReport report = session.simulateAll();
		assertTrue(report.apogeeM() > 0, "the reported flight is a flight: " + report.apogeeM());
		String listed = session.simulationsJson();
		assertFalse(listed.contains("\"hasData\":false"), "every row holds numbers after it: " + listed);
		assertTrue(listed.contains("\"selected\":1"), "and the page stays on the row it asked to report");

		assertTrue(session.setCondition("launchIntoWind", "false"));
		assertTrue(session.simulate().toJson().contains("\"launchIntoWind\":false"),
				"a switch the page set is a switch the answer reports back");
		assertTrue(session.setCondition("standardAtmosphere", "false"));
		assertFalse(session.simulate().toJson().contains("\"standardAtmosphere\":true"),
				"and so is the other one: " + session.simulate().toJson());
	}

	/**
	 * A wind sounding instead of an assumed average: the desktop reads a CSV table of levels, and the page
	 * has to answer with the flight flown under that table and say so, because the numbers of the
	 * condition bar describe the average model and would otherwise keep claiming a wind the flight never
	 * had. Clearing the table has to bring the old flight back exactly.
	 */
	@Test
	void windTableFromCsvFliesTheDesignAndClearsBackToTheAverage() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		double averageApogee = session.simulate().apogeeM();
		assertEquals("average", session.simulate().conditions().windModel(), "a design opens on the average wind");

		SimulationReport tabled = session.importWindLevels(
				"altitude,speed,direction,stddev\n0,14,270,2\n1000,20,285,3\n3000,26,300,4\n", ",");
		assertEquals("multi", tabled.conditions().windModel(), "the answer says which wind flew the design");
		assertEquals(3, tabled.conditions().windLevels(), "and how many levels it read: " + tabled.conditions());
		assertEquals(3000, tabled.conditions().windTopM(), 1e-9, "and where the table stops");
		assertNotEquals(averageApogee, tabled.apogeeM(), 1e-9, "the sounding must actually fly differently");

		SimulationReport cleared = session.clearWindLevels();
		assertEquals("average", cleared.conditions().windModel(), "clearing returns to the average model");
		assertEquals(averageApogee, cleared.apogeeM(), 1e-9, "and the flight of the average wind comes back exactly");

		assertThrows(IllegalArgumentException.class,
				() -> session.importWindLevels("wind,speed,direction\n1,2,3\n", ","),
				"a file without an altitude column is refused, not flown");
		assertEquals(averageApogee, session.simulate().apogeeM(), 1e-9,
				"and the refused import leaves the wind it had before");
	}

	/**
	 * A motor of the thrust-curve database, picked the way the page picks one: the mount lists what it
	 * holds and what fits it, a search narrows that, and fitting a different motor moves the mass and the
	 * flight — which is the whole point of having a motor in the panel rather than the one the file
	 * happened to carry.
	 */
	@Test
	void motorListAndAssignmentFollowTheMount() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);

		String tree = session.treeJson();
		String mount = motorMountId(tree);
		String listed = session.motorJson(mount + "/motor", "");
		assertTrue(listed.contains("\"mount\":true"), mount + " holds a motor in the design: " + listed);
		assertTrue(listed.contains("\"current\":{\"digest\":\""),
				"the motor the design carries must be reported, not an empty mount");
		assertTrue(listed.contains("\"options\":[{\"digest\":\""), "and the database must answer with motors");
		assertFalse(listed.contains("\"fits\":false"),
				"the list without a search is limited to the mount, so nothing in it should be marked as not fitting");

		String searched = session.motorJson(mount + "/motor", "Dart");
		assertTrue(searched.contains("\"designation\":\"Dart\""), "a search by name finds the motor by name");
		String digest = firstDigest(searched);

		double apogeeBefore = session.simulate().apogeeM();
		double massBefore = session.stats().massKg();
		String report = session.setMotor(mount + "/motor", digest, "NoThrust", "Dart", 0);
		assertTrue(report.contains("\"current\":{\"digest\":\"" + digest),
				"the report after fitting a motor must name the motor that was fitted: " + report);
		assertNotEquals(massBefore, session.stats().massKg(), "a different motor weighs differently");

		SimulationReport flown = session.simulate();
		assertTrue(flown.motors().stream().anyMatch(usage -> "Dart".equals(usage.designation())),
				"the flight must be flown on the motor that was fitted, not the one the file carried: "
						+ flown.motors());
		assertTrue(Math.abs(flown.apogeeM() - apogeeBefore) > 1.0,
				"a fraction of a newton-second cannot fly the rocket the C6 flew");

		assertThrows(IllegalArgumentException.class,
				() -> session.setMotor(mount + "/motor", "nosuchdigest", null, null, -1),
				"a motor the database does not have is refused, not silently ignored");
		assertFalse(session.motorJson(idOf(tree, "NoseCone"), "").contains("\"mount\":true"),
				"a nose cone holds no motor, so it is not offered a motor row");
	}

	/**
	 * Undo and redo of the open design. The history is the core's, including its simulations, so the bar
	 * is exact: undoing a dimension must bring back the numbers it had, to the last digit, and redoing it
	 * must take them away again — a design that came back <em>close</em> to what it was would be a design
	 * silently rewritten.
	 */
	@Test
	void undoReturnsTheNumbersAndRedoTakesThemAgain() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		assertNull(session.undo(""), "a design just opened has nothing to undo");

		double massBefore = session.stats().massKg();
		double apogeeBefore = session.simulate().apogeeM();
		assertTrue(session.setDimension("bodyTubeLength", 0.001), "the sample design should have a body tube");
		double massChanged = session.stats().massKg();
		double apogeeChanged = session.simulate().apogeeM();
		assertNotEquals(massBefore, massChanged, "the dimension must have moved the design");
		assertTrue(session.undo("").contains("\"undo\":{"), "every report names the state of the buttons");
		assertEquals(massBefore, session.stats().massKg(), 1e-9, "undo brings the mass back exactly");
		assertEquals(apogeeBefore, session.simulate().apogeeM(), 1e-9, "and the flight is the flight it was");

		session.redo("");
		assertEquals(massChanged, session.stats().massKg(), 1e-9, "redo takes the change back");
		assertEquals(apogeeChanged, session.simulate().apogeeM(), 1e-9, "and flies it again");

		assertTrue(session.setComponentField(idOf(session.treeJson(), "BodyTube"), "length", "0.02"));
		double lengthAfter = session.stats().massKg();
		session.undo("");
		assertEquals(massChanged, session.stats().massKg(), 1e-9,
				"a field typed in the panel is undone as exactly as a slider");
		assertNotEquals(lengthAfter, session.stats().massKg(), "and the change was there to be undone");
	}

	/**
	 * The step list next to the undo button: the page has to be told not only that something can be
	 * undone, but what each step was and where the cursor stands, because choosing a row means walking the
	 * core one step at a time until the cursor in the answer says it arrived.
	 */
	@Test
	void historyListNamesItsStepsAndTheCursorMovesWithUndo() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		assertEquals(0, historySteps(session.undoJson()).size(), "a design just opened has nothing to name");
		assertEquals(0, historyApplied(session.undoJson()), "and nothing of it applied");

		session.setDimension("bodyTubeLength", 0.001);
		String first = session.undoJson();
		assertEquals(1, historySteps(first).size(), "the first change is listed by name: " + first);
		assertTrue(historySteps(first).get(0).contains("размер"), "and the row says what changed: " + first);
		assertFalse(historySteps(first).get(0).endsWith(",true]"), "and it is not marked undone: " + first);
		assertEquals(1, historyApplied(first), "so the row counts as applied: " + first);

		session.setComponentField(idOf(session.treeJson(), "BodyTube"), "length", "0.02");
		String second = session.undoJson();
		assertEquals(2, historySteps(second).size(), "the next change adds its own row: " + second);
		assertTrue(historySteps(second).get(1).contains("поле"), "and names it too: " + second);
		assertEquals(2, historyApplied(second), "both changes stand applied: " + second);

		session.undo("");
		String undone = session.undoJson();
		assertEquals(1, historyApplied(undone), "undo brings the cursor back one step: " + undone);
		assertTrue(historySteps(undone).get(1).endsWith(",true]"), "the step it released waits for redo: " + undone);
		assertFalse(historySteps(undone).get(0).endsWith(",true]"), "the step still in the design does not: " + undone);
	}

	/**
	 * Jumping the history list to a row the page picked. The core walks one saved state at a time, so the
	 * server does the walking and answers once; the design afterwards must be the design of that row to
	 * the digit, because a jump that landed <em>near</em> the chosen step would be a silently rewritten
	 * design.
	 */
	@Test
	void jumpingTheHistoryListLandsOnTheDesignOfThatRow() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		double massOrigin = session.stats().massKg();

		session.setDimension("bodyTubeLength", 0.001);
		double massShort = session.stats().massKg();
		session.setComponentField(idOf(session.treeJson(), "BodyTube"), "length", "0.02");
		double massTyped = session.stats().massKg();
		assertEquals(2, historyApplied(session.undoJson()), "two changes stand applied before the jump");

		session.jumpToHistory("", 0);
		assertEquals(0, historyApplied(session.undoJson()), "the row named origin lands on the origin");
		assertEquals(massOrigin, session.stats().massKg(), 1e-9, "and the design is the design it was there");

		session.jumpToHistory("", 2);
		assertEquals(2, historyApplied(session.undoJson()), "the newest row walks forward again");
		assertEquals(massTyped, session.stats().massKg(), 1e-9, "with both changes back in it");

		assertTrue(session.jumpToHistory("", 1).contains("\"undo\":{"),
				"a jump answers with the state of the buttons, like a step does");
		assertEquals(massShort, session.stats().massKg(), 1e-9, "a row in the middle is the design of that moment");
	}

	/** The named rows of the history list, oldest saved state first, as the page receives them. */
	private static java.util.List<String> historySteps(String undoJson) {
		String marker = "\"steps\":[";
		int from = undoJson.indexOf(marker);
		assertTrue(from >= 0, "the answer carries the step list: " + undoJson);
		String body = undoJson.substring(from + marker.length(), undoJson.length() - 2);
		return body.isEmpty() ? java.util.List.of() : java.util.List.of(body.split("],\\["));
	}

	/** How many of those rows the design holds applied now: the number the page's list is built around. */
	private static int historyApplied(String undoJson) {
		var cursor = java.util.regex.Pattern.compile("\"applied\":(-?\\d+)").matcher(undoJson);
		assertTrue(cursor.find(), "the answer names how much of the history is applied: " + undoJson);
		return Integer.parseInt(cursor.group(1));
	}

	@Test
	void everyWindowGetsItsOwnDesignAndTheQuietestIsDropped() throws Exception {
		MeshServer.Sessions windows = new MeshServer.Sessions();
		DesignSession first = windows.get("A");
		DesignSession second = windows.get("B");
		assertNotSame(first, second, "each window opens its own document of the core");

		first.open(sample);
		second.open(sample);
		assertEquals(1, windows.otherViewers(sample, first), "saving is done over another window's eyes");
		assertEquals(0, windows.otherViewers(null, first), "a design with no file has nobody to warn");

		for (int index = 0; index < MeshServer.Sessions.MAX_SESSIONS; index++) {
			windows.get("window-" + index);
		}
		assertEquals(MeshServer.Sessions.MAX_SESSIONS, windows.size(), "the registry does not grow past its bound");
		assertNotSame(first, windows.get("A"), "the window that stayed quiet longest is the one given up");
	}

	@Test
	void aWindowThatStaysQuietLosesItsDesignToTheTimer() {
		long[] now = {0L};
		MeshServer.Sessions windows = new MeshServer.Sessions(60_000L, () -> now[0]);
		DesignSession first = windows.get("A");
		windows.get("B");

		now[0] = 45_000L;
		windows.get("B");
		now[0] = 105_000L;
		assertEquals(1, windows.expireIdle(), "the timer gives up exactly the window that went quiet");
		assertEquals(1, windows.size(), "the window that asked recently keeps its design");
		assertNotSame(first, windows.get("A"),
				"the quiet window opens the file again as a fresh design, like a second time through the door");
		assertEquals(0, windows.expireIdle(), "an alive window has nothing left to forget");
	}

	@Test
	void assignedMotorIsStillThereWhenReadAgain() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);
		String mount = motorMountId(session.treeJson());

		String digest = firstDigest(session.motorJson(mount + "/motor", "E12"));
		session.setMotor(mount + "/motor", digest, null, null, -1);
		assertTrue(session.motorJson(mount + "/motor", null).contains("\"digest\":\"" + digest + '"'),
				"the mount must still hold the motor that was just assigned");

		// The desktop's panel fires MOTOR_CHANGE after writing, and the core defers rocket events; the
		// second read is the one a browser makes, and it must not fall back to the motor in the file.
		assertTrue(session.motorJson(mount + "/motor", null).contains("\"digest\":\"" + digest + '"'),
				"the change must survive the events it fired");
	}

	@Test
	void assignedMotorIsStillThereWhenReadAgainOnTheTwoStageDesign() throws Exception {
		String path = System.getProperty("openrocket.twoStageFile");
		Path twoStage = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(twoStage != null && Files.isReadable(twoStage), "two-stage design not present: " + path);

		DesignSession session = new DesignSession();
		session.open(twoStage);
		String mount = motorMountId(session.treeJson());

		String digest = firstDigest(session.motorJson(mount + "/motor", "E12"));
		session.setMotor(mount + "/motor", digest, null, null, -1);
		String block = session.motorJson(mount + "/motor", null);
		assertTrue(block.contains("\"digest\":\"" + digest + '"'),
				"a design with two flight configurations must keep the motor it was given: "
						+ block.substring(0, Math.min(200, block.length())));
	}

	/** The mount of the first motor part in the tree, which is the row the page would have opened. */
	private static String motorMountId(String tree) {
		java.util.regex.Matcher matcher = java.util.regex.Pattern
				.compile("\\{\"id\":\"([^\"]*)/motor\"").matcher(tree);
		assertTrue(matcher.find(), "the design must have a motor part");
		return matcher.group(1);
	}

	/** The digest of the first option of a motor list — what the page sends back when a row is chosen. */
	private static String firstDigest(String motorJson) {
		java.util.regex.Matcher matcher = java.util.regex.Pattern
				.compile("\"options\":\\[\\{\"digest\":\"([^\"]+)\"").matcher(motorJson);
		assertTrue(matcher.find(), "the list must offer options with a digest");
		return matcher.group(1);
	}

	/** The tree id of the first row of a given type, as the page would have found it. */
	private static String idOf(String tree, String type) {
		java.util.regex.Matcher matcher = java.util.regex.Pattern
				.compile("\\{\"id\":\"([^\"]*)\",\"name\":\"[^\"]*\",\"type\":\"" + type + "\"").matcher(tree);
		assertTrue(matcher.find(), "the design must have a " + type);
		return matcher.group(1);
	}

	/** How many components the tree holds, which is what adding or removing one of them changes. */
	private static int rows(String tree) {
		return tree.split("\\{\"id\":").length - 1;
	}
}
