package app.keyboard.layout.runtime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Runtime for exact-token Portuguese shortcut expansion and writing profiles. */
public final class ShortcutExpansionRuntime {
    private static final String TAG = "GboardShortcutExpansion";
    private static final String PREFS_SUFFIX = "_preferences";
    private static final String ENABLED_KEY = "shortcut_expansion_enabled";
    private static final String MAPPINGS_KEY = "shortcut_mappings";
    private static final String MODE_KEY = "shortcut_writing_mode";
    private static final String CATEGORY_KEY = "gboard_custom_shortcuts_category";
    private static final String LIST_KEY = "gboard_custom_shortcuts_list";
    private static final String MANAGE_KEY = "gboard_custom_shortcuts_manage";
    private static final String MODE_PREF_KEY = "gboard_custom_shortcuts_mode";
    private static final String MODULES_KEY = "shortcut_writing_modules_v1";
    private static final String MODULE_ADD_KEY = "gboard_custom_writing_module_add";
    private static final String MODULE_MANAGE_KEY = "gboard_custom_writing_module_manage";
    private static final int CONTEXT_WINDOW = 256;

    private static final String MODE_CASUAL = "casual";
    private static final String MODE_GRAMMATICAL = "grammatical";
    private static final String MODE_REFINED = "refined";

    private static volatile Map<String, String> shortcutCache;
    private static volatile String shortcutCacheMode;
    private static volatile String moduleCacheSource;
    private static volatile List<ShortcutExpansionRules.CustomModule> moduleCache;
    private static volatile WeakReference<AlertDialog> activeSettingsDialog = new WeakReference<>(null);
    private static volatile WeakReference<Context> settingsContext = new WeakReference<>(null);

    private ShortcutExpansionRuntime() {}

    /**
     * Runs only after Gboard has completed InputConnection.commitText.
     * The complete token is read back from the editor, so a suffix of a
     * committed suggestion can never be mistaken for a standalone shortcut.
     */
    public static void expandAfterCommit(Object connectionObject, CharSequence texto) {
        if (!(connectionObject instanceof InputConnection) || texto == null || texto.length() == 0) {
            return;
        }
        if (isSettingsDialogShowing()) return;

        String inserted = texto.toString();
        boolean hasSeparator = ShortcutExpansionRules.hasTrailingSeparator(inserted);
        Log.i(TAG, "KEY_COMMIT route=Lpdd.f text='" + inserted
                + "' trailingSeparator=" + hasSeparator);
        if (!hasSeparator) return;
        if (ShortcutExpansionRules.isSeparatorOnly(inserted) && inserted.length() > 1) return;

        InputConnection connection = (InputConnection) connectionObject;
        try {
            Context context = activeContext();
            if (context == null || !isExpansionEnabled(context)) return;

            CharSequence before = connection.getTextBeforeCursor(CONTEXT_WINDOW, 0);
            if (before == null || before.length() == 0) return;

            String textBefore = before.toString();
            // The hook is placed after commitText. Confirm that the committed
            // argument is now present at the cursor before touching editor text.
            if (!textBefore.endsWith(inserted)) return;

            CharSequence selected = connection.getSelectedText(0);
            if (selected != null && selected.length() > 0) return;

            int fim = textBefore.length();
            int sep = fim;
            while (sep > 0) {
                int cp = textBefore.codePointBefore(sep);
                if (!ShortcutExpansionRules.isSeparatorCodePoint(cp)) break;
                sep -= Character.charCount(cp);
            }
            if (sep == fim || sep == 0) return;
            if (sep < fim - inserted.length()) return;

            int ini = sep;
            while (ini > 0) {
                int cp = textBefore.codePointBefore(ini);
                if (!ShortcutExpansionRules.isWordCodePoint(cp)) break;
                ini -= Character.charCount(cp);
            }
            if (ini == sep) return;
            if (ini == 0 && fim >= CONTEXT_WINDOW) {
                // The start may be a truncated middle of a longer token.
                return;
            }

            String token = textBefore.substring(ini, sep);
            String replacement = getShortcuts(context).get(token.toLowerCase(Locale.ROOT));
            int replaceStart = -1;

            if (replacement != null && !replacement.trim().isEmpty()) {
                replaceStart = ini;
                replacement = ShortcutExpansionRules.adjustCase(token, replacement);
            } else {
                ShortcutExpansionRules.ModuleCandidate module =
                        ShortcutExpansionRules.findModuleCandidate(textBefore, getCustomModules(context));
                if (module != null && module.end == sep
                        && (module.start == 0
                            || !ShortcutExpansionRules.isWordCodePoint(
                                    textBefore.codePointBefore(module.start)))
                        && (module.start != 0 || fim < CONTEXT_WINDOW)) {
                    replaceStart = module.start;
                    replacement = module.replacement;
                } else {
                    ShortcutExpansionRules.ToneCandidate tone =
                            ShortcutExpansionRules.findWritingToneCandidate(textBefore, getWritingMode(context));
                    if (tone != null && tone.end == sep
                            && (tone.start == 0
                                || !ShortcutExpansionRules.isWordCodePoint(
                                        textBefore.codePointBefore(tone.start)))
                            && (tone.start != 0 || fim < CONTEXT_WINDOW)) {
                        replaceStart = tone.start;
                        replacement = ShortcutExpansionRules.adjustCase(tone.source, tone.replacement);
                    }
                }
            }

            if (replaceStart < 0 || replacement == null || replacement.isEmpty()) return;

            String trailingSeparators = textBefore.substring(sep, fim);
            String restoreOnFailure = textBefore.substring(replaceStart);
            String finalText = replacement + trailingSeparators;
            int deleteCodePoints = restoreOnFailure.codePointCount(0, restoreOnFailure.length());
            if (deleteCodePoints <= 0) return;

            connection.beginBatchEdit();
            try {
                boolean deleted = connection.deleteSurroundingTextInCodePoints(deleteCodePoints, 0);
                if (!deleted) {
                    Log.w(TAG, "InputConnection refused deletion of a complete shortcut/rule match.");
                    return;
                }
                boolean committed = connection.commitText(finalText, 1);
                if (!committed) {
                    // Best-effort rollback: do not leave the original token deleted.
                    connection.commitText(restoreOnFailure, 1);
                    Log.w(TAG, "InputConnection refused the replacement commit.");
                }
            } finally {
                connection.endBatchEdit();
            }
        } catch (Throwable error) {
            Log.w(TAG, "Post-commit shortcut expansion skipped.", error);
        }
    }

