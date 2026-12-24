package app.keyboard.layout.runtime;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Pure text rules shared by the Android InputConnection runtime and local tests. */
final class ShortcutExpansionRules {
    static final class Candidate {
        final int start;
        final int end;
        final String token;
        final String replacement;

        Candidate(int start, int end, String token, String replacement) {
            this.start = start;
            this.end = end;
            this.token = token;
            this.replacement = replacement;
        }
    }

    private ShortcutExpansionRules() {}

    static LinkedHashMap<String, String> parseMappings(String raw) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) return result;
        for (String line : raw.split("[;\\r\\n]+")) {
            if (result.size() >= 200) break;
            String entry = line == null ? "" : line.trim();
            if (entry.isEmpty() || entry.startsWith("#")) continue;
            int separator = entry.indexOf('=');
            if (separator <= 0 || separator >= entry.length() - 1) continue;
            String key = entry.substring(0, separator).trim();
            String value = entry.substring(separator + 1).trim();
            if (isValidShortcut(key) && !value.isEmpty() && value.length() <= 120) {
                result.put(key.toLowerCase(Locale.ROOT), value);
            }
        }
        return result;
    }

    static String formatMappings(Map<String, String> mappings) {
        StringBuilder result = new StringBuilder();
        if (mappings == null) return "";
        for (Map.Entry<String, String> entry : mappings.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            if (result.length() > 0) result.append('\n');
            result.append(entry.getKey()).append(" = ").append(entry.getValue());
        }
        return result.toString();
    }

    /**
     * Finds only the final complete word when the same commit also contains a
     * trailing separator. A bare token is deliberately never eligible here:
     * Gboard sends ordinary key input through commitText too.
     */
    static Candidate findTrailingWordCandidate(String text, Map<String, String> mappings) {
        if (text == null || text.isEmpty() || mappings == null || mappings.isEmpty()) return null;
        int end = text.length();
        while (end > 0) {
            int cp = text.codePointBefore(end);
            if (!isSeparatorCodePoint(cp)) break;
            end -= Character.charCount(cp);
        }
        if (end == text.length() || end == 0) return null;

        int start = end;
        while (start > 0) {
            int cp = text.codePointBefore(start);
            if (!isWordCodePoint(cp)) break;
            start -= Character.charCount(cp);
        }
        if (start == end) return null;

        String token = text.substring(start, end);
        String replacement = mappings.get(token.toLowerCase(Locale.ROOT));
        if (replacement == null || replacement.trim().isEmpty()) return null;
        return new Candidate(start, end, token, replacement);
    }

    /** Applies lowercase, Title Case, or ALL CAPS from the shortcut to its expansion. */
    static String adjustCase(String source, String replacement) {
        if (source == null || source.isEmpty() || replacement == null || replacement.isEmpty()) {
            return replacement;
        }
        String lower = source.toLowerCase(Locale.ROOT);
        String upper = source.toUpperCase(Locale.ROOT);
        if (!source.equals(lower) && source.equals(upper)) return replacement.toUpperCase(Locale.ROOT);
        if (source.equals(lower)) return replacement.toLowerCase(Locale.ROOT);

        int firstLetter = -1;
        boolean restLower = true;
        for (int offset = 0; offset < source.length();) {
            int cp = source.codePointAt(offset);
            if (Character.isLetter(cp)) {
                if (firstLetter < 0) firstLetter = cp;
                else if (Character.isUpperCase(cp) || Character.isTitleCase(cp)) {
                    restLower = false;
                    break;
                }
            }
            offset += Character.charCount(cp);
        }
        if (firstLetter >= 0 && (Character.isUpperCase(firstLetter) || Character.isTitleCase(firstLetter))
                && restLower) {
            String value = replacement.toLowerCase(Locale.ROOT);
            int cp = value.codePointAt(0);
            return new String(Character.toChars(Character.toUpperCase(cp)))
                    + value.substring(Character.charCount(cp));
        }
        return replacement;
    }

    static boolean isSeparatorOnly(CharSequence text) {
        if (text == null || text.length() == 0) return false;
        for (int offset = 0; offset < text.length();) {
            int cp = Character.codePointAt(text, offset);
            if (!isSeparatorCodePoint(cp)) return false;
            offset += Character.charCount(cp);
        }
        return true;
    }

    static boolean isSeparatorCodePoint(int cp) {
        if (isWordCodePoint(cp)) return false;
        int type = Character.getType(cp);
        return Character.isWhitespace(cp)
                || type == Character.CONNECTOR_PUNCTUATION
                || type == Character.DASH_PUNCTUATION
                || type == Character.START_PUNCTUATION
                || type == Character.END_PUNCTUATION
                || type == Character.OTHER_PUNCTUATION
                || type == Character.INITIAL_QUOTE_PUNCTUATION
                || type == Character.FINAL_QUOTE_PUNCTUATION;
    }

    static boolean isWordCodePoint(int cp) {
        if (Character.isLetterOrDigit(cp)) return true;
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK
                || type == Character.CONNECTOR_PUNCTUATION;
    }

    static boolean isValidShortcut(String value) {
        if (value == null || value.isEmpty() || value.length() > 32) return false;
        for (int offset = 0; offset < value.length();) {
            int cp = value.codePointAt(offset);
            if (!isWordCodePoint(cp)) return false;
            offset += Character.charCount(cp);
        }
        return true;
    }
}