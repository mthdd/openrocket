package info.openrocket.webapi;

import info.openrocket.core.rocketcomponent.BodyTube;
import info.openrocket.core.rocketcomponent.EllipticalFinSet;
import info.openrocket.core.rocketcomponent.FinSet;
import info.openrocket.core.rocketcomponent.LaunchLug;
import info.openrocket.core.rocketcomponent.MassComponent;
import info.openrocket.core.rocketcomponent.NoseCone;
import info.openrocket.core.rocketcomponent.Parachute;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.rocketcomponent.Transition;
import info.openrocket.core.rocketcomponent.TrapezoidFinSet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;

/**
 * The parameters of one component, in the shape a panel needs: what a field is called, what it holds
 * now, and how to change it.
 *
 * <p>The core keeps metres and radians; the page prints millimetres and degrees the way the desktop
 * does. That conversion lives in this class alone, so a field and the text that sets it cannot disagree
 * about which of the two they meant — the mistake that turns a 150&nbsp;mm tube into a 0.15&nbsp;mm one.
 * A number therefore leaves here and comes back in the unit printed next to it.</p>
 *
 * <p>Which fields a component offers is decided by the same switch that draws the panel, so the names
 * the page was shown are exactly the names it may send back. A component this harness does not know yet
 * gets the three every component has, which the page shows as itself rather than as an empty box.</p>
 */
final class ComponentPanel {

	/** Millimetres in a metre, and degrees in a radian. */
	private static final double MM = 1000.0;
	private static final double DEG = 180.0 / Math.PI;

	private final RocketComponent component;
	private final List<String> rows = new ArrayList<>();
	private final Map<String, Consumer<String>> setters = new LinkedHashMap<>();

	private ComponentPanel(RocketComponent component) {
		this.component = component;
	}

	static ComponentPanel of(RocketComponent component) {
		ComponentPanel panel = new ComponentPanel(component);
		panel.common();
		// Ordered from the most specific type down: a nose cone is a transition, and both are checked
		// before the fin sets they share nothing with. An if-chain rather than a switch of patterns
		// because this module still compiles at source level 17, where those patterns are preview.
		if (component instanceof BodyTube tube) {
			panel.tube(tube);
		} else if (component instanceof NoseCone cone) {
			panel.noseCone(cone);
		} else if (component instanceof Transition transition) {
			panel.transition(transition);
		} else if (component instanceof TrapezoidFinSet finSet) {
			panel.finSet(finSet);
			panel.trapezoid(finSet);
		} else if (component instanceof EllipticalFinSet finSet) {
			panel.finSet(finSet);
			panel.elliptical(finSet);
		} else if (component instanceof FinSet finSet) {
			panel.finSet(finSet);
		} else if (component instanceof LaunchLug lug) {
			panel.launchLug(lug);
		} else if (component instanceof MassComponent mass) {
			panel.massComponent(mass);
		} else if (component instanceof Parachute chute) {
			panel.parachute(chute);
		}
		return panel;
	}

	/** The panel as a browser needs it: the component it describes and its fields. */
	String json() {
		return "{\"id\":" + Json.string(MeshBuffers.treeId(component))
				+ ",\"name\":" + Json.string(component.getName())
				+ ",\"type\":" + Json.string(component.getClass().getSimpleName())
				+ ",\"fields\":[" + String.join(",", rows) + "]}";
	}

	/**
	 * Applies one field, given in the unit the field was printed in.
	 *
	 * @return false when this component has no field with that name
	 * @throws IllegalArgumentException when the text is not a number the field can hold, or the core
	 *                                  rejects the value; the caller reports both as a bad request
	 */
	boolean set(String name, String value) {
		Consumer<String> setter = setters.get(name);
		if (setter == null) {
			return false;
		}
		setter.accept(value);
		return true;
	}

	/** What every component carries: the name, the place on its parent, and what the mass calculation makes of it. */
	private void common() {
		text("name", "Имя", component.getName(), component::setName);
		if (component.getParent() != null && component.getAxialMethod() != null) {
			// Bounded by the parent rather than by the current value: a person moving a fin set along a
			// tube wants to reach either end of it in one drag of the field's spinner.
			double reach = Math.max(component.getParent().getLength(), 0.05);
			number("axialOffset", "Смещение вдоль оси", "мм", MM, component.getAxialOffset(), -reach, reach,
					component::setAxialOffset);
		}
		if (!(component instanceof MassComponent)) {
			// The number the last mass calculation left on the component, which is why the caller asks for
			// the statics before this panel: a fresh calculation is what makes it current.
			stat("mass", "Масса", "г", component.getMass() * 1000);
		}
	}

	private void tube(BodyTube tube) {
		length("length", "Длина", tube.getLength(), tube::setLength);
		length("outerRadius", "Внешний радиус", tube.getOuterRadius(), tube::setOuterRadius);
		length("innerRadius", "Внутренний радиус", tube.getInnerRadius(), tube::setInnerRadius);
	}

	/**
	 * The nose cone keeps its base radius automatic whenever the tube below it sets it, so a value sent
	 * here may come back as something else — which is why the answer repeats the fields and the page
	 * paints what the core kept rather than what was typed.
	 */
	private void noseCone(NoseCone cone) {
		choice("shape", "Форма", cone.getShapeType(), Transition.Shape.values(),
				value -> cone.setShapeType((Transition.Shape) value));
		length("length", "Длина", cone.getLength(), cone::setLength);
		length("baseRadius", "Радиус основания", cone.getBaseRadius(), cone::setBaseRadius);
	}