    /**
     * Suggestion selection is a separate Gboard path from ordinary typing.
     * Lpcr.run reaches this method after committing a selected candidate.
     * Unlike expandAfterCommit, this path intentionally accepts a bare word,
     * but still checks the complete token around the cursor.
     */
    public static void expandAfterSuggestionCommit(Object connectionObject, CharSequence texto) {
        if (!(connectionObject instanceof InputConnection) || texto == null || texto.length() == 0) {
            return;
        }
        if (isSettingsDialogShowing()) return;

        // Gboard may commit a suggestion with surrounding spaces or punctuation.
        // Normalize only the outer separators; the remaining candidate must be
        // one complete word, never a suffix or a phrase.
        String inserted = texto.toString();
        int candidateStart = 0;
        int candidateEnd = inserted.length();
        while (candidateStart < candidateEnd) {
            int cp = inserted.codePointAt(candidateStart);
            if (!ShortcutExpansionRules.isSeparatorCodePoint(cp)) break;
            candidateStart += Character.charCount(cp);
        }
        while (candidateEnd > candidateStart) {
            int cp = inserted.codePointBefore(candidateEnd);
            if (!ShortcutExpansionRules.isSeparatorCodePoint(cp)) break;
            candidateEnd -= Character.charCount(cp);
        }
        if (candidateStart >= candidateEnd) {
            Log.i(TAG, "SUGGESTION_COMMIT skipped: empty candidate after separator trim");
            return;
        }
        String expectedToken = inserted.substring(candidateStart, candidateEnd);
        for (int offset = 0; offset < expectedToken.length();) {
            int cp = expectedToken.codePointAt(offset);
            if (!ShortcutExpansionRules.isWordCodePoint(cp)) {
                Log.i(TAG, "SUGGESTION_COMMIT skipped: candidate is not one word");
                return;
            }
            offset += Character.charCount(cp);
        }

        InputConnection connection = (InputConnection) connectionObject;
        try {
            Context context = activeContext();
            if (context == null || !isExpansionEnabled(context)) {
                Log.i(TAG, "SUGGESTION_COMMIT skipped: context unavailable or expansion disabled");
                return;
            }

            CharSequence before = connection.getTextBeforeCursor(CONTEXT_WINDOW, 0);
            if (before == null || before.length() == 0) {
                Log.i(TAG, "SUGGESTION_COMMIT skipped: no text before cursor");
                return;
            }

            CharSequence selected = connection.getSelectedText(0);
            if (selected != null && selected.length() > 0) {
                Log.i(TAG, "SUGGESTION_COMMIT skipped: editor still has a selection");
                return;
            }

            String textBefore = before.toString();
            int fim = textBefore.length();
            int sep = fim;
            while (sep > 0) {
                int cp = textBefore.codePointBefore(sep);
                if (!ShortcutExpansionRules.isSeparatorCodePoint(cp)) break;
                sep -= Character.charCount(cp);
            }
            if (sep == 0) return;

            int ini = sep;
            while (ini > 0) {
                int cp = textBefore.codePointBefore(ini);
                if (!ShortcutExpansionRules.isWordCodePoint(cp)) break;
                ini -= Character.charCount(cp);
            }
            if (ini == sep) return;
            if (ini == 0 && fim >= CONTEXT_WINDOW) {
                Log.i(TAG, "SUGGESTION_COMMIT skipped: left token boundary is outside context window");
                return;
            }

            String token = textBefore.substring(ini, sep);
            Log.i(TAG, "SUGGESTION_COMMIT candidate='" + expectedToken
                    + "' editorToken='" + token + "' trailingSeparator=" + (sep < fim));

            // Compare the selected candidate to the complete word in the editor.
            // This works whether commitText inserted "to", "to ", or " to ".
            // It also prevents rewriting an unrelated word ending in the same letters.
            if (!token.equalsIgnoreCase(expectedToken)) {
                Log.i(TAG, "SUGGESTION_COMMIT skipped: candidate and editor word differ");
                return;
            }

            String replacement = getShortcuts(context).get(token.toLowerCase(Locale.ROOT));
            Log.i(TAG, "SUGGESTION_COMMIT token='" + token
                    + "' exactMapping=" + (replacement != null));
            if (replacement == null || replacement.trim().isEmpty()) return;

            String adjusted = ShortcutExpansionRules.adjustCase(token, replacement);
            String trailingSeparators = textBefore.substring(sep, fim);
            String restoreOnFailure = textBefore.substring(ini);
            String finalText = adjusted + trailingSeparators;
            int deleteCodePoints = restoreOnFailure.codePointCount(0, restoreOnFailure.length());
            if (deleteCodePoints <= 0) return;

            connection.beginBatchEdit();
            try {
                boolean deleted = connection.deleteSurroundingTextInCodePoints(deleteCodePoints, 0);
                if (!deleted) {
                    Log.w(TAG, "Suggestion expansion could not delete the complete selected word.");
                    return;
                }
                boolean committed = connection.commitText(finalText, 1);
                if (!committed) {
                    connection.commitText(restoreOnFailure, 1);
                    Log.w(TAG, "Suggestion expansion commit was refused; original word restored.");
                } else {
                    Log.i(TAG, "SUGGESTION_COMMIT expanded exact word '" + token + "'");
                }
            } finally {
                connection.endBatchEdit();
            }
        } catch (Throwable error) {
            Log.w(TAG, "Post-suggestion expansion skipped.", error);
        }
    }

