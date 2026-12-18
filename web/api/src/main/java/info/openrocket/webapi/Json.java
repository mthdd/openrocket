package info.openrocket.webapi;

import java.util.Locale;

/**
 * The handful of JSON writers the debug endpoints need, so that no dependency is pulled in for two
 * response shapes. Numbers always use a dot decimal separator: the JVM picks up the host locale, and
 * a comma in a number is a parse error for {@code JSON.parse}.
 */
final class Json {

	private Json() {
	}

	/** A JSON number, or {@code null} when the value is not a number the client can parse. */
	static String number(double value) {
		if (Double.isNaN(value) || Double.isInfinite(value)) {
			return "null";
		}
		return String.format(Locale.US, "%.6g", value);
	}

	static String bool(boolean value) {
		return Boolean.toString(value);
	}

	static String string(String value) {
		StringBuilder text = new StringBuilder("\"");
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> text.append("\\\"");
				case '\\' -> text.append("\\\\");
				case '\n' -> text.append("\\n");
				case '\r' -> text.append("\\r");
				case '\t' -> text.append("\\t");
				default -> {
					if (c < 0x20) {
						text.append(String.format("\\u%04x", (int) c));
					} else {
						text.append(c);
					}
				}
			}
		}
		return text.append('"').toString();
	}
}
