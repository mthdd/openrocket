package info.openrocket.webapi;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.document.Simulation;
import info.openrocket.core.l10n.Translator;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.simulation.FlightData;
import info.openrocket.core.startup.Application;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToDoubleFunction;

/**
 * The simulations table of the desktop — {@code SimulationPanel.SimulationTableModel} — for a design
 * that is being flown rather than only looked at: one row per simulation the design carries, with that
 * simulation's own flight numbers in the columns.
 *
 * <p>A design can hold several simulations, and that is the point of the table: two rows are two sets
 * of launch conditions flown over the same airframe, which is how a person compares a lighter tube or
 * a longer delay without editing the one flight they already had. It is also why a row shows the
 * numbers of the simulation it belongs to rather than those of the last flight the page asked for.</p>
 *
 * <p>Nothing here flies a design. A row reports what its simulation holds, which for a design opened
 * from a file means the numbers the file stored — they came from whatever core and whatever machine
 * saved it — until the row is flown here.</p>
 */
final class SimulationTable {

	/** Standard gravity, the divisor acceleration is printed in — the same one the flight numbers use. */
	private static final double STANDARD_GRAVITY = 9.80665;

	/**
	 * One numeric column: the header word of the desktop table, the unit this page prints next to it,
	 * and the number the core aggregates for a flight.
	 */
	private record Column(String labelKey, String unit, ToDoubleFunction<FlightData> getter) {
	}

	/** The columns of the desktop table, in its order, with its own words for them. */
	private static final List<Column> COLUMNS = List.of(
			new Column("simpanel.col.Velocityoffrod", "м/с", FlightData::getLaunchRodVelocity),
			new Column("simpanel.col.Apogee", "м", FlightData::getMaxAltitude),
			new Column("simpanel.col.Velocityatdeploy", "м/с", FlightData::getDeploymentVelocity),
			new Column("simpanel.col.OptimumCoastTime", "с", FlightData::getOptimumDelay),
			new Column("simpanel.col.Maxvelocity", "м/с", FlightData::getMaxVelocity),
			new Column("simpanel.col.Maxacceleration", "g",
					data -> data.getMaxAcceleration() / STANDARD_GRAVITY),
			new Column("simpanel.col.Timetoapogee", "с", FlightData::getTimeToApogee),
			new Column("simpanel.col.Flighttime", "с", FlightData::getFlightTime),
			new Column("simpanel.col.Groundhitvelocity", "м/с", FlightData::getGroundHitVelocity));

	private SimulationTable() {
	}

	/**
	 * The whole table as JSON: the headers, one row per simulation, and which row the page is looking at.
	 *
	 * @param selected the simulation the page selected, or {@code null} for none
	 */
	static String json(OpenRocketDocument document, Simulation selected) {
		List<Simulation> simulations = document.getSimulations();
		List<String> rows = new ArrayList<>(simulations.size());
		for (int index = 0; index < simulations.size(); index++) {
			rows.add(row(document.getRocket(), index, simulations.get(index), simulations.get(index) == selected));
		}

		List<String> headers = new ArrayList<>(COLUMNS.size());
		for (Column column : COLUMNS) {
			headers.add("[" + Json.string(label(column.labelKey())) + "," + Json.string(column.unit()) + "]");
		}

		return "{\"selected\":" + (selected == null ? "null" : document.getSimulationIndex(selected))
				+ ",\"labels\":{\"status\":" + Json.string(label("simpanel.col.Status"))
				+ ",\"warnings\":" + Json.string(label("simpanel.col.Warnings"))
				+ ",\"name\":" + Json.string(label("simpanel.col.Name"))
				+ ",\"configuration\":" + Json.string(label("simpanel.col.Configuration"))
				+ ",\"stepper\":" + Json.string(label("simpanel.col.SimStepper")) + "}"
				+ ",\"columns\":[" + String.join(",", headers) + "]"
				+ ",\"rows\":[" + String.join(",", rows) + "]}";
	}

	/**
	 * One row. The name and the status are what identifies a simulation to a person, the warnings say
	 * why its numbers may not mean what they look like, and the numbers are its own flight data —
	 * absent when it has never been flown, which is said rather than drawn as a row of dashes.
	 */
	private static String row(Rocket rocket, int index, Simulation simulation, boolean selected) {
		FlightData data = simulation.getSimulatedData();
		var warnings = simulation.getSimulatedWarnings();

		List<String> numbers = new ArrayList<>(COLUMNS.size());
		for (Column column : COLUMNS) {
			numbers.add(data == null ? "null" : Json.number(column.getter().applyAsDouble(data)));
		}

		return "{\"index\":" + index
				+ ",\"name\":" + Json.string(simulation.getName())
				+ ",\"status\":" + Json.string(simulation.getStatus().toString())
				+ ",\"statusKey\":" + Json.string(simulation.getStatus().name())
				+ ",\"warnings\":" + (warnings == null ? 0 : warnings.size())
				+ ",\"configuration\":" + Json.string(configurationName(rocket, simulation))
				+ ",\"stepper\":" + Json.string(simulation.getOptions().getSimulationStepperMethodChoice()
				.getShortName())
				+ ",\"hasData\":" + Json.bool(data != null)
				+ ",\"selected\":" + Json.bool(selected)
				+ ",\"numbers\":[" + String.join(",", numbers) + "]}";
	}

	/**
	 * The configuration a simulation flies, in the words the design uses for it. The core's own
	 * description is available only after a run, so the name is taken from the configuration itself and
	 * the identifier answers for a simulation whose configuration the design no longer carries.
	 */
	private static String configurationName(Rocket rocket, Simulation simulation) {
		for (FlightConfiguration configuration : rocket.getFlightConfigurations()) {
			if (configuration.getFlightConfigurationID().equals(simulation.getId())) {
				return configuration.getName();
			}
		}
		return simulation.getId().toString();
	}

	/** The core's own wording for a header of the desktop table. */
	private static String label(String key) {
		Translator translator = Application.getTranslator();
		return translator.get(key).replace('\n', ' ');
	}
}
