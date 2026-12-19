package info.openrocket.webapi;

import info.openrocket.core.document.Simulation;
import info.openrocket.core.motor.MotorConfiguration;
import info.openrocket.core.motor.ThrustCurveMotor;
import info.openrocket.core.rocketcomponent.AxialStage;
import info.openrocket.core.rocketcomponent.BodyTube;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.NoseCone;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.Transition;
import info.openrocket.core.rocketcomponent.TrapezoidFinSet;
import info.openrocket.core.rocketcomponent.FlightConfigurationId;
import info.openrocket.core.rocketcomponent.MassComponent;
import info.openrocket.core.simulation.FlightData;
import info.openrocket.core.startup.OpenRocketCore;
import info.openrocket.core.util.Coordinate;
import info.openrocket.core.util.CoordinateIF;

/**
 * Один расчётный сценарий для замера TeaVM: ракета собранная руками, без файла, без базы моторов
 * и без пресетов материалов, пролетает на том же движке, что и десктоп. цель одна — узнать,
 * переносится ли физика ядра в JS вообще и чего это стоит, а не заменить собой настоящий редактор.
 *
 * <p>Числа печатаются одной строкой и только конкатенацией: {@code System.out.printf} в перенесённой
 * версии ядра опирается на форматирование, которое TeaVM переносит отдельно от остального кода.</p>
 */
public final class TeaVMFlight {
	private TeaVMFlight() {
	}

	public static void main(String[] args) {
		long started = System.currentTimeMillis();
		try {
			// Ядро поднимает DI-инъектор лениво, а конфигурация полёта тянется к нему уже в статическом
			// инициализаторе, поэтому без этого шага ракета не создаётся вовсе.
			OpenRocketCore.initialize();
			long initialized = System.currentTimeMillis();
			Rocket rocket = new Rocket();
			AxialStage stage = new AxialStage();
			rocket.addChild(stage);

			NoseCone nose = new NoseCone();
			nose.setLength(0.06);
			nose.setBaseRadius(0.019);
			nose.setShapeType(Transition.Shape.OGIVE);
			stage.addChild(nose);

			BodyTube tube = new BodyTube();
			tube.setAxialOffset(0.06);
			tube.setLength(0.35);
			tube.setOuterRadius(0.019);
			tube.setInnerRadius(0.018);
			stage.addChild(tube);

			// Груз в носу вместо материалов: пресеты материалов ядро читает из ресурсов, а ресурсов
			// в перенесённой версии может и не быть — число должно зависеть только от арифметики.
			MassComponent ballast = new MassComponent();
			ballast.setComponentMass(0.025);
			ballast.setAxialOffset(0.01);
			tube.addChild(ballast);

			TrapezoidFinSet fins = new TrapezoidFinSet(3, 0.06, 0.03, 0.04, 0.025);
			fins.setAxialOffset(0.29);
			tube.addChild(fins);

			ThrustCurveMotor motor = new ThrustCurveMotor.Builder()
					.setDesignation("A8-3")
					.setDiameter(0.018)
					.setLength(0.07)
					.setInitialMass(0.0305)
					.setTimePoints(new double[] {0.0, 0.05, 0.4, 0.9})
					.setThrustPoints(new double[] {0.0, 60.0, 25.0, 0.0})
					.setCGPoints(new CoordinateIF[] {
							new Coordinate(0.004, 0, 0, 0.035),
							new Coordinate(0.004, 0, 0, 0.035),
							new Coordinate(0.004, 0, 0, 0.035),
							new Coordinate(0.006, 0, 0, 0.035)})
					.build();

			tube.setMotorMount(true);
			// Под идентификатором default ядро мотор не принимает: set() для DEFAULT молча выходит,
			// поэтому конфигурация полёта заводится собственная — ровно так же делает десктоп.
			FlightConfigurationId fcid = new FlightConfigurationId("tea");
			FlightConfiguration config = rocket.createFlightConfiguration(fcid);
			MotorConfiguration motorConfig = new MotorConfiguration(tube, fcid);
			motorConfig.setMotor(motor);
			tube.setMotorConfig(motorConfig, fcid);
			Simulation simulation = new Simulation(rocket);
			simulation.setFlightConfigurationId(fcid);
			config.update();

			simulation.getOptions().setLaunchRodLength(1.0);
			simulation.getOptions().setLaunchAltitude(0.0);
			simulation.simulate();
			FlightData data = simulation.getSimulatedData();
			System.out.println("DIAG initMs=" + (initialized - started)
					+ " massG=" + round(info.openrocket.core.masscalc.MassCalculator.calculateLaunch(config).getMass() * 1000, 1)
					+ " apogeeEventS=" + round(data.getBranch(0).getFirstEvent(
							info.openrocket.core.simulation.FlightEvent.Type.APOGEE).getTime(), 2)
					+ " warnings=" + simulation.getSimulatedWarnings().size());

			System.out.println("RESULT apogeeM=" + round(data.getMaxAltitude(), 2)
					+ " flightTimeS=" + round(data.getFlightTime(), 2)
					+ " timeToApogeeS=" + round(data.getTimeToApogee(), 2)
					+ " maxVelocityMs=" + round(data.getMaxVelocity(), 2)
					+ " maxAccelerationG=" + round(data.getMaxAcceleration() / 9.80665, 1)
					+ " branches=" + data.getBranchCount());
			System.out.println("elapsedMs=" + (System.currentTimeMillis() - started));
		} catch (Throwable thrown) {
			System.out.println("СТОП: " + thrown.getClass().getName() + ": " + thrown.getMessage());
			thrown.printStackTrace();
		}
	}

	private static double round(double value, int digits) {
		double factor = Math.pow(10, digits);
		return Math.round(value * factor) / factor;
	}
}