    private static Context applicationContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method method = activityThread.getDeclaredMethod("currentApplication");
            method.setAccessible(true);
            Object value = method.invoke(null);
            if (value instanceof Context) {
                Context context = ((Context) value).getApplicationContext();
                return context != null ? context : (Context) value;
            }
        } catch (Throwable error) {
            Log.w(TAG, "Gboard application context is not available.", error);
        }
        return null;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(context.getPackageName() + PREFS_SUFFIX, Context.MODE_PRIVATE);
    }

    private static boolean isExpansionEnabled(Context context) {
        return preferences(context).getBoolean(ENABLED_KEY, true);
    }

    private static String getWritingMode(Context context) {
        String mode = preferences(context).getString(MODE_KEY, MODE_CASUAL);
        if (MODE_GRAMMATICAL.equals(mode) || MODE_REFINED.equals(mode)) return mode;
        return MODE_CASUAL;
    }

    private static final String WORD_RULES_MIGRATION_KEY = "shortcut_word_rules_migrated_v1";

    private static LinkedHashMap<String, String> getStoredShortcuts(Context context) {
        SharedPreferences prefs = preferences(context);
        synchronized (ShortcutExpansionRuntime.class) {
            String raw = prefs.getString(MAPPINGS_KEY, null);
            LinkedHashMap<String, String> stored =
                    raw == null ? defaultMappings() : ShortcutExpansionRules.parseMappings(raw);

            if (!prefs.getBoolean(WORD_RULES_MIGRATION_KEY, false)) {
                LinkedHashMap<String, String> legacy = legacyWritingWordMappings();
                for (Map.Entry<String, String> entry : legacy.entrySet()) {
                    // Existing user entries always win over migrated defaults.
                    if (!stored.containsKey(entry.getKey())) {
                        stored.put(entry.getKey(), entry.getValue());
                    }
                }
                prefs.edit()
                        .putString(MAPPINGS_KEY, ShortcutExpansionRules.formatMappings(stored))
                        .putBoolean(WORD_RULES_MIGRATION_KEY, true)
                        .apply();
            }
            return stored;
        }
    }

    private static LinkedHashMap<String, String> legacyWritingWordMappings() {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        // Grammatical mode
        result.put("to", "estou");
        result.put("tô", "estou");
        result.put("ta", "está");
        result.put("tá", "está");
        result.put("cê", "você");
        result.put("pra", "para");
        result.put("pro", "para o");
        result.put("pq", "porque");
        result.put("q", "que");
        result.put("tb", "também");
        result.put("tbm", "também");
        // Casual mode
        result.put("estou", "tô");
        result.put("está", "tá");
        result.put("para", "pra");
        result.put("você", "cê");
        // Refined mode
        result.put("mto", "muito");
        result.put("mt", "muito");
        result.put("dps", "depois");
        result.put("hj", "hoje");
        result.put("agr", "agora");
        result.put("qnd", "quando");
        result.put("blz", "tudo certo");
        result.put("vlw", "agradeço");
        return result;
    }

    private static Map<String, String> getShortcuts(Context context) {
        String mode = getWritingMode(context);
        Map<String, String> cached = shortcutCache;
        if (cached != null && mode.equals(shortcutCacheMode)) return cached;

        synchronized (ShortcutExpansionRuntime.class) {
            if (shortcutCache == null || !mode.equals(shortcutCacheMode)) {
                LinkedHashMap<String, String> combined = getStoredShortcuts(context);
                shortcutCache = Collections.unmodifiableMap(combined);
                shortcutCacheMode = mode;
            }
            return shortcutCache;
        }
    }

    private static LinkedHashMap<String, String> defaultMappings() {
        LinkedHashMap<String, String> defaults = new LinkedHashMap<>();
        defaults.put("vc", "você");
        defaults.put("dnv", "de novo");
        return defaults;
    }

    private static void saveExpansionEnabled(Context context, boolean enabled) {
        try {
            preferences(context).edit().putBoolean(ENABLED_KEY, enabled).apply();
        } catch (Throwable error) {
            Log.w(TAG, "Could not save the shortcut-expansion setting.", error);
        }
    }

    private static void saveMappings(Context context, String raw) {
        try {
            LinkedHashMap<String, String> parsed = ShortcutExpansionRules.parseMappings(raw);
            preferences(context).edit()
                    .putString(MAPPINGS_KEY, ShortcutExpansionRules.formatMappings(parsed))
                    .apply();
            shortcutCache = null;
            shortcutCacheMode = null;
        } catch (Throwable error) {
            Log.w(TAG, "Could not save custom shortcuts.", error);
        }
    }


    private static JSONArray getStoredModules(Context context) {
        try {
            String raw = preferences(context).getString(MODULES_KEY, "[]");
            return new JSONArray(raw == null ? "[]" : raw);
        } catch (Throwable error) {
            Log.w(TAG, "Could not read custom writing modules.", error);
            return new JSONArray();
        }
    }

    private static void saveStoredModules(Context context, JSONArray modules) {
        try {
            preferences(context).edit()
                    .putString(MODULES_KEY, modules == null ? "[]" : modules.toString())
                    .apply();
        } catch (Throwable error) {
            Log.e(TAG, "Could not save custom writing modules.", error);
        }
        moduleCacheSource = null;
        moduleCache = null;
    }

    private static List<ShortcutExpansionRules.CustomModule> getCustomModules(Context context) {
        String raw = preferences(context).getString(MODULES_KEY, "[]");
        if (raw == null) raw = "[]";
        List<ShortcutExpansionRules.CustomModule> cached = moduleCache;
        if (cached != null && raw.equals(moduleCacheSource)) return cached;

        synchronized (ShortcutExpansionRuntime.class) {
            cached = moduleCache;
            if (cached != null && raw.equals(moduleCacheSource)) return cached;

            List<ShortcutExpansionRules.CustomModule> result = new ArrayList<>();
            JSONArray stored;
            try {
                stored = new JSONArray(raw);
            } catch (Throwable error) {
                Log.w(TAG, "Could not parse custom writing modules.", error);
                stored = new JSONArray();
            }

            int limit = Math.min(stored.length(), 30);
            for (int i = 0; i < limit; i++) {
                JSONObject item = stored.optJSONObject(i);
                if (item == null || !item.optBoolean("enabled", true)) continue;
                try {
                    result.add(ShortcutExpansionRules.compileModule(
                            item.optString("title", "Módulo " + (i + 1)),
                            item.optString("code", "")));
                } catch (Throwable error) {
                    Log.w(TAG, "Skipping invalid custom writing module at index " + i, error);
                }
            }
            moduleCacheSource = raw;
            moduleCache = Collections.unmodifiableList(result);
            return moduleCache;
        }
    }

    private static void saveWritingMode(Context context, String mode) {
        if (!MODE_CASUAL.equals(mode) && !MODE_GRAMMATICAL.equals(mode) && !MODE_REFINED.equals(mode)) {
            mode = MODE_CASUAL;
        }
        preferences(context).edit().putString(MODE_KEY, mode).apply();
        shortcutCache = null;
        shortcutCacheMode = null;
    }

    /** Adds the list, editor and automatic writing profile controls to Gboard Text correction. */
    public static void attachSettingsPreference(Object fragment, Object preferenceScreen) {
        if (fragment == null || preferenceScreen == null) return;
        if (!"com.google.android.apps.inputmethod.latin.preference.AutoCorrectionSettingsFragment"
                .equals(fragment.getClass().getName())) {
            return;
        }

        try {
            Context context = fragmentContext(fragment);
            if (context == null) {
                Log.w(TAG, "Text correction settings context is unavailable.");
                return;
            }

            settingsContext = new WeakReference<>(context);
            ClassLoader loader = fragment.getClass().getClassLoader();
            if (loader == null) loader = context.getClassLoader();
            Class<?> preferenceClass = Class.forName("androidx.preference.Preference", true, loader);
            Class<?> categoryClass = Class.forName("androidx.preference.PreferenceCategory", true, loader);

            // In this exact Gboard build, PreferenceGroup.l(CharSequence) is findPreference.
            Method findPreference = findMethod(preferenceScreen.getClass(), "l", CharSequence.class);
            if (findPreference == null) {
                throw new NoSuchMethodException("PreferenceGroup.l(CharSequence)");
            }
            if (findPreference.invoke(preferenceScreen, CATEGORY_KEY) != null) return;

            Object category = categoryClass.getConstructor(Context.class).newInstance(context);
            setPreference(category, "setKey", new Class<?>[]{String.class}, CATEGORY_KEY);
            setPreference(category, "setTitle", new Class<?>[]{CharSequence.class},
                    "Abreviações e modos de escrita");
            setPreference(category, "setSummary", new Class<?>[]{CharSequence.class},
                    "Lista de regras, expansão automática e perfil de escrita.");
            addPreference(preferenceScreen, preferenceClass, category);

            Class<?> switchClass = Class.forName("androidx.preference.SwitchPreferenceCompat", true, loader);
            Object enabled = switchClass.getConstructor(Context.class).newInstance(context);
            setPreference(enabled, "setKey", new Class<?>[]{String.class}, ENABLED_KEY);
            setPreference(enabled, "setTitle", new Class<?>[]{CharSequence.class},
                    "Ativar expansão automática");
            setPreference(enabled, "setSummary", new Class<?>[]{CharSequence.class},
                    "Expande palavras completas somente após espaço ou pontuação.");
            setPreference(enabled, "setChecked", new Class<?>[]{boolean.class}, isExpansionEnabled(context));
            installChangeListener(enabled, context);
            addPreference(category, preferenceClass, enabled);

            Object list = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(list, "setKey", new Class<?>[]{String.class}, LIST_KEY);
            setPreference(list, "setTitle", new Class<?>[]{CharSequence.class},
                    "Ver lista de abreviações");
            setPreference(list, "setSummary", new Class<?>[]{CharSequence.class},
                    "Mostra as regras ativas no modo selecionado.");
            installClickListener(list, context, "list");
            addPreference(category, preferenceClass, list);

            Object manage = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(manage, "setKey", new Class<?>[]{String.class}, MANAGE_KEY);
            setPreference(manage, "setTitle", new Class<?>[]{CharSequence.class},
                    "Editar ou remover abreviações");
            setPreference(manage, "setSummary", new Class<?>[]{CharSequence.class},
                    "Edite as regras existentes ou remova uma linha para excluir.");
            installClickListener(manage, context, "manage");
            addPreference(category, preferenceClass, manage);

            Object moduleAdd = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(moduleAdd, "setKey", new Class<?>[]{String.class}, MODULE_ADD_KEY);
            setPreference(moduleAdd, "setTitle", new Class<?>[]{CharSequence.class},
                    "Adicionar módulo personalizado");
            setPreference(moduleAdd, "setSummary", new Class<?>[]{CharSequence.class},
                    "Crie um módulo com título e código próprio de reconhecimento de padrões.");
            installClickListener(moduleAdd, context, "module_add");
            addPreference(category, preferenceClass, moduleAdd);

            Object moduleManage = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(moduleManage, "setKey", new Class<?>[]{String.class}, MODULE_MANAGE_KEY);
            setPreference(moduleManage, "setTitle", new Class<?>[]{CharSequence.class},
                    "Gerenciar módulos personalizados");
            setPreference(moduleManage, "setSummary", new Class<?>[]{CharSequence.class},
                    "Edite título e código, ative, pause ou remova módulos.");
            installClickListener(moduleManage, context, "module_manage");
            addPreference(category, preferenceClass, moduleManage);

            Object mode = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(mode, "setKey", new Class<?>[]{String.class}, MODE_PREF_KEY);
            setPreference(mode, "setTitle", new Class<?>[]{CharSequence.class},
                    "Modo automático de escrita");
            setPreference(mode, "setSummary", new Class<?>[]{CharSequence.class},
                    modeSummary(getWritingMode(context)));
            installClickListener(mode, context, "mode");
            addPreference(category, preferenceClass, mode);

            Log.i(TAG, "Shortcut list, editor and writing modes attached to Gboard Text correction.");
        } catch (Throwable error) {
            Log.e(TAG, "Could not add shortcut controls to Text correction.", error);
        }
    }

    private static Context fragmentContext(Object fragment) {
        try {
            // Confirmed in the previous working MPP: CommonPreferenceFragment inherits Lad.x().
            Method getGboardContext = findMethod(fragment.getClass(), "x");
            if (getGboardContext != null) {
                Object context = getGboardContext.invoke(fragment);
                if (context instanceof Context) return (Context) context;
            }
            Method getContext = findMethod(fragment.getClass(), "getContext");
            if (getContext != null) {
                Object context = getContext.invoke(fragment);
                if (context instanceof Context) return (Context) context;
            }
            Method getActivity = findMethod(fragment.getClass(), "getActivity");
            if (getActivity != null) {
                Object context = getActivity.invoke(fragment);
                if (context instanceof Context) return (Context) context;
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not get the Text correction settings context.", error);
        }
        return null;
    }

    private static boolean containsPreference(Object screen, String key) {
        try {
            Method find = findMethod(screen.getClass(), "l", CharSequence.class);
            return find != null && find.invoke(screen, key) != null;
        } catch (Throwable error) {
            Log.w(TAG, "Could not look up existing Gboard preference " + key, error);
            return false;
        }
    }

    private static void addPreference(Object group, Class<?> preferenceClass, Object preference) throws Exception {
        Method add = findMethod(group.getClass(), "an", preferenceClass);
        if (add == null) throw new NoSuchMethodException("PreferenceGroup.an(Preference)");
        add.invoke(group, preference);
    }

    private static void installChangeListener(Object preference, Context context) throws Exception {
        // This Gboard build R8-renames AndroidX's listener interface to chp
        // and stores it in Preference.n. These are the names used by the old working MPP.
        Class<?> listenerType = Class.forName("chp");
        Object listener = Proxy.newProxyInstance(
                listenerType.getClassLoader(),
                new Class<?>[]{listenerType},
                (proxy, method, args) -> {
                    if ("i".equals(method.getName()) && args != null && args.length == 1) {
                        saveExpansionEnabled(context, Boolean.TRUE.equals(args[0]));
                        return Boolean.TRUE;
                    }
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length == 1 && proxy == args[0];
                    if ("toString".equals(method.getName())) return "GboardShortcutEnabledChangeListener";
                    return Boolean.FALSE;
                });
        Field field = findField(preference.getClass(), "n");
        if (field == null) throw new NoSuchFieldException("Preference.n (OnPreferenceChangeListener)");
        field.set(preference, listener);
    }

    private static void installClickListener(Object preference, Context context, String action) throws Exception {
        // This Gboard build R8-renames AndroidX's click interface to chq
        // and stores the callback in Preference.o. The old MPP used this exact hook.
        Class<?> listenerType = Class.forName("chq");
        Object listener = Proxy.newProxyInstance(
                listenerType.getClassLoader(),
                new Class<?>[]{listenerType},
                (proxy, method, args) -> {
                    if ("b".equals(method.getName())) {
                        Context active = settingsContext.get();
                        Context target = active != null ? active : context;
                        if ("list".equals(action)) openListDialog(target);
                        else if ("mode".equals(action)) openModePicker(target, preference);
                        else if ("module_add".equals(action)) openModuleEditor(target, -1);
                        else if ("module_manage".equals(action)) openModuleManagerDialog(target);
                        else openEditor(target);
                        return Boolean.TRUE;
                    }
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length == 1 && proxy == args[0];
                    if ("toString".equals(method.getName())) return "GboardShortcutPreferenceClickListener";
                    return Boolean.FALSE;
                });
        Field field = findField(preference.getClass(), "o");
        if (field == null) throw new NoSuchFieldException("Preference.o (OnPreferenceClickListener)");
        field.set(preference, listener);
    }

    private static Object proxyObjectMethod(Object proxy, Method method, Object[] args) {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "toString": return "GboardShortcutPreferenceListener";
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return args != null && args.length == 1 && proxy == args[0];
                default: return null;
            }
        }
        return null;
    }

    /**
     * An editor dialog pauses expansion only while the actual dialog and its
     * decor view are both visible.
     */
    private static boolean isSettingsDialogShowing() {
        AlertDialog dialog = activeSettingsDialog.get();
        if (dialog == null) return false;
        try {
            if (!dialog.isShowing()) {
                clearSettingsDialogReference(dialog);
                return false;
            }
            android.view.Window window = dialog.getWindow();
            View decor = window == null ? null : window.getDecorView();
            if (decor == null || !decor.isShown()) {
                clearSettingsDialogReference(dialog);
                return false;
            }
            return true;
        } catch (Throwable error) {
            clearSettingsDialogReference(dialog);
            Log.w(TAG, "Could not inspect the active settings dialog.", error);
            return false;
        }
    }

    private static void trackSettingsDialog(AlertDialog dialog) {
        if (dialog == null) return;
        activeSettingsDialog = new WeakReference<>(dialog);
        dialog.setOnDismissListener(d -> clearSettingsDialogReference(dialog));

        // The window's attached decor retains the dialog only while shown.
        try {
            android.view.Window window = dialog.getWindow();
            View decor = window == null ? null : window.getDecorView();
            if (decor != null) {
                View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(View view) {}

                    @Override
                    public void onViewDetachedFromWindow(View view) {
                        view.removeOnAttachStateChangeListener(this);
                        clearSettingsDialogReference(dialog);
                    }
                };
                decor.addOnAttachStateChangeListener(listener);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not observe the settings dialog window.", error);
        }
    }

    private static void clearSettingsDialogReference(AlertDialog expected) {
        if (expected == null || activeSettingsDialog.get() == expected) {
            activeSettingsDialog = new WeakReference<>(null);
        }
    }

    private static void clearSettingsDialogReference() {
        activeSettingsDialog = new WeakReference<>(null);
    }

    private static String formatMappingsAlphabetically(Map<String, String> mappings) {
        List<Map.Entry<String, String>> entries = new ArrayList<>(mappings.entrySet());
        Collator collator = Collator.getInstance(new Locale("pt", "BR"));
        // SECONDARY compares accents but ignores upper/lower case.
        collator.setStrength(Collator.SECONDARY);
        entries.sort((left, right) -> collator.compare(left.getKey(), right.getKey()));

        LinkedHashMap<String, String> sorted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : entries) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        return ShortcutExpansionRules.formatMappings(sorted);
    }

    private static void openListDialog(Context context) {
        if (context == null || isSettingsDialogShowing()) return;
        try {
            String mappings = formatMappingsAlphabetically(getShortcuts(context));
            String value = "Abreviações personalizadas:\n" + mappings
                    + "\n\nRegras do perfil selecionado:\n"
                    + ShortcutExpansionRules.writingModeDescription(getWritingMode(context));
            if (mappings.trim().isEmpty()) {
                value = "Nenhuma abreviação personalizada cadastrada.\n\n"
                        + ShortcutExpansionRules.writingModeDescription(getWritingMode(context));
            }
            TextView body = new TextView(context);
            body.setText(value);
            body.setTextIsSelectable(true);
            body.setTextSize(14);
            body.setPadding(24, 20, 24, 20);
            ScrollView scroll = new ScrollView(context);
            scroll.addView(body);
            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle("Lista de abreviações")
                    .setView(scroll)
                    .setPositiveButton("Fechar", null)
                    .create();
            trackSettingsDialog(dialog);
                        dialog.show();
        } catch (Throwable error) {
            clearSettingsDialogReference();
            Log.e(TAG, "Could not open the shortcut list.", error);
        }
    }

    private static String modeSummary(String mode) {
        return ShortcutExpansionRules.writingModeDescription(mode);
    }

    private static void openModePicker(Context context, Object preference) {
        if (context == null || isSettingsDialogShowing()) return;
        try {
            String[] labels = {"Casual", "Gramatical", "Refinado"};
            String[] values = {MODE_CASUAL, MODE_GRAMMATICAL, MODE_REFINED};
            int selected = 0;
            String current = getWritingMode(context);
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(current)) selected = i;
            }

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle("Modo automático de escrita")
                    .setSingleChoiceItems(labels, selected, (d, which) -> {
                        saveWritingMode(context, values[which]);
                        setPreference(preference, "setSummary",
                                new Class<?>[]{CharSequence.class}, modeSummary(values[which]));
                        Toast.makeText(context, "Modo " + labels[which] + " ativado", Toast.LENGTH_SHORT).show();
                        d.dismiss();
                    })
                    .setNegativeButton("Cancelar", null)
                    .create();
            trackSettingsDialog(dialog);
                        dialog.show();
        } catch (Throwable error) {
            clearSettingsDialogReference();
            Log.e(TAG, "Could not open the writing-mode selector.", error);
        }
    }

    private static void openEditor(Context context) {
        if (context == null || isSettingsDialogShowing()) return;
        try {
            EditText editor = new EditText(context);
            editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            editor.setSingleLine(false);
            editor.setMinLines(5);
            editor.setMaxLines(12);
            editor.setText(ShortcutExpansionRules.formatMappings(getStoredShortcuts(context)));
            editor.setHint("vc = você\ndnv = de novo\nmais = regras");
            editor.setSelection(editor.length());

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle("Gerenciar abreviações")
                    .setMessage("Uma regra por linha: abreviação = texto completo. Para remover uma regra, apague a linha correspondente.")
                    .setView(editor)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Salvar", (d, which) -> {
                        saveMappings(context, editor.getText().toString());
                        Toast.makeText(context, "Abreviações salvas", Toast.LENGTH_SHORT).show();
                    })
                    .create();
            trackSettingsDialog(dialog);
                        dialog.show();
        } catch (Throwable error) {
            clearSettingsDialogReference();
            Log.e(TAG, "Could not open the custom shortcut editor.", error);
        }
    }


    private static void openModuleEditor(Context context, int editingIndex) {
        if (context == null || isSettingsDialogShowing()) return;
        try {
            JSONArray stored = getStoredModules(context);
            JSONObject previous = editingIndex >= 0 ? stored.optJSONObject(editingIndex) : null;
            String oldTitle = previous == null ? "" : previous.optString("title", "");
            String oldCode = previous == null ? "" : previous.optString("code", "");
            boolean oldEnabled = previous == null || previous.optBoolean("enabled", true);

            LinearLayout fields = new LinearLayout(context);
            fields.setOrientation(LinearLayout.VERTICAL);
            fields.setPadding(24, 8, 24, 4);

            EditText title = new EditText(context);
            title.setSingleLine(true);
            title.setHint("Título do módulo (ex.: Cartas antigas do Brasil)");
            title.setText(oldTitle);
            fields.addView(title, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            EditText code = new EditText(context);
            code.setSingleLine(false);
            code.setMinLines(7);
            code.setMaxLines(14);
            code.setTextSize(13);
            code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            code.setHint("(?i)\\b(você|cê)\\b => vossa mercê\n(?i)\\b(oi|olá)\\b => salve");
            code.setText(oldCode);
            fields.addView(code, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            Switch enabled = new Switch(context);
            enabled.setText("Módulo ativado");
            enabled.setChecked(oldEnabled);
            fields.addView(enabled, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            AlertDialog.Builder builder = new AlertDialog.Builder(context)
                    .setTitle(editingIndex >= 0 ? "Editar módulo personalizado" : "Adicionar módulo personalizado")
                    .setMessage("Uma regra por linha: expressão regular => substituição. O módulo só atua depois de espaço ou pontuação. Use $1, $2 etc. para reutilizar grupos capturados. Não é código Java executável.")
                    .setView(fields)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Salvar", null);
            if (editingIndex >= 0) builder.setNeutralButton("Excluir", null);

            AlertDialog dialog = builder.create();
            trackSettingsDialog(dialog);
                        dialog.show();

            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String cleanTitle = title.getText().toString().trim();
                String cleanCode = code.getText().toString();
                try {
                    ShortcutExpansionRules.compileModule(cleanTitle, cleanCode);
                } catch (Throwable error) {
                    Toast.makeText(context, error.getMessage() == null
                            ? "Revise o título e o código do módulo." : error.getMessage(),
                            Toast.LENGTH_LONG).show();
                    return;
                }

                JSONArray current = getStoredModules(context);
                if (editingIndex < 0 && current.length() >= 30) {
                    Toast.makeText(context, "Limite de 30 módulos atingido.", Toast.LENGTH_LONG).show();
                    return;
                }
                JSONObject saved = new JSONObject();
                try {
                    saved.put("title", cleanTitle);
                    saved.put("code", cleanCode);
                    saved.put("enabled", enabled.isChecked());
                    if (editingIndex >= 0 && editingIndex < current.length()) {
                        current.put(editingIndex, saved);
                    } else {
                        current.put(saved);
                    }
                } catch (Throwable error) {
                    Toast.makeText(context, "Não foi possível salvar o módulo.", Toast.LENGTH_LONG).show();
                    return;
                }
                saveStoredModules(context, current);
                Toast.makeText(context, "Módulo salvo.", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            });

            if (editingIndex >= 0) {
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
                    JSONArray current = getStoredModules(context);
                    JSONArray kept = new JSONArray();
                    for (int i = 0; i < current.length(); i++) {
                        if (i != editingIndex) kept.put(current.opt(i));
                    }
                    saveStoredModules(context, kept);
                    Toast.makeText(context, "Módulo removido.", Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                });
            }
        } catch (Throwable error) {
            clearSettingsDialogReference();
            Log.e(TAG, "Could not open the custom writing-module editor.", error);
        }
    }

    private static void openModuleManagerDialog(Context context) {
        if (context == null || isSettingsDialogShowing()) return;
        try {
            JSONArray modules = getStoredModules(context);
            if (modules.length() == 0) {
                AlertDialog emptyDialog = new AlertDialog.Builder(context)
                        .setTitle("Módulos personalizados")
                        .setMessage("Nenhum módulo cadastrado. Use “Adicionar módulo personalizado” para criar o primeiro.")
                        .setPositiveButton("Fechar", null)
                        .create();
                trackSettingsDialog(emptyDialog);
                emptyDialog.show();
                return;
            }

            String[] labels = new String[modules.length()];
            for (int i = 0; i < modules.length(); i++) {
                JSONObject item = modules.optJSONObject(i);
                String title = item == null ? "Módulo " + (i + 1) : item.optString("title", "Módulo " + (i + 1));
                boolean active = item == null || item.optBoolean("enabled", true);
                labels[i] = title + (active ? "  •  Ativado" : "  •  Pausado");
            }

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle("Gerenciar módulos personalizados")
                    .setItems(labels, (d, which) -> {
                        d.dismiss();
                        new Handler(Looper.getMainLooper()).post(() -> openModuleEditor(context, which));
                    })
                    .setNegativeButton("Fechar", null)
                    .create();
            trackSettingsDialog(dialog);
                        dialog.show();
        } catch (Throwable error) {
            clearSettingsDialogReference();
            Log.e(TAG, "Could not open the custom writing-module list.", error);
        }
    }

    private static void setPreference(Object preference, String name, Class<?>[] parameters, Object value) {
        String obfuscated;
        if ("setKey".equals(name)) obfuscated = "P";
        else if ("setTitle".equals(name)) obfuscated = "V";
        else if ("setSummary".equals(name)) obfuscated = "n";
        else if ("setChecked".equals(name)) obfuscated = "k";
        else throw new IllegalArgumentException("Unsupported preference setter: " + name);
        try {
            Method method = findMethod(preference.getClass(), obfuscated, parameters);
            if (method == null) throw new NoSuchMethodException(
                    preference.getClass().getName() + "." + obfuscated);
            method.invoke(preference, value);
        } catch (Throwable error) {
            throw new IllegalStateException("Could not set Gboard preference property " + name, error);
        }
    }

    private static Object invoke(Object target, String name, Class<?>[] parameters) {
        if (target == null) return null;
        try {
            Method method = findMethod(target.getClass(), name, parameters);
            if (method == null) return null;
            return method.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable error) {
                Log.w(TAG, "Could not access preference field " + name, error);
                return null;
            }
        }
        return null;
    }

    private static Context activeContext() {
        Context context = settingsContext.get();
        return context != null ? context : applicationContext();
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... parameters) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable error) {
                Log.w(TAG, "Could not access method " + name, error);
                return null;
            }
        }
        return null;
    }
}