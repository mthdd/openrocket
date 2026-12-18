package info.openrocket.webapi;

import info.openrocket.core.document.Simulation;
import info.openrocket.core.logging.Warning;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.simulation.FlightData;
import info.openrocket.core.simulation.FlightDataBranch;
import info.openrocket.core.simulation.FlightEvent;
import info.openrocket.core.simulation.SimulationOptions;
import info.openrocket.core.simulation.exception.SimulationException;

import java.util.ArrayList;
import java.util.List;

/**
 * The numbers of one simulated flight, taken from the flight computer of the core: the engine already
 * aggregates them in {@link FlightData#calculateInterestingValues()}, which is the same source the
 * desktop table reads.
 *
 * <p>The conditions are the ones a new simulation gets in the desktop application — the default
 * {@link SimulationOptions} of the core, which means a one-metre launch rod, the standard atmosphere
 * and the pink-noise wind model at the configured average wind. Only the random seed is pinned here, so
 * that two requests for an unchanged design answer with the same numbers: the wind and turbulence draws
 * are otherwise re-seeded from {@code System.nanoTime}.</p>
 *
 * @param apogeeM            highest altitude above the launch site, metres
 * @param timeToApogeeS      time from ignition to apogee, seconds
 * @param maxVelocityMs      highest total velocity, metres per second
 * @param flightTimeS        time from ignition to the last step the engine integrated, seconds; for a
 *                           design with no recovery device that is the apogee, because the core ends the
 *                           flight there rather than coasting the rocket back to the ground
 * @param maxAccelerationG   highest total acceleration, in multiples of standard gravity
 * @param recoveryDeployed   whether a recovery device deployed during the flight
 * @param branchCount        number of flight branches, more than one when the design stages
 * @param branchName         name of the branch the numbers describe; when the design stages, the core
 *                           keeps flying the parent branch — the sustainer — and gives the separated
 *                           stage its own, so the numbers are the rocket's own flight rather than the
 *                           highest or the longest of both, and this says whose flight it is
 * @param warnings           what the engine itself complained about, in its own words and its own
 *                           language; they usually explain why a flight is shorter or lower than the
 *                           design looks like it should be
 */
public record SimulationReport(double apogeeM, double timeToApogeeS, double maxVelocityMs, double flightTimeS,
		double maxAccelerationG, boolean recoveryDeployed, int branchCount, String branchName,
		List<String> warnings) {

	/** Standard gravity, the divisor the desktop acceleration column is displayed in. */
	private static final double STANDARD_GRAVITY = 9.80665;

	/**
	 * A throwaway simulation per request, as in the desktop: the session holds no simulation objects,
	 * so a parameter change cannot leave stale flight data behind.
	 *
	 * @throws SimulationException when the design cannot be flown, for example a motor with no thrust
	 */
	public static SimulationReport of(Rocket rocket) throws SimulationException {
		Simulation simulation = new Simulation(rocket);
		SimulationOptions options = simulation.getOptions();
		options.setRandomSeed(20241201);
		options.setRandomSeedFixed(true);
		simulation.simulate();

		FlightData data = simulation.getSimulatedData();
		FlightDataBranch branch = data.getBranch(0);
		List<String> warnings = new ArrayList<>();
		for (Warning warning : simulation.getSimulatedWarnings()) {
			warnings.add(warning.getMessageDescription());
		}
		return new SimulationReport(data.getMaxAltitude(), data.getTimeToApogee(), data.getMaxVelocity(),
				data.getFlightTime(), data.getMaxAcceleration() / STANDARD_GRAVITY,
				branch.getFirstEvent(FlightEvent.Type.RECOVERY_DEVICE_DEPLOYMENT) != null,
				data.getBranchCount(), branch.getName(), List.copyOf(warnings));
	}

	public String toJson() {
		List<String> escaped = new ArrayList<>(warnings.size());
		for (String warning : warnings) {
			escaped.add(Json.string(warning));
		}
		return "{"
				+ "\"apogeeM\":" + Json.number(apogeeM)
				+ ",\"timeToApogeeS\":" + Json.number(timeToApogeeS)
				+ ",\"maxVelocityMs\":" + Json.number(maxVelocityMs)
				+ ",\"flightTimeS\":" + Json.number(flightTimeS)
				+ ",\"maxAccelerationG\":" + Json.number(maxAccelerationG)
				+ ",\"recoveryDeployed\":" + Json.bool(recoveryDeployed)
				+ ",\"branches\":" + branchCount
				+ ",\"branchName\":" + Json.string(branchName)
				+ ",\"warnings\":[" + String.join(",", escaped) + "]"
				+ "}";
	}
}
