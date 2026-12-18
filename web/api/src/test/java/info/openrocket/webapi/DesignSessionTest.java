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

	@Test
	void twoLoadsOfOneFileProduceTheSameBytes() throws Exception {
		DesignSession first = new DesignSession();
		first.open(sample);
		DesignSession second = new DesignSession();
		second.open(sample);

		MeshBuffers a = first.mesh();
		MeshBuffers b = second.mesh();
		assertTrue(Arrays.equals(a.positions(), b.positions()), "triangle order must not depend on the load");
		assertTrue(Arrays.equals(a.indices(), b.indices()), "index order must not depend on the load");
	}
}
