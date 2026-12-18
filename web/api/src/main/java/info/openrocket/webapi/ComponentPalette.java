package info.openrocket.webapi;

import info.openrocket.core.l10n.Translator;
import info.openrocket.core.rocketcomponent.AxialStage;
import info.openrocket.core.rocketcomponent.BodyTube;
import info.openrocket.core.rocketcomponent.Bulkhead;
import info.openrocket.core.rocketcomponent.CenteringRing;
import info.openrocket.core.rocketcomponent.EllipticalFinSet;
import info.openrocket.core.rocketcomponent.EngineBlock;
import info.openrocket.core.rocketcomponent.FreeformFinSet;
import info.openrocket.core.rocketcomponent.InnerTube;
import info.openrocket.core.rocketcomponent.LaunchLug;
import info.openrocket.core.rocketcomponent.MassComponent;
import info.openrocket.core.rocketcomponent.NoseCone;
import info.openrocket.core.rocketcomponent.Parachute;
import info.openrocket.core.rocketcomponent.ParallelStage;
import info.openrocket.core.rocketcomponent.PodSet;
import info.openrocket.core.rocketcomponent.RailButton;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.rocketcomponent.ShockCord;
import info.openrocket.core.rocketcomponent.Streamer;
import info.openrocket.core.rocketcomponent.TrapezoidFinSet;
import info.openrocket.core.rocketcomponent.Transition;
import info.openrocket.core.rocketcomponent.TubeCoupler;
import info.openrocket.core.rocketcomponent.TubeFinSet;
import info.openrocket.core.startup.Application;

import java.util.ArrayList;
import java.util.List;

/**
 * The "add component" palette of the desktop, for a design that is being built rather than only
 * looked at. The list, its groups and its labels are the ones {@code ComponentAddButtons} shows, so
 * the browser offers the same parts under the same words instead of inventing a shorter menu.
 *
 * <p>Which of them are offered is not decided here either: {@link RocketComponent#isCompatible(Class)}
 * is the core's own rule for what a component may contain, and it is what lights up the desktop's
 * buttons. A page that asked for a part the selection cannot carry would get a refusal from
 * {@code addChild} anyway, but listing it and refusing it after a click is a worse conversation than
 * not listing it.</p>
 */
final class ComponentPalette {

	/** One button: the class it creates, named in the URL by that class's own simple name. */
	private record Entry(String key, String labelKey, Class<? extends RocketComponent> type) {
	}

	/** A row of the desktop palette, which the browser draws as one group of options. */
	private record Group(String labelKey, List<Entry> entries) {
	}

	private static final List<Group> GROUPS = List.of(
			new Group("compaddbuttons.ComponentAssembly", List.of(
					new Entry("AxialStage", "compaddbuttons.AxialStage", AxialStage.class),
					new Entry("ParallelStage", "compaddbuttons.ParallelStage", ParallelStage.class),
					new Entry("PodSet", "compaddbuttons.Pods", PodSet.class))),
			new Group("compaddbuttons.Bodycompandfinsets", List.of(
					new Entry("NoseCone", "compaddbuttons.Nosecone", NoseCone.class),
					new Entry("BodyTube", "compaddbuttons.Bodytube", BodyTube.class),
					new Entry("Transition", "compaddbuttons.Transition", Transition.class),
					new Entry("TrapezoidFinSet", "compaddbuttons.Trapezoidal", TrapezoidFinSet.class),
					new Entry("EllipticalFinSet", "compaddbuttons.Elliptical", EllipticalFinSet.class),
					new Entry("FreeformFinSet", "compaddbuttons.Freeform", FreeformFinSet.class),
					new Entry("TubeFinSet", "compaddbuttons.Tubefin", TubeFinSet.class),
					new Entry("RailButton", "compaddbuttons.RailButton", RailButton.class),
					new Entry("LaunchLug", "compaddbuttons.Launchlug", LaunchLug.class))),
			new Group("compaddbuttons.InnerComponent", List.of(
					new Entry("InnerTube", "compaddbuttons.Innertube", InnerTube.class),
					new Entry("TubeCoupler", "compaddbuttons.Coupler", TubeCoupler.class),
					new Entry("CenteringRing", "compaddbuttons.Centeringring", CenteringRing.class),
					new Entry("Bulkhead", "compaddbuttons.Bulkhead", Bulkhead.class),
					new Entry("EngineBlock", "compaddbuttons.Engineblock", EngineBlock.class))),
			new Group("compaddbuttons.MassComponents", List.of(
					new Entry("Parachute", "compaddbuttons.Parachute", Parachute.class),
					new Entry("Streamer", "compaddbuttons.Streamer", Streamer.class),
					new Entry("ShockCord", "compaddbuttons.Shockcord", ShockCord.class),
					new Entry("MassComponent", "compaddbuttons.MassComponent", MassComponent.class))));

	private ComponentPalette() {
	}

	/**
	 * The parts the given parent may carry, as a JSON array of {@code [group, [[key, label], …]]} —
	 * empty when the component takes nothing, which is how a parachute answers.
	 */
	static String optionsJson(RocketComponent parent) {
		List<String> groups = new ArrayList<>();
		for (Group group : GROUPS) {
			List<String> entries = new ArrayList<>();
			for (Entry entry : group.entries()) {
				if (parent.isCompatible(entry.type())) {
					entries.add("[" + Json.string(entry.key()) + "," + Json.string(label(entry.labelKey())) + "]");
				}
			}
			if (!entries.isEmpty()) {
				groups.add("[" + Json.string(label(group.labelKey())) + ",[" + String.join(",", entries) + "]]");
			}
		}
		return "[" + String.join(",", groups) + "]";
	}

	/**
	 * Creates one part and hangs it at the end of the parent, which is where the desktop puts it too.
	 *
	 * @throws IllegalArgumentException when no palette entry has that key, or the class cannot be built
	 * @throws IllegalStateException when the core refuses the combination
	 */
	static RocketComponent create(String key, RocketComponent parent) {
		for (Group group : GROUPS) {
			for (Entry entry : group.entries()) {
				if (entry.key().equals(key)) {
					try {
						RocketComponent component = entry.type().getConstructor().newInstance();
						parent.addChild(component);
						return component;
					} catch (ReflectiveOperationException e) {
						throw new IllegalArgumentException("cannot create component: " + key
								+ " (" + e.getClass().getSimpleName() + ")", e);
					}
				}
			}
		}
		throw new IllegalArgumentException("no component type named: " + key);
	}

	/** The core's own wording, with the two-line breaks of the desktop buttons joined into one line. */
	private static String label(String key) {
		Translator translator = Application.getTranslator();
		return translator.get(key).replace('\n', ' ');
	}
}
