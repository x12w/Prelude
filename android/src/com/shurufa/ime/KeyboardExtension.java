package com.shurufa.ime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Portable, data-only input to the keyboard. No context, actions or file paths. */
final class KeyboardExtension {
    static final int LIMIT = ExtensionSpec.MAX_DOCUMENT;
    private static final Map<String, Set<String>> MODES = new LinkedHashMap<>();
    static {
        for (int i = 0; i < ExtensionSpec.LAYOUT_MODES.length; i++)
            MODES.put(ExtensionSpec.LAYOUT_MODES[i], new HashSet<>(Arrays.asList(ExtensionSpec.LAYOUT_KEYS[i].split(" "))));
    }

    enum Kind {
        LAYOUT(ExtensionSpec.LAYOUT_TAG, "layout"), STYLE(ExtensionSpec.STYLE_TAG, "style");
        final String tag, key;
        Kind(String tag, String key) { this.tag = tag; this.key = key; }
    }

    final Kind kind;
    final String id, name, document, digest;
    final int version;
    // Each target slot receives the key on its right. Key identity travels with its action.
    final Map<String, Map<String, String>> positions;
    final Map<String, Map<String, Integer>> weights;
    final Colors light, dark;
    final int radius, border;

    static final class Colors {
        final int background, key, modifier, ink, accent, onAccent;

        Colors(String[] row) throws IOException {
            require(row.length == 7);
            background = rgb(row[1]);
            key = rgb(row[2]);
            modifier = rgb(row[3]);
            ink = rgb(row[4]);
            accent = rgb(row[5]);
            onAccent = rgb(row[6]);
            for (int surface : new int[] {background, key, modifier})
                require(contrast(ink, surface) >= ExtensionSpec.TEXT_CONTRAST);
            require(contrast(accent, onAccent) >= ExtensionSpec.TEXT_CONTRAST
                    && contrast(accent, background) >= ExtensionSpec.ACCENT_CONTRAST);
        }

        private static int rgb(String word) throws IOException {
            require(word.matches("#[a-fA-F0-9]{6}"));
            return 0xff000000 | Integer.parseInt(word.substring(1), 16);
        }

        private static double channel(int color) {
            double value = (color & 255) / 255.0;
            return value <= .04045 ? value / 12.92 : Math.pow((value + .055) / 1.055, 2.4);
        }

        private static double luminance(int color) {
            return .2126 * channel(color >> 16) + .7152 * channel(color >> 8) + .0722 * channel(color);
        }

        private static double contrast(int left, int right) {
            double a = luminance(left) + .05, b = luminance(right) + .05;
            return Math.max(a, b) / Math.min(a, b);
        }
    }

    private static void require(boolean value) throws IOException {
        if (!value) throw new IOException("键盘扩展格式或内容无效");
    }

    private static int number(String token, int max) throws IOException {
        require(token.length() <= ExtensionSpec.VERSION_DIGITS && token.matches("0|[1-9][0-9]*"));
        int value = Integer.parseInt(token);
        require(value <= max);
        return value;
    }

    static KeyboardExtension parse(byte[] bytes) throws IOException {
        require(bytes.length > 0 && bytes.length <= LIMIT);
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return new KeyboardExtension(text.replace("\r\n", "\n"));
    }

    private KeyboardExtension(String text) throws IOException {
        require(text.endsWith("\n") && text.indexOf('\r') == -1);
        String[] lines = text.substring(0, text.length() - 1).split("\n", -1);
        require(lines.length >= 2 && lines.length <= MODES.size() + 1);
        String[] header = lines[0].split("\t", -1);
        require(header.length == 4 && header[1].length() <= ExtensionSpec.MAX_ID
                && header[1].matches("[a-z][a-z0-9-]*"));
        id = header[1];
        version = number(header[2], ExtensionSpec.MAX_VERSION);
        name = header[3];
        require(version > 0 && !name.isEmpty() && name.codePointCount(0, name.length()) <= ExtensionSpec.MAX_NAME
                && !Character.isSpaceChar(name.codePointAt(0)) && !Character.isSpaceChar(name.codePointBefore(name.length())));
        for (int i = 0; i < name.length();) {
            int c = name.codePointAt(i);
            require(!Character.isISOControl(c) && Arrays.binarySearch(ExtensionSpec.FORBIDDEN_NAME, c) < 0);
            i += Character.charCount(c);
        }
        Map<String, Map<String, String>> mappings = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> widths = new LinkedHashMap<>();
        if (Kind.LAYOUT.tag.equals(header[0])) {
            kind = Kind.LAYOUT;
            for (int i = 1; i < lines.length; i++) {
                String[] row = lines[i].split("\t", -1);
                require((row.length == 3 || row.length == 4) && !mappings.containsKey(row[0]));
                Map<String, String> keys = permutation(row);
                if (row.length == 4) widths.put(row[0], widths(row[3], keys));
                else require(!row[1].equals(row[2]));
                mappings.put(row[0], keys);
            }
            light = dark = null;
            radius = border = 0;
        } else {
            require(Kind.STYLE.tag.equals(header[0]) && lines.length == 4);
            kind = Kind.STYLE;
            String[] day = lines[1].split("\t", -1), night = lines[2].split("\t", -1);
            String[] shape = lines[3].split("\t", -1);
            require("light".equals(day[0]) && "dark".equals(night[0])
                    && shape.length == 3 && "shape".equals(shape[0]));
            light = new Colors(day);
            dark = new Colors(night);
            radius = number(shape[1], ExtensionSpec.MAX_RADIUS);
            border = number(shape[2], ExtensionSpec.MAX_BORDER);
        }
        positions = Collections.unmodifiableMap(mappings);
        weights = Collections.unmodifiableMap(widths);
        document = text;
        digest = ExtensionFiles.hash(text.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean functionKey(String slot) {
        return Arrays.asList(ExtensionSpec.FUNCTION_KEYS).contains(slot);
    }

    private static Map<String, String> permutation(String[] row) throws IOException {
        Set<String> allowed = MODES.get(row[0]);
        require(allowed != null);
        String[] slots = row[1].split(" ", -1), keys = row[2].split(" ", -1);
        require(slots.length >= 2 && slots.length <= allowed.size() + ExtensionSpec.FUNCTION_KEYS.length && slots.length == keys.length);
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < slots.length; i++) {
            String slot = slots[i];
            require(allowed.contains(slot) || functionKey(slot));
            require(result.put(slot, keys[i]) == null);
        }
        require(result.keySet().equals(new HashSet<>(result.values())));
        return Collections.unmodifiableMap(result);
    }

    // Weights belong to slots, in the same order as the second column.
    // Reserve functional buttons at the width chosen by the host.
    private static Map<String, Integer> widths(String field, Map<String, String> keys) throws IOException {
        String[] values = field.split(" ", -1);
        require(values.length == keys.size());
        Map<String, Integer> result = new LinkedHashMap<>();
        int i = 0;
        for (String slot : keys.keySet()) {
            int weight = number(values[i++], ExtensionSpec.MAX_WEIGHT);
            require(weight >= ExtensionSpec.MIN_WEIGHT && !functionKey(slot));
            result.put(slot, weight);
        }
        require(new HashSet<>(result.values()).size() > 1);
        return Collections.unmodifiableMap(result);
    }
}
