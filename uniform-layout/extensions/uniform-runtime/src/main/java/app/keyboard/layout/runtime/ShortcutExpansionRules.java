package app.keyboard.layout.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic local rules for shortcut expansion and Portuguese writing profiles. */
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

    static final class ToneCandidate {
        final int start;
        final int end;
        final String source;
        final String replacement;

        ToneCandidate(int start, int end, String source, String replacement) {
            this.start = start;
            this.end = end;
            this.source = source;
            this.replacement = replacement;
        }
    }


    static final class CustomRule {
        final Pattern pattern;
        final String replacement;

        CustomRule(Pattern pattern, String replacement) {
            this.pattern = pattern;
            this.replacement = replacement;
        }
    }

    static final class CustomModule {
        final String title;
        final List<CustomRule> rules;

        CustomModule(String title, List<CustomRule> rules) {
            this.title = title;
            this.rules = rules;
        }
    }

    static final class ModuleCandidate {
        final int start;
        final int end;
        final String source;
        final String replacement;

        ModuleCandidate(int start, int end, String source, String replacement) {
            this.start = start;
            this.end = end;
            this.source = source;
            this.replacement = replacement;
        }
    }

    private static final int REGEX_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    private static final class Rule {
        final Pattern pattern;
        final String replacement;

        Rule(String expression, String replacement) {
            this.pattern = Pattern.compile(expression, REGEX_FLAGS);
            this.replacement = replacement;
        }
    }

    private static final Rule[] GRAMMATICAL_PHRASE_RULES = {
            new Rule("(?<![\\p{L}\\p{N}_])a\\s+gente\\s+vamos$", "a gente vai"),
            new Rule("(?<![\\p{L}\\p{N}_])eu\\s+vamos$", "eu vou"),
            new Rule("(?<![\\p{L}\\p{N}_])nós\\s+vai$", "nós vamos"),
            new Rule("(?<![\\p{L}\\p{N}_])eles\\s+vai$", "eles vão"),
            new Rule("(?<![\\p{L}\\p{N}_])elas\\s+vai$", "elas vão"),
            new Rule("(?<![\\p{L}\\p{N}_])você\\s+vão$", "você vai"),
            new Rule("(?<![\\p{L}\\p{N}_])mais\\s+melhor$", "melhor"),
            new Rule("(?<![\\p{L}\\p{N}_])menas$", "menos"),
            new Rule("(?<![\\p{L}\\p{N}_])(?:para|pra)\\s+mim\\s+fazer$", "para eu fazer")
    };

    private static final Rule[] CASUAL_PHRASE_RULES = {
            new Rule("(?<![\\p{L}\\p{N}_])está\\s+bem$", "tá bem")
    };

    private static final Rule[] REFINED_PHRASE_RULES = {
            new Rule("(?<![\\p{L}\\p{N}_])(?:tá|ta|está)\\s+bom$", "está bem")
    };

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

    /**
     * Applies local writing-profile rules to the final complete word or phrase.
     * It is called only after a word boundary, so normal in-progress typing is
     * never rewritten.
     */
    static ToneCandidate findWritingToneCandidate(String text, String mode) {
        if (text == null || text.isEmpty()
                || (!"casual".equals(mode)
                    && !"grammatical".equals(mode)
                    && !"refined".equals(mode))) {
            return null;
        }

        int end = text.length();
        while (end > 0) {
            int cp = text.codePointBefore(end);
            if (!isSeparatorCodePoint(cp)) break;
            end -= Character.charCount(cp);
        }
        if (end == 0) return null;

        String content = text.substring(0, end);
        if ("casual".equals(mode)) {
            ToneCandidate casualPhrase = findRule(content, CASUAL_PHRASE_RULES);
            if (casualPhrase != null) return casualPhrase;
        }

        if (!"casual".equals(mode)) {
            ToneCandidate phrase = findRule(content, GRAMMATICAL_PHRASE_RULES);
            if (phrase != null) return phrase;
        }

        if ("refined".equals(mode)) {
            ToneCandidate phrase = findRule(content, REFINED_PHRASE_RULES);
            if (phrase != null) return phrase;
        }

        int start = end;
        while (start > 0) {
            int cp = text.codePointBefore(start);
            if (!isWordCodePoint(cp)) break;
            start -= Character.charCount(cp);
        }
        if (start == end) return null;

        String token = text.substring(start, end).toLowerCase(Locale.ROOT);
        String replacement;
        if ("casual".equals(mode)) {
            replacement = casualWordReplacement(token);
        } else {
            replacement = grammaticalWordReplacement(token);
            if (replacement == null && "refined".equals(mode)) {
                replacement = refinedWordReplacement(token);
            }
        }
        return replacement == null ? null
                : new ToneCandidate(start, end, text.substring(start, end), replacement);
    }

    private static ToneCandidate findRule(String content, Rule[] rules) {
        for (Rule rule : rules) {
            Matcher matcher = rule.pattern.matcher(content);
            if (matcher.find() && matcher.end() == content.length()) {
                return new ToneCandidate(
                        matcher.start(),
                        matcher.end(),
                        content.substring(matcher.start(), matcher.end()),
                        rule.replacement);
            }
        }
        return null;
    }

    private static String casualWordReplacement(String token) {
        switch (token) {
            case "estou": return "tô";
            case "está": return "tá";
            case "para": return "pra";
            case "você": return "cê";
            default: return null;
        }
    }

    private static String grammaticalWordReplacement(String token) {
        switch (token) {
            case "to":
            case "tô": return "estou";
            case "ta":
            case "tá": return "está";
            case "cê": return "você";
            case "pra": return "para";
            case "pro": return "para o";
            case "pq": return "porque";
            case "q": return "que";
            case "tb":
            case "tbm": return "também";
            default: return null;
        }
    }

    private static String refinedWordReplacement(String token) {
        switch (token) {
            case "mto":
            case "mt": return "muito";
            case "dps": return "depois";
            case "hj": return "hoje";
            case "agr": return "agora";
            case "qnd": return "quando";
            case "blz": return "tudo certo";
            case "vlw": return "agradeço";
            default: return null;
        }
    }

    /** Applies lowercase, Title Case, or ALL CAPS from the shortcut to its expansion. */
    static String adjustCase(String source, String replacement) {
        if (source == null || source.isEmpty() || replacement == null || replacement.isEmpty()) {
            return replacement;
        }

        String lower = source.toLowerCase(Locale.ROOT);
        int letterCount = 0;
        boolean allLettersUpper = true;
        int firstLetter = -1;
        boolean restLower = true;

        for (int offset = 0; offset < source.length();) {
            int cp = source.codePointAt(offset);
            if (Character.isLetter(cp)) {
                letterCount++;
                if (!Character.isUpperCase(cp) && !Character.isTitleCase(cp)) {
                    allLettersUpper = false;
                }
                if (firstLetter < 0) {
                    firstLetter = cp;
                } else if (Character.isUpperCase(cp) || Character.isTitleCase(cp)) {
                    restLower = false;
                }
            }
            offset += Character.charCount(cp);
        }

        // A single capital letter is usually Gboard's sentence auto-capitalization,
        // not Caps Lock. Require at least two uppercase letters for ALL CAPS.
        if (letterCount > 1 && allLettersUpper) {
            return replacement.toUpperCase(Locale.ROOT);
        }
        if (source.equals(lower)) return replacement.toLowerCase(Locale.ROOT);

        if (firstLetter >= 0
                && (Character.isUpperCase(firstLetter) || Character.isTitleCase(firstLetter))
                && restLower) {
            String value = replacement.toLowerCase(Locale.ROOT);
            int cp = value.codePointAt(0);
            return new String(Character.toChars(Character.toUpperCase(cp)))
                    + value.substring(Character.charCount(cp));
        }
        return replacement;
    }

    static String writingModeDescription(String mode) {
        if ("grammatical".equals(mode)) {
            return "Normaliza tô/tá/pra e corrige concordâncias simples, como “a gente vamos” → “a gente vai”.";
        }
        if ("refined".equals(mode)) {
            return "Aplica as regras gramaticais e padroniza abreviações como mto, dps, hj e agr.";
        }
        return "Converte formas neutras em coloquiais: estou → tô, está → tá, para → pra e você → cê.";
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


    /**
     * Compiles a user-authored declarative module. Each non-empty line is:
     * regular-expression => replacement
     * This intentionally does not execute Java, JavaScript, or shell code.
     */
    static CustomModule compileModule(String title, String code) {
        String cleanTitle = title == null ? "" : title.trim();
        if (cleanTitle.isEmpty() || cleanTitle.length() > 48) {
            throw new IllegalArgumentException("O título deve ter entre 1 e 48 caracteres.");
        }
        if (code == null || code.trim().isEmpty() || code.length() > 4096) {
            throw new IllegalArgumentException("O código deve conter regras e ter até 4096 caracteres.");
        }

        List<CustomRule> compiled = new ArrayList<>();
        String[] lines = code.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i] == null ? "" : lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (compiled.size() >= 40) {
                throw new IllegalArgumentException("Cada módulo aceita no máximo 40 regras.");
            }
            int separator = line.indexOf("=>");
            if (separator <= 0 || separator >= line.length() - 2) {
                throw new IllegalArgumentException("Linha " + (i + 1) + ": use padrão => substituição.");
            }

            String expression = line.substring(0, separator).trim();
            String replacement = line.substring(separator + 2).trim();
            if (expression.isEmpty() || expression.length() > 160 || replacement.isEmpty()
                    || replacement.length() > 200) {
                throw new IllegalArgumentException("Linha " + (i + 1) + ": padrão ou substituição inválidos.");
            }
            if (expression.contains("(?<=") || expression.contains("(?<!")
                    || expression.matches(".*\\\\[1-9].*")
                    || Pattern.compile("\\\\([^)]*[+*][^)]*\\\\)[+*{]").matcher(expression).find()) {
                throw new IllegalArgumentException("Linha " + (i + 1)
                        + ": lookbehind, referências retroativas e quantificadores aninhados não são permitidos.");
            }
            try {
                compiled.add(new CustomRule(
                        Pattern.compile(expression, REGEX_FLAGS),
                        replacement));
            } catch (RuntimeException error) {
                throw new IllegalArgumentException("Expressão inválida na linha " + (i + 1) + ": "
                        + error.getMessage());
            }
        }
        if (compiled.isEmpty()) {
            throw new IllegalArgumentException("O módulo não contém nenhuma regra válida.");
        }
        return new CustomModule(cleanTitle, compiled);
    }

    /**
     * Modules are evaluated only when text ends with a real separator.
     * A rule must match the very end of the text before that separator.
     */
    static ModuleCandidate findModuleCandidate(String text, List<CustomModule> modules) {
        if (text == null || text.isEmpty() || modules == null || modules.isEmpty()
                || !hasTrailingSeparator(text)) {
            return null;
        }

        int end = text.length();
        while (end > 0) {
            int cp = text.codePointBefore(end);
            if (!isSeparatorCodePoint(cp)) break;
            end -= Character.charCount(cp);
        }
        if (end == 0) return null;
        String content = text.substring(0, end);

        for (CustomModule module : modules) {
            if (module == null || module.rules == null) continue;
            for (CustomRule rule : module.rules) {
                try {
                    Matcher matcher = rule.pattern.matcher(content);
                    if (!matcher.find() || matcher.end() != content.length()) continue;
                    int start = matcher.start();
                    if (start >= content.length()
                            || !isWordCodePoint(content.codePointAt(start))
                            || (start > 0 && isWordCodePoint(content.codePointBefore(start)))) {
                        continue;
                    }
                    String source = content.substring(start);
                    String replaced = matcher.replaceFirst(rule.replacement);
                    String replacement = replaced.substring(start);
                    if (!source.equals(replacement)) {
                        return new ModuleCandidate(start, end, source, replacement);
                    }
                } catch (RuntimeException ignored) {
                    // A malformed replacement reference skips this rule without touching user text.
                }
            }
        }
        return null;
    }

    static boolean hasTrailingSeparator(CharSequence text) {
        if (text == null || text.length() == 0) return false;
        int cp = Character.codePointBefore(text, text.length());
        return isSeparatorCodePoint(cp);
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
