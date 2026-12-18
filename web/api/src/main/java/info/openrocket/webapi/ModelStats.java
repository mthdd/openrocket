package info.openrocket.webapi;

import info.openrocket.core.aerodynamics.BarrowmanCalculator;
import info.openrocket.core.aerodynamics.FlightConditions;
import info.openrocket.core.logging.WarningSet;
import info.openrocket.core.masscalc.MassCalculator;
import info.openrocket.core.masscalc.RigidBody;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.unit.CaliberUnit;
import info.openrocket.core.util.CoordinateIF;

/**
 * Static numbers of a design, assembled the way the desktop statistics panel does it: launch mass and
 * centre of gravity from {@link MassCalculator}, centre of pressure from the Barrowman calculator at
 * the conditions stored in the configuration, and the stability margin as the distance between them.
 * The core has no single class that returns all three (see web/docs/technical-research.md, section 2.3).
 *
 * @param massKg       total launch mass including the motor
 * @param cgX          centre of gravity along the rocket axis, metres from the nose, positive aft
 * @param cpX          centre of pressure along the same axis, metres from the nose
 * @param caliberM     body diameter used as the stability reference, metres
 * @param stabilityMarginM cpX minus cgX; positive means the centre of pressure is behind the CG
 */
public record ModelStats(double massKg, double cgX, double cpX, double caliberM, double stabilityMarginM) {

	/**
	 * A new calculator per request: the calculator caches per configuration, and sharing one instance
	 * between the server's threads would make that cache a data race.
	 */
	public static ModelStats of(Rocket rocket) {
		FlightConfiguration config = rocket.getSelectedConfiguration();
		RigidBody launch = MassCalculator.calculateLaunch(config);
		CoordinateIF cg = launch.getCM();
		CoordinateIF cp = new BarrowmanCalculator().getCP(config, new FlightConditions(config), new WarningSet());

		return new ModelStats(launch.getMass(), cg.getX(), cp.getX(), CaliberUnit.calculateCaliber(rocket),
				cp.getX() - cg.getX());
	}

	public double stabilityMarginCalibers() {
		return stabilityMarginM / caliberM;
	}

	/** A rocket is stable when the centre of pressure sits behind the centre of gravity. */
	public boolean isStable() {
		return stabilityMarginM > 0;
	}

	public String toJson() {
		return "{"
				+ "\"massKg\":" + Json.number(massKg)
				+ ",\"cgX\":" + Json.number(cgX)
				+ ",\"cpX\":" + Json.number(cpX)
				+ ",\"caliberM\":" + Json.number(caliberM)
				+ ",\"stabilityMarginM\":" + Json.number(stabilityMarginM)
				+ ",\"stabilityMarginCalibers\":" + Json.number(stabilityMarginCalibers())
				+ ",\"stable\":" + Json.bool(isStable())
				+ "}";
	}
}
