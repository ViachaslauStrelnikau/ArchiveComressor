package archivecompressor.cli;

import java.util.Iterator;
import java.util.Map;

final class Json {
    private Json() {}

    static String encode(Object value) {
        var text = new StringBuilder();
        append(text, value);
        return text.toString();
    }

    private static void append(StringBuilder output, Object value) {
        switch (value) {
            case null -> output.append("null");
            case String string -> escaped(output, string);
            case Boolean bool -> output.append(bool);
            case Integer integer -> output.append(integer);
            case Long number -> output.append(number);
            case Map<?, ?> map -> {
                output.append('{');
                for (Iterator<?> entries = map.entrySet().iterator(); entries.hasNext();) {
                    var entry = (Map.Entry<?, ?>) entries.next();
                    escaped(output, (String) entry.getKey());
                    output.append(':');
                    append(output, entry.getValue());
                    if (entries.hasNext()) {
                        output.append(',');
                    }
                }
                output.append('}');
            }
            case Iterable<?> items -> {
                output.append('[');
                for (Iterator<?> iterator = items.iterator(); iterator.hasNext();) {
                    append(output, iterator.next());
                    if (iterator.hasNext()) {
                        output.append(',');
                    }
                }
                output.append(']');
            }
            default -> throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass());
        }
    }

    private static void escaped(StringBuilder output, String text) {
        output.append('"');
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            switch (character) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                default -> {
                    if (character < 32 || Character.isSurrogate(character)) {
                        output.append("\\u");
                        for (int shift = 12; shift >= 0; shift -= 4) {
                            output.append(Character.forDigit((character >> shift) & 15, 16));
                        }
                    } else {
                        output.append(character);
                    }
                }
            }
        }
        output.append('"');
    }
}
