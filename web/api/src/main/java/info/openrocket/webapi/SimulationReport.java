package info.openrocket.webapi;

import info.openrocket.core.document.Simulation;
import info.openrocket.core.logging.Warning;
import info.openrocket.core.motor.MotorConfiguration;
import info.openrocket.core.models.wind.MultiLevelPinkNoiseWindModel;
import info.openrocket.core.models.wind.PinkNoiseWindModel;
import info.openrocket.core.models.wind.WindModelType;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.simulation.FlightData;
import info.openrocket.core.simulation.FlightDataBranch;
import info.openrocket.core.simulation.FlightDataType;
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
 * <p>Which conditions a flight was flown under is part of the answer, not an afterthought: the numbers
 * mean nothing to a reader who cannot see that the wind was zero and the launch site was at sea level.
 * {@link DesignSession} owns the {@link SimulationOptions} object between requests, so a value the page
 * changes survives the parameter edits that follow it, and every answer reports the values that were in
 * force for it.</p>
 *
 * @param apogeeM              highest altitude above the launch site, metres
 * @param timeToApogeeS        time from ignition to apogee, seconds
 * @param maxVelocityMs        highest total velocity, metres per second
 * @param flightTimeS          time from ignition to the last step the engine integrated, seconds; for a
 *                             design with no recovery device that is the apogee, because the core ends
 *                             the flight there rather than coasting the rocket back to the ground
 * @param maxAccelerationG     highest total acceleration, in multiples of standard gravity
 * @param groundHitVelocityMs  velocity at ground impact, metres per second; {@code NaN} when the flight
 *                             never reached the ground
 * @param optimumDelayS        ejection delay after burnout that yields the highest apogee, seconds;
 *                             {@code NaN} when the design has nothing to deploy
 * @param recoveryDeployed     whether a recovery device deployed during the flight
 * @param branchCount          number of flight branches, more than one when the design stages
 * @param branchName           name of the branch the numbers describe; when the design stages, the core
 *                             keeps flying the parent branch — the sustainer — and gives the separated
 *                             stage its own, so the numbers are the rocket's own flight rather than the
 *                             highest or the longest of both, and this says whose flight it is
 * @param configuration        flight configuration the flight was flown in, as the design names it
 * @param configurations       every flight configuration the design offers, so a page can offer the
 *                             choice the desktop shows in its own selector
 * @param conditions           launch conditions in force for this answer
 * @param motors               motors of that configuration, so a flight can be attributed to them
 * @param series               the trajectory itself, sampled from the same branch: time, altitude, total
 *                             velocity and distance from the pad along the wind axis, for a page to draw
 *                             the curve the desktop plots and a model to fly along it
 * @param otherBranches        the sampled trajectory of every other branch of the same flight, each
 *                             named, because a staging design leaves the reader with a second question —
 *                             where the separated stage went
 * @param moments              the events the engine recorded on that branch, each with the time it says
 *                             it happened, which is what puts names on the bends of the curve
 * @param warnings             what the engine itself complained about, in its own words and its own
 *                             language; they usually explain why a flight is shorter or lower than the
 *                             design looks like it should be
 */