	private void transition(Transition transition) {
		choice("shape", "Форма", transition.getShapeType(), Transition.Shape.values(),
				value -> transition.setShapeType((Transition.Shape) value));
		length("length", "Длина", transition.getLength(), transition::setLength);
	}

	private void finSet(FinSet finSet) {
		plain("finCount", "Количество стабилизаторов", finSet.getFinCount(), 1, 12,
				value -> finSet.setFinCount((int) Math.round(value)));
		angle("cantAngle", "Угол наклона", finSet.getCantAngle(), -Math.PI / 2, Math.PI / 2,
				finSet::setCantAngle);
		length("thickness", "Толщина", finSet.getThickness(), finSet::setThickness);
	}

	private void trapezoid(TrapezoidFinSet finSet) {
		length("rootChord", "Корневая хорда", finSet.getRootChord(), finSet::setRootChord);
		length("tipChord", "Концевая хорда", finSet.getTipChord(), finSet::setTipChord);
		length("sweep", "Стреловидность", finSet.getSweep(), finSet::setSweep);
		length("span", "Размах", finSet.getHeight(), finSet::setHeight);
	}

	private void elliptical(EllipticalFinSet finSet) {
		length("rootChord", "Длина по корпусу", finSet.getLength(), finSet::setLength);
		length("span", "Размах", finSet.getHeight(), finSet::setHeight);
	}

	private void launchLug(LaunchLug lug) {
		length("length", "Длина", lug.getLength(), lug::setLength);
		length("outerRadius", "Внешний радиус", lug.getOuterRadius(), lug::setOuterRadius);
		length("innerRadius", "Внутренний радиус", lug.getInnerRadius(), lug::setInnerRadius);
	}

	private void massComponent(MassComponent mass) {
		choice("type", "Тип", mass.getMassComponentType(), MassComponent.MassComponentType.values(),
				value -> mass.setMassComponentType((MassComponent.MassComponentType) value));
		number("componentMass", "Масса", "кг", 1, mass.getComponentMass(), 0,
				room(mass.getComponentMass(), 0.05), mass::setComponentMass);
	}

	private void parachute(Parachute chute) {
		length("diameter", "Диаметр", chute.getDiameter(), chute::setDiameter);
		plain("cd", "Сопротивление", chute.getCD(), 0, 4, chute::setCD);
	}

	private void length(String name, String label, double value, DoubleConsumer setter) {
		number(name, label, "мм", MM, value, 0, room(value, 0.02), setter);
	}

	private void plain(String name, String label, double value, double min, double max, DoubleConsumer setter) {
		number(name, label, "", 1, value, min, max, setter);
	}

	private void angle(String name, String label, double radians, double min, double max, DoubleConsumer setter) {
		number(name, label, "°", DEG, radians, min, max, setter);
	}

	private void number(String name, String label, String unit, double scale, double value, double min,
			double max, DoubleConsumer setter) {
		rows.add(fieldStart(name, label, "number")
				+ ",\"unit\":" + Json.string(unit)
				+ ",\"value\":" + Json.number(value * scale)
				+ ",\"min\":" + Json.number(min * scale)
				+ ",\"max\":" + Json.number(max * scale) + "}");
		setters.put(name, text -> setter.accept(parse(name, text) / scale));
	}

	private void stat(String name, String label, String unit, double value) {
		rows.add(fieldStart(name, label, "stat") + ",\"unit\":" + Json.string(unit)
				+ ",\"value\":" + Json.number(value) + "}");
	}

	private void text(String name, String label, String value, Consumer<String> setter) {
		rows.add(fieldStart(name, label, "text") + ",\"value\":" + Json.string(value) + "}");
		setters.put(name, setter);
	}

	/**
	 * A field with a fixed list of values. The labels are the core's own — {@code toString()} of these
	 * enums returns the translated name the desktop lists — so the page cannot drift from the wording of
	 * the program it is trying to match.
	 */
	private void choice(String name, String label, Enum<?> current, Enum<?>[] options,
			Consumer<Enum<?>> setter) {
		List<String> pairs = new ArrayList<>();
		for (Enum<?> option : options) {
			pairs.add("[" + Json.string(option.name()) + "," + Json.string(option.toString()) + "]");
		}
		rows.add(fieldStart(name, label, "choice") + ",\"value\":" + Json.string(current.name())
				+ ",\"options\":[" + String.join(",", pairs) + "]}");
		setters.put(name, text -> setter.accept(byName(options, name, text)));
	}

	private static String fieldStart(String name, String label, String kind) {
		return "{\"name\":" + Json.string(name) + ",\"label\":" + Json.string(label)
				+ ",\"kind\":" + Json.string(kind);
	}

	/** How far a field may go from where it stands: enough to double it, and never a dead zero range. */
	private static double room(double value, double floor) {
		return Math.max(Math.abs(value) * 2, floor);
	}

	private static double parse(String name, String text) {
		try {
			return Double.parseDouble(text);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(name + " is not a number: " + text);
		}
	}

	private static Enum<?> byName(Enum<?>[] options, String name, String text) {
		for (Enum<?> option : options) {
			if (option.name().equals(text)) {
				return option;
			}
		}
		throw new IllegalArgumentException(name + " has no value: " + text);
	}
}
