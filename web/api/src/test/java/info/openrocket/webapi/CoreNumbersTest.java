package info.openrocket.webapi;

import info.openrocket.core.aerodynamics.BarrowmanCalculator;
import info.openrocket.core.aerodynamics.FlightConditions;
import info.openrocket.core.file.GeneralRocketLoader;
import info.openrocket.core.logging.WarningSet;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.startup.OpenRocketCore;
import info.openrocket.core.util.CoordinateIF;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the numbers the web reports to the numbers of this core for one real design, and records how
 * they compare with a released OpenRocket.
 *
 * <p>The reference design is the archive the web adapter itself wrote, re-opened here. The expected
 * values were measured with the core of this tree on 2026-12-18; they guard against the adapter
 * quietly asking the wrong thing of the core — the wrong flight configuration, or an empty one — which
 * moves mass and centre of gravity by a lot.</p>
 *
 * <p>The released OpenRocket 24.12 installed on the development machine shows the same design with the
 * same mass (8.3065 kg) and the same centre of gravity (2.0827 m) but a centre of pressure 79 mm
 * further forward, 1.9506 m instead of 2.0296 m. That is the core's aerodynamics having moved since
 * the release — the fin centre-of-pressure and fin-body interference work in
 * {@code git log release-24.12..HEAD -- core/.../aerodynamics} — not the adapter disagreeing with the
 * core it is built on. See web/docs/technical-research.md, section 16.</p>
 */
class CoreNumbersTest {

	private static Path reference;

	@BeforeAll
	static void requireReference() {
		OpenRocketCore.initialize();
		String path = System.getProperty("openrocket.desktopReferenceFile");
		reference = path == null ? null : Path.of(path);
		Assumptions.assumeTrue(reference != null && Files.isReadable(reference),
				"design saved by the web adapter not present: " + path);
	}

	@Test
	void numbersAreTheOnesThisCoreGives() throws Exception {
		DesignSession session = new DesignSession();
		session.open(reference);
		ModelStats stats = session.stats();

		System.out.printf("web reports mass %.4f kg, CG %.4f m, CP %.4f m, %.2f cal%n",
				stats.massKg(), stats.cgX(), stats.cpX(), stats.stabilityMarginCalibers());

		assertEquals(8.3065, stats.massKg(), 2e-3, "launch mass");
		assertEquals(2.0827, stats.cgX(), 5e-3, "centre of gravity");
		assertEquals(2.0296, stats.cpX(), 5e-3, "worst-case centre of pressure");
		assertEquals(-0.48, stats.stabilityMarginCalibers(), 0.05, "stability margin in calibers");
	}

	/**
	 * The worst case over the roll angle may only ever be forward of the value at roll angle zero, and
	 * for a design whose fin set is symmetric the two coincide — which is the case here, so the
	 * worst-case request costs its evaluations and buys nothing on this design.
	 */
	@Test
	void worstCaseCpNeverSitsAftOfTheRollAngleZeroValue() throws Exception {
		DesignSession session = new DesignSession();
		session.open(reference);
		double worst = session.stats().cpX();

		Rocket rocket = new GeneralRocketLoader(reference.toFile()).load().getRocket();
		FlightConfiguration config = rocket.getSelectedConfiguration();
		CoordinateIF atRollZero = new BarrowmanCalculator().getCP(config, new FlightConditions(config),
				new WarningSet());

		System.out.printf("centre of pressure at roll angle zero %.4f m, worst over roll %.4f m%n",
				atRollZero.getX(), worst);
		assertTrue(atRollZero.getX() >= worst - 1e-9,
				"the worst case must not sit further aft than the value at roll angle zero");
	}
}