public record SimulationReport(double apogeeM, double timeToApogeeS, double maxVelocityMs, double flightTimeS,
		double maxAccelerationG, double groundHitVelocityMs, double optimumDelayS, boolean recoveryDeployed,
		int branchCount, String branchName, String configuration, List<ConfigurationOption> configurations,
		Conditions conditions, List<MotorUsage> motors, List<Sample> series, List<Trajectory> otherBranches,
		List<FlightMoment> moments, List<String> warnings) {

	/** Standard gravity, the divisor the desktop acceleration column is displayed in. */
	private static final double STANDARD_GRAVITY = 9.80665;

	/**
	 * Ceiling on the sampled curve. The engine integrates every 0,05 s, so a minute of flight is over a
	 * thousand steps, which is more line than a browser can draw at this size and more JSON than the
	 * answer should carry on every slider move.
	 */
	private static final int SERIES_POINTS = 200;

	/**
	 * The launch conditions of one answer. Only the fields the page can edit are reported; the rest of
	 * {@link SimulationOptions} stays at the value the core gives a new simulation in the desktop
	 * application, which is what makes these numbers comparable with it.
	 */
	public record Conditions(double launchRodLengthM, double launchAltitudeM, double windAverageMs,
			double windDeviationMs, double turbulenceIntensity, boolean launchIntoWind,
			boolean standardAtmosphere, String windModel, int windLevels, double windTopM) {
	}

	/**
	 * One motor of the configuration that flew.
	 *
	 * @param stage          stage the mount belongs to, which is what separates two mounts of the same
	 *                       name on a staging design
	 * @param mount          name of the mount carrying the motor
	 * @param designation    motor as its database entry is named
	 * @param ignitionDelayS delay before ignition, seconds, measured from the event named by
	 *                       {@code ignitionEvent}
	 * @param ignitionEvent  what ignites it — the core's own name for the event
	 */
	public record MotorUsage(String stage, String mount, String designation, double ignitionDelayS,
			String ignitionEvent) {
	}

	/**
	 * One flight configuration of the design.
	 *
	 * @param key   the identifier to send back to select this configuration; an opaque key of the
	 *              design, not a name a person would type
	 * @param label what the core calls it, which for the default configuration is the one-line motor
	 *              description rather than a name
	 */
	public record ConfigurationOption(String key, String label) {
	}

	/**
	 * One point of the sampled trajectory.
	 *
	 * @param timeS      seconds since ignition
	 * @param altitudeM  altitude above the launch site, metres
	 * @param velocityMs total velocity, metres per second
	 * @param xM         distance from the launch pad along the wind axis, metres; the core leaves it at
	 *                   zero when a branch did not record a horizontal position
	 */
	public record Sample(double timeS, double altitudeM, double velocityMs, double xM) {
	}

	/**
	 * One event of the flight, timed by the engine itself.
	 *
	 * @param type  the core's own name for the event, so the page labels it with the vocabulary the
	 *              desktop uses instead of inventing a second one
	 * @param timeS seconds after ignition
	 */
	public record FlightMoment(String type, double timeS) {
	}

	/**
	 * The sampled trajectory of a branch other than the one the numbers describe.
	 *
	 * @param name   what the core calls the branch, which on a staging design is the stage that separated
	 * @param series time, altitude and total velocity, sampled as {@link #seriesOf} samples them
	 */
	public record Trajectory(String name, List<Sample> series) {
	}

	/**
	 * Flies the simulation the session selected and reports what it left behind. The simulation keeps
	 * its own data afterwards, which is what the simulations table reads: a row of that table shows the
	 * numbers of the flight it belongs to, not those of the last request the page made.
	 *
	 * @param simulation the design's simulation to fly, conditions and configuration included
	 * @throws SimulationException when the design cannot be flown, for example a motor with no thrust
	 */
	public static SimulationReport of(Simulation simulation) throws SimulationException {
		// The seed is fixed because SimulationOptions builds its wind model on a fresh Random, so without
		// this two requests over one design would answer with two different flights.
		SimulationOptions flown = simulation.getOptions();
		flown.setRandomSeed(20241201);
		flown.setRandomSeedFixed(true);
		simulation.simulate();

		FlightData data = simulation.getSimulatedData();
		FlightDataBranch branch = data.getBranch(0);
		SimulationOptions used = simulation.getSimulatedConditions();

		List<String> warnings = new ArrayList<>();
		for (Warning warning : simulation.getSimulatedWarnings()) {
			warnings.add(warning.getMessageDescription());
		}
		return new SimulationReport(data.getMaxAltitude(), data.getTimeToApogee(), data.getMaxVelocity(),
				data.getFlightTime(), data.getMaxAcceleration() / STANDARD_GRAVITY, data.getGroundHitVelocity(),
				data.getOptimumDelay(),
				branch.getFirstEvent(FlightEvent.Type.RECOVERY_DEVICE_DEPLOYMENT) != null,
				data.getBranchCount(), branch.getName(), simulation.getFlightConfigurationId().toString(),
				configurationsOf(simulation.getRocket()),
				// Геттеры скорости ядра помечены устаревшими и попутно переключают модель ветра на среднюю,
				// поэтому тип снимается до них: иначе отчёт о полёте по таблице высот сам бы её и сбросил.
				conditionsOf(used),
				motorsOf(simulation.getActiveConfiguration()), seriesOf(branch), otherBranchesOf(data),
				momentsOf(branch), List.copyOf(warnings));
	}

	/**
	 * The conditions of the answer, read so that reporting them does not change them: the average numbers
	 * come from the average model itself, which stays in the options even while a wind table is in force.
	 */
	private static Conditions conditionsOf(SimulationOptions used) {
		boolean byLevels = used.getWindModelType() == WindModelType.MULTI_LEVEL;
		PinkNoiseWindModel average = used.getAverageWindModel();
		List<MultiLevelPinkNoiseWindModel.LevelWindModel> levels = used.getMultiLevelWindModel().getLevels();
		return new Conditions(used.getLaunchRodLength(), used.getLaunchAltitude(), average.getAverage(),
				average.getStandardDeviation(), average.getTurbulenceIntensity(), used.getLaunchIntoWind(),
				used.isISAAtmosphere(), byLevels ? "multi" : "average",
				byLevels ? levels.size() : 0,
				byLevels && !levels.isEmpty() ? levels.get(levels.size() - 1).getAltitude() : 0);
	}

	/** The sampled trajectory of every branch after the first, which is the one the numbers describe. */
	private static List<Trajectory> otherBranchesOf(FlightData data) {
		List<Trajectory> others = new ArrayList<>(data.getBranchCount() - 1);
		for (int index = 1; index < data.getBranchCount(); index++) {
			FlightDataBranch branch = data.getBranch(index);
			others.add(new Trajectory(branch.getName(), seriesOf(branch)));
		}
		return List.copyOf(others);
	}

	/**
	 * The trajectory of one branch, thinned to {@link #SERIES_POINTS} evenly spaced steps with the final
	 * step always kept — it is where the engine stopped, and on a design with no recovery device that is
	 * the whole story of the flight.
	 */
	private static List<Sample> seriesOf(FlightDataBranch branch) {
		List<Double> times = branch.getView(FlightDataType.TYPE_TIME);
		List<Double> altitudes = branch.getView(FlightDataType.TYPE_ALTITUDE);
		List<Double> velocities = branch.getView(FlightDataType.TYPE_VELOCITY_TOTAL);
		if (times == null || altitudes == null || velocities == null) {
			return List.of();
		}
		// A branch that did not record a horizontal position flies straight up in the browser rather than
		// losing its whole curve: the altitude it did record is still the flight.
		List<Double> positions = branch.getView(FlightDataType.TYPE_POSITION_X);
		int step = Math.max(1, (int) Math.ceil(times.size() / (double) SERIES_POINTS));

		List<Sample> samples = new ArrayList<>(times.size() / step + 1);
		for (int index = 0; index < times.size(); index += step) {
			samples.add(new Sample(times.get(index), altitudes.get(index), velocities.get(index),
					downrange(positions, index)));
		}
		int last = times.size() - 1;
		if (last >= 0 && last % step != 0) {
			samples.add(new Sample(times.get(last), altitudes.get(last), velocities.get(last),
					downrange(positions, last)));
		}
		return List.copyOf(samples);
	}

	/** The horizontal position of one step, or zero when the branch carries no horizontal position. */
	private static double downrange(List<Double> positions, int index) {
		return positions != null && index < positions.size() ? positions.get(index) : 0;
	}

	/** The events the engine recorded on one branch, in the order it recorded them. */
	private static List<FlightMoment> momentsOf(FlightDataBranch branch) {
		List<FlightMoment> moments = new ArrayList<>();
		for (FlightEvent event : branch.getEvents()) {
			moments.add(new FlightMoment(event.getType().name(), event.getTime()));
		}
		return List.copyOf(moments);
	}

	/** Every flight configuration the design carries, in the order the design stores them. */
	private static List<ConfigurationOption> configurationsOf(Rocket rocket) {
		List<ConfigurationOption> options = new ArrayList<>();
		for (FlightConfiguration configuration : rocket.getFlightConfigurations()) {
			options.add(new ConfigurationOption(configuration.getFlightConfigurationID().toString(),
					configuration.getName()));
		}
		return List.copyOf(options);
	}

	/** The motors of one configuration, skipping mounts that carry no motor in it. */
	private static List<MotorUsage> motorsOf(FlightConfiguration configuration) {
		List<MotorUsage> motors = new ArrayList<>();
		for (MotorConfiguration motor : configuration.getAllMotors()) {
			if (motor.getMotor() == null) {
				continue;
			}
			// MotorMount is an interface that promises only "a mount"; in the tree every one of them is a
			// component, and a component is the only thing that carries a name.
			RocketComponent mount = (RocketComponent) motor.getMount();
			motors.add(new MotorUsage(mount.getStage().getName(), mount.getName(),
					motor.getMotor().getDesignation(), motor.getIgnitionDelay(),
					motor.getIgnitionEvent().toString()));
		}
		return List.copyOf(motors);
	}

	/** The sampled curve as JSON arrays, shared by the branch the numbers describe and the others. */
	private static List<String> curveJson(List<Sample> samples) {
		List<String> rows = new ArrayList<>(samples.size());
		for (Sample sample : samples) {
			rows.add("[" + Json.number(sample.timeS()) + "," + Json.number(sample.altitudeM())
					+ "," + Json.number(sample.velocityMs()) + "," + Json.number(sample.xM()) + "]");
		}
		return rows;
	}

	public String toJson() {
		List<String> escaped = new ArrayList<>(warnings.size());
		for (String warning : warnings) {
			escaped.add(Json.string(warning));
		}
		List<String> motorRows = new ArrayList<>(motors.size());
		for (MotorUsage motor : motors) {
			motorRows.add("{\"stage\":" + Json.string(motor.stage())
					+ ",\"mount\":" + Json.string(motor.mount())
					+ ",\"designation\":" + Json.string(motor.designation())
					+ ",\"ignitionDelayS\":" + Json.number(motor.ignitionDelayS())
					+ ",\"ignitionEvent\":" + Json.string(motor.ignitionEvent()) + "}");
		}
		List<String> configRows = new ArrayList<>(configurations.size());
		for (ConfigurationOption option : configurations) {
			configRows.add("{\"key\":" + Json.string(option.key())
					+ ",\"label\":" + Json.string(option.label()) + "}");
		}
		List<String> curve = curveJson(series);
		List<String> branchRows = new ArrayList<>(otherBranches.size());
		for (Trajectory trajectory : otherBranches) {
			branchRows.add("[" + Json.string(trajectory.name()) + ",["
					+ String.join(",", curveJson(trajectory.series())) + "]]");
		}
		List<String> momentRows = new ArrayList<>(moments.size());
		for (FlightMoment moment : moments) {
			momentRows.add("[" + Json.string(moment.type()) + "," + Json.number(moment.timeS()) + "]");
		}
		return "{"
				+ "\"apogeeM\":" + Json.number(apogeeM)
				+ ",\"timeToApogeeS\":" + Json.number(timeToApogeeS)
				+ ",\"maxVelocityMs\":" + Json.number(maxVelocityMs)
				+ ",\"flightTimeS\":" + Json.number(flightTimeS)
				+ ",\"maxAccelerationG\":" + Json.number(maxAccelerationG)
				+ ",\"groundHitVelocityMs\":" + Json.number(groundHitVelocityMs)
				+ ",\"optimumDelayS\":" + Json.number(optimumDelayS)
				+ ",\"recoveryDeployed\":" + Json.bool(recoveryDeployed)
				+ ",\"branches\":" + branchCount
				+ ",\"branchName\":" + Json.string(branchName)
				+ ",\"configuration\":" + Json.string(configuration)
				+ ",\"configurations\":[" + String.join(",", configRows) + "]"
				+ ",\"conditions\":{\"launchRodLengthM\":" + Json.number(conditions.launchRodLengthM())
				+ ",\"launchAltitudeM\":" + Json.number(conditions.launchAltitudeM())
				+ ",\"windAverageMs\":" + Json.number(conditions.windAverageMs())
				+ ",\"windDeviationMs\":" + Json.number(conditions.windDeviationMs())
				+ ",\"turbulenceIntensity\":" + Json.number(conditions.turbulenceIntensity())
				+ ",\"launchIntoWind\":" + Json.bool(conditions.launchIntoWind())
				+ ",\"standardAtmosphere\":" + Json.bool(conditions.standardAtmosphere())
				// Какая модель ветра в самом деле считала полёт: «average» значит «строки чисел выше»,
				// «multi» — что работала таблица высот, и её последние строка и потолок видны здесь же.
				+ ",\"windModel\":" + Json.string(conditions.windModel())
				+ ",\"windLevels\":" + conditions.windLevels()
				+ ",\"windTopM\":" + Json.number(conditions.windTopM()) + "}"
				+ ",\"motors\":[" + String.join(",", motorRows) + "]"
				+ ",\"series\":[" + String.join(",", curve) + "]"
				+ ",\"otherBranches\":[" + String.join(",", branchRows) + "]"
				+ ",\"moments\":[" + String.join(",", momentRows) + "]"
				+ ",\"warnings\":[" + String.join(",", escaped) + "]"
				+ "}";
	}
}
