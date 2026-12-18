package info.openrocket.webapi;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.file.GeneralRocketLoader;
import info.openrocket.core.startup.OpenRocketCore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MeshReportTest {

	@Test
	void sampleDesignProducesMeshWithoutOpenGL() throws Exception {
		OpenRocketCore.initialize();

		String path = System.getProperty("openrocket.sampleFile");
		Assumptions.assumeTrue(path != null && Files.exists(Path.of(path)), "sample design not present: " + path);

		OpenRocketDocument document = new GeneralRocketLoader(new File(path)).load();
		MeshReport.Summary summary = MeshReport.summarize(document.getRocket());
		System.out.println("web-api mesh report: " + summary);

		assertTrue(summary.componentInstances() > 0, "expected renderable component instances");
		assertTrue(summary.triangles() > 0, "expected triangles in the mesh snapshot");
	}
}
