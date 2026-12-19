package info.openrocket.webapi;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import info.openrocket.core.startup.OpenRocketCore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * What the mesh endpoint puts on the wire. The body is the largest thing this server sends — up to three
 * megabytes for the heaviest sample — and coordinates are already 32-bit, so the only room left is
 * packing, which a client has to ask for.
 */
class MeshServerTest {

	private static Path sample;

	@BeforeAll
	static void requireSample() {
		OpenRocketCore.initialize();
		String path = System.getProperty("openrocket.sampleFile");
		sample = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(sample != null && Files.isReadable(sample), "sample design not present: " + path);
	}

	/** The packing must be reversible: a client that unpacks the body must get the mesh it would have got. */
	@Test
	void aPackedMeshOpensBackIntoTheBodyItWas() throws Exception {
		DesignSession session = new DesignSession();
		session.open(sample);
		byte[] raw = MeshServer.bodyBytes(session.mesh());
		assertEquals("ORM1", new String(raw, 0, 4, StandardCharsets.US_ASCII), "the body starts with its marker");

		byte[] packed = MeshServer.gzip(raw);
		assertTrue(packed.length * 2 < raw.length,
				"the pack is worth its CPU: " + packed.length + " of " + raw.length + " bytes");
		assertArrayEquals(raw, unpack(packed), "unpacking gives back the body byte for byte");
	}

	/** Only a client that said gzip may get it — a probe that reads the socket raw would not know what to do. */
	@Test
	void onlyAClientThatAskedForGzipIsAnsweredWithIt() {
		assertTrue(MeshServer.acceptsGzip("gzip, deflate, br"), "the browser's own header asks for it");
		assertTrue(MeshServer.acceptsGzip("GZIP"), "and the name is read case insensitively");
		assertFalse(MeshServer.acceptsGzip("deflate"), "a client that takes only deflate gets raw bytes");
		assertFalse(MeshServer.acceptsGzip(null), "a client that named nothing gets raw bytes");
	}

	private static byte[] unpack(byte[] packed) throws Exception {
		try (GZIPInputStream zip = new GZIPInputStream(new ByteArrayInputStream(packed))) {
			ByteArrayOutputStream raw = new ByteArrayOutputStream();
			zip.transferTo(raw);
			return raw.toByteArray();
		}
	}
}
