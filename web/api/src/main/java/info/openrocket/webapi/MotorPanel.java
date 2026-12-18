package info.openrocket.webapi;

import info.openrocket.core.database.motor.ThrustCurveMotorSet;
import info.openrocket.core.database.motor.ThrustCurveMotorSetDatabase;
import info.openrocket.core.motor.Motor;
import info.openrocket.core.motor.MotorConfiguration;
import info.openrocket.core.motor.ThrustCurveMotor;
import info.openrocket.core.rocketcomponent.ComponentChangeEvent;
import info.openrocket.core.rocketcomponent.FlightConfigurationId;
import info.openrocket.core.rocketcomponent.MotorMount;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.startup.Application;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Моторный блок панели выбранного компонента: что стоит в монтe сейчас и что можно поставить из базы
 * тяговых кривых.
 *
 * <p>База читается та же, что и у настолки ({@link Application#getThrustCurveMotorSetDatabase()}), а не
 * её копия: список и поиск должны отвечать ровно теми же моторами, что покажет файл, сохранённый в
 * настолке. Строка списка — это мотор <em>с задержкой</em>, как в таблице настолки: один и тот же
 * корпус («Estes C6») в базе лежит несколькими вариантами, различающимися только задержкой, и без неё
 * две строки списка были бы неразличимы, а назначение выбрало бы первую попавшуюся. Мотор при
 * назначении именуется ещё и digest'ом — он у варианта единственный, и обозначение его не заменяет.</p>
 */
final class MotorPanel {

	/** Сколько моторов отдавать на страницу: дальше списка всё равно никто не смотрит. */
	private static final int PAGE = 60;

	/** Задержка, которую человек не выбрал: тогда конфигурация сохраняет свою. */
	private static final double NO_DELAY = -1.0;

	private MotorPanel() {
	}

	/**
	 * Ответ для выбранного компонента.
	 *
	 * @param search подстрока по производителю, обозначению и общему имени; пустая строка — все влезающие
	 *               моторы, {@code null} — не отдавать список вовсе, только то, что стоит сейчас. Отчёт о
	 *               компоненте вызывается именно так: список нужен одному ряду панели, а не каждому
	 *               изменению в любом поле.
	 * @return {@code {"name":…,"mount":…,"diameterMM":…,"configuration":…,"current":…,"total":…,
	 *         "fitting":…,"options":[…],"search":"…"}}; {@code "mount":false} и пустой список, если
	 *         компонент монт не держит
	 */
	static String json(RocketComponent component, FlightConfigurationId configuration, String search) {
		StringBuilder answer = new StringBuilder(4096);
		answer.append("{\"name\":").append(Json.string(component.getName()));
		answer.append(",\"mount\":").append(Json.bool(isMount(component)));
		if (!(component instanceof MotorMount mount)) {
			answer.append(",\"diameterMM\":null,\"current\":null,\"total\":0,\"fitting\":0,\"options\":[],")
					.append("\"search\":\"\"}");
			return answer.toString();
		}
		double mountDiameter = mount.getMotorMountDiameter();
		answer.append(",\"diameterMM\":").append(Json.number(mountDiameter * 1000.0));
		answer.append(",\"configuration\":")
				.append(Json.string(configuration == null ? "" : configuration.toShortKey()));
		answer.append(",\"current\":");
		appendValue(answer, currentMotor(mount, configuration));

		List<Option> found = options(mountDiameter, search == null ? "" : search.trim());
		int fitting = 0;
		for (Option option : found) {
			if (fits(option.motor(), mountDiameter)) {
				fitting++;
			}
		}
		answer.append(",\"total\":").append(found.size());
		answer.append(",\"fitting\":").append(fitting);
		answer.append(",\"options\":[");
		if (search != null) {
			for (int i = 0; i < Math.min(PAGE, found.size()); i++) {
				if (i > 0) {
					answer.append(',');
				}
				Option option = found.get(i);
				answer.append(motorJson(option.motor(), fits(option.motor(), mountDiameter), option.delay()));
			}
		}
		answer.append("],\"search\":").append(Json.string(search == null ? "" : search));
		answer.append('}');
		return answer.toString();
	}

	/**
	 * Назначить монтy мотор из базы.
	 *
	 * <p>Мотор пишется в запись монтa для лётной конфигурации, под которой летит выбранная симуляция, —
	 * как это делает диалог настолки. Правка конфигурации по умолчанию на месте не годится: без своей
	 * записи монт отдаёт именно её, и одна правка сдвинула бы все конфигурации дизайна сразу.</p>
	 *
	 * @param digest   единственный идентификатор варианта, тот, что стоял в подписи строки списка
	 * @param delay    задержка срабатывания, или отрицательное значение — оставить ту, что была
	 * @return {@code null} если успех, иначе текст причины отказа
	 */
	static String assign(RocketComponent component, FlightConfigurationId configuration, String digest,
			String manufacturer, String designation, double delay) {
		if (!(component instanceof MotorMount mount)) {
			return "component is not a motor mount";
		}
		if (!mount.isMotorMount()) {
			return "component is not acting as a motor mount";
		}
		if (configuration == null) {
			return "the selected simulation has no flight configuration";
		}
		Motor motor = find(digest, manufacturer, designation);
		if (motor == null) {
			return "no motor " + manufacturer + " " + designation + " in the motor database";
		}
		// Ядро не требует, чтобы мотор влез в монт: мотор шире монтa — обычное дело (переходник,
		// направляющая), и настолка показывает это предупреждением, а не отказом. Здесь так же: ширина
		// видна в подписи строки (fits), а не в отказе.
		MotorConfiguration template = motorConfiguration(mount, configuration);
		MotorConfiguration edited = new MotorConfiguration(mount, configuration, template);
		edited.setMotor(motor);
		if (delay >= 0) {
			edited.setEjectionDelay(delay);
		}
		mount.setMotorConfig(edited, configuration);
		// Ядро на setMotorConfig ничего не рассылает: запись обновляется молча, и событие досылает сама
		// панель настолки. Без него первая же проверка дала расхождение — полёт пересчитался на новый
		// мотор (апогей 305 м → 718 м), а отчёт о полёте назвал прежний C6.
		Rocket rocket = component.getRocket();
		if (rocket != null) {
			rocket.fireComponentChangeEvent(ComponentChangeEvent.MOTOR_CHANGE, configuration);
		} else {
			component.fireComponentChangeEvent(ComponentChangeEvent.MOTOR_CHANGE);
		}
		return null;
	}

	/** Есть ли у компонента монт, который на самом деле держит мотор. */
	static boolean isMount(RocketComponent component) {
		return component instanceof MotorMount mount && mount.isMotorMount();
	}

	/**
	 * Обозначение мотора, который нашёлся бы по тем же признакам, что и в {@link #assign} — для подписи
	 * позиции отмены. Назначение приходит по digest'у, а человек в подсказке должен увидеть «Dart», а не
	 * пустоту.
	 *
	 * @return обозначение найденного мотора, или {@code null}, если он не нашёлся
	 */
	static String label(String digest, String manufacturer, String designation) {
		Motor motor = find(digest, manufacturer, designation);
		return motor == null ? null : motor.getDesignation();
	}

	/** Одна строка списка: мотор и задержка, с которой он в этой строке предлагается. */
	private record Option(Motor motor, double delay) {
	}

	/** Текущий мотор монтa, либо {@code null}, если монт пуст. */
	private static String currentMotor(MotorMount mount, FlightConfigurationId configuration) {
		MotorConfiguration current = motorConfiguration(mount, configuration);
		if (current == null || !current.hasMotor()) {
			return null;
		}
		return motorJson(current.getMotor(), fits(current.getMotor(), mount.getMotorMountDiameter()),
				current.getEjectionDelay());
	}

	/**
	 * Запись монтa для лётной конфигурации. Ядро отдаёт конфигурацию по умолчанию, когда своей записи для
	 * конфигурации нет, поэтому здесь достаточно одного вызова.
	 */
	private static MotorConfiguration motorConfiguration(MotorMount mount, FlightConfigurationId configuration) {
		MotorConfiguration current = mount.getMotorConfig(configuration);
		return current != null ? current : mount.getDefaultMotorConfig();
	}

	/**
	 * Строки списка для монтa, отсортированные по диаметру, затем по импульсу, обозначению и задержке —
	 * так список читается как линейка двигателей, а не как алфавитный справочник.
	 *
	 * <p>Без поиска остаются только те, что влезают в монт: показывать для 18 мм всё, что есть в базе,
	 * смысла нет. По слову же диаметр не отсекает ничего: размер монтa — это труба, а не предел, и человек
	 * ищет по имени. Сколько из найденного влезает, говорит {@code fitting}, а строка wider'а помечена
	 * {@code fits:false}.</p>
	 */
	private static List<Option> options(double mountDiameter, String search) {
		ThrustCurveMotorSetDatabase database = Application.getThrustCurveMotorSetDatabase();
		if (database == null) {
			return List.of();
		}
		String needle = search.toLowerCase(Locale.ROOT);
		List<Option> found = new ArrayList<>();
		for (ThrustCurveMotorSet set : database.getMotorSets()) {
			if (needle.isEmpty() && set.getDiameter() > mountDiameter + 1e-9) {
				continue;
			}
			for (ThrustCurveMotor motor : set.getMotors()) {
				if (!needle.isEmpty() && !matches(motor, needle)) {
					continue;
				}
				double[] delays = motor.getStandardDelays();
				if (delays.length == 0) {
					found.add(new Option(motor, NO_DELAY));
					continue;
				}
				for (double delay : delays) {
					found.add(new Option(motor, delay));
				}
			}
		}
		found.sort(Comparator.comparingDouble((Option option) -> option.motor().getDiameter())
				.thenComparingDouble(option -> -option.motor().getTotalImpulseEstimate())
				.thenComparing(option -> option.motor().getDesignation())
				.thenComparingDouble(option -> option.delay()));
		return found;
	}

	private static boolean fits(Motor motor, double mountDiameter) {
		return motor.getDiameter() <= mountDiameter + 1e-9;
	}

	private static boolean matches(Motor motor, String needle) {
		return (manufacturerName(motor) + " " + motor.getDesignation() + " " + motor.getCommonName())
				.toLowerCase(Locale.ROOT).contains(needle);
	}

	/**
	 * Мотор по digest'у — так его присылает список. Обозначение с производителем остаются запасным путём
	 * для запроса, набранного руками: обозначение в базе не единственно, и тогда берётся первый вариант.
	 */
	private static Motor find(String digest, String manufacturer, String designation) {
		boolean byDigest = digest != null && !digest.isBlank();
		boolean byName = designation != null && !designation.isBlank();
		if (!byDigest && !byName) {
			return null;
		}
		ThrustCurveMotorSetDatabase database = Application.getThrustCurveMotorSetDatabase();
		if (database == null) {
			return null;
		}
		for (ThrustCurveMotorSet set : database.getMotorSets()) {
			for (ThrustCurveMotor motor : set.getMotors()) {
				if (byDigest) {
					if (digest.trim().equals(motor.getDigest())) {
						return motor;
					}
				} else if (motor.getDesignation().equalsIgnoreCase(designation.trim())
						&& (manufacturer == null || manufacturer.isBlank()
						|| motor.getManufacturer().matches(manufacturer.trim()))) {
					return motor;
				}
			}
		}
		return null;
	}

	private static String motorJson(Motor motor, boolean fits, double delay) {
		StringBuilder value = new StringBuilder(320);
		value.append('{');
		field(value, "digest", Json.string(motor.getDigest()));
		field(value, "manufacturer", Json.string(manufacturerName(motor)));
		field(value, "designation", Json.string(motor.getDesignation()));
		field(value, "commonName", Json.string(motor.getCommonName()));
		field(value, "name", Json.string(delay >= 0 ? motor.getDesignation(delay) : motor.getDesignation()));
		field(value, "delay", Json.number(delay));
		field(value, "fits", Json.bool(fits));
		field(value, "diameterMM", Json.number(motor.getDiameter() * 1000.0));
		field(value, "lengthMM", Json.number(motor.getLength() * 1000.0));
		field(value, "launchMassG", Json.number(motor.getLaunchMass() * 1000.0));
		field(value, "totalImpulseNs", Json.number(motor.getTotalImpulseEstimate()));
		field(value, "burnTimeS", Json.number(motor.getBurnTimeEstimate()));
		field(value, "avgThrustN", Json.number(motor.getAverageThrustEstimate()));
		field(value, "type", Json.string(motor.getMotorType().getName()));
		value.append('}');
		return value.toString();
	}

	private static String manufacturerName(Motor motor) {
		return motor instanceof ThrustCurveMotor thrustCurveMotor
				? thrustCurveMotor.getManufacturer().getDisplayName() : "";
	}

	private static void appendValue(StringBuilder target, String value) {
		target.append(value == null ? "null" : value);
	}

	private static void field(StringBuilder target, String name, String encoded) {
		if (target.length() > 0 && target.charAt(target.length() - 1) != '{') {
			target.append(',');
		}
		target.append('"').append(name).append("\":").append(encoded);
	}
}
