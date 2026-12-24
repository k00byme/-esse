package app.keyboard.layout.runtime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.text.InputType;
import android.util.Log;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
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
    private static final int CONTEXT_WINDOW = 256;

    private static final String MODE_CASUAL = "casual";
    private static final String MODE_GRAMMATICAL = "grammatical";
    private static final String MODE_REFINED = "refined";

    private static volatile Map<String, String> shortcutCache;
    private static volatile String shortcutCacheMode;
    private static volatile boolean settingsDialogVisible;

    private ShortcutExpansionRuntime() {}

    /**
     * Called before Gboard's InputConnectionUtil.commitText.
     *
     * A bare word is NEVER expanded at this hook: Gboard also uses commitText
     * for ordinary key input. Expansion is allowed only when the same commit
     * contains a trailing separator, or when a separator-only commit arrives
     * after the complete word is already before the cursor.
     */
    public static CharSequence expandBeforeCommit(Object connectionObject, CharSequence incoming) {
        if (!(connectionObject instanceof InputConnection) || incoming == null || incoming.length() == 0) {
            return incoming;
        }
        if (settingsDialogVisible) return incoming;

        InputConnection connection = (InputConnection) connectionObject;
        try {
            Context context = applicationContext();
            if (context == null || !isExpansionEnabled(context)) return incoming;

            Map<String, String> mappings = getShortcuts(context);
            if (mappings.isEmpty()) return incoming;
            String committed = incoming.toString();

            // A suggestion may be committed together with its trailing space.
            // This path still requires a real separator after the entire token.
            ShortcutExpansionRules.Candidate sameCommit =
                    ShortcutExpansionRules.findTrailingWordCandidate(committed, mappings);
            if (sameCommit != null) {
                String replacement = ShortcutExpansionRules.adjustCase(
                        sameCommit.token, sameCommit.replacement);
                return committed.substring(0, sameCommit.start)
                        + replacement + committed.substring(sameCommit.end);
            }

            // Ordinary character commits such as "m", "d" or "s" stop here.
            // Only an actual space/punctuation commit can inspect text before the cursor.
            if (!ShortcutExpansionRules.isSeparatorOnly(committed)) return incoming;

            CharSequence selected = connection.getSelectedText(0);
            if (selected != null && selected.length() > 0) return incoming;

            CharSequence before = connection.getTextBeforeCursor(CONTEXT_WINDOW, 0);
            if (before == null || before.length() == 0) return incoming;

            String textBefore = before.toString();
            int tokenEnd = textBefore.length();
            int tokenStart = tokenEnd;
            while (tokenStart > 0) {
                int cp = textBefore.codePointBefore(tokenStart);
                if (!ShortcutExpansionRules.isWordCodePoint(cp)) break;
                tokenStart -= Character.charCount(cp);
            }
            if (tokenStart == tokenEnd) return incoming;
            if (tokenStart == 0 && textBefore.length() >= CONTEXT_WINDOW) {
                // The left edge may be a truncated middle of a longer word.
                return incoming;
            }

            String token = textBefore.substring(tokenStart, tokenEnd);
            String replacement = mappings.get(token.toLowerCase(Locale.ROOT));
            if (replacement == null || replacement.trim().isEmpty()) return incoming;

            String adjusted = ShortcutExpansionRules.adjustCase(token, replacement);
            if (adjusted.equals(token)) return incoming;

            int codePointLength = token.codePointCount(0, token.length());
            boolean deleted = connection.deleteSurroundingTextInCodePoints(codePointLength, 0);
            if (!deleted) {
                Log.w(TAG, "InputConnection refused deletion of a complete shortcut.");
                return incoming;
            }
            return adjusted + committed;
        } catch (Throwable error) {
            Log.w(TAG, "Shortcut expansion skipped; native commit remains unchanged.", error);
            return incoming;
        }
    }

    /** Second settings entry point, used by the concrete Gboard Text correction fragment. */
    public static void attachSettingsPreferenceFromFragment(Object fragment) {
        Object screen = invoke(fragment, "getPreferenceScreen", new Class<?>[0]);
        attachSettingsPreference(fragment, screen);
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

    private static Map<String, String> getStoredShortcuts(Context context) {
        SharedPreferences prefs = preferences(context);
        String raw = prefs.getString(MAPPINGS_KEY, null);
        return raw == null ? defaultMappings() : ShortcutExpansionRules.parseMappings(raw);
    }

    private static Map<String, String> getShortcuts(Context context) {
        String mode = getWritingMode(context);
        Map<String, String> cached = shortcutCache;
        if (cached != null && mode.equals(shortcutCacheMode)) return cached;

        synchronized (ShortcutExpansionRuntime.class) {
            if (shortcutCache == null || !mode.equals(shortcutCacheMode)) {
                LinkedHashMap<String, String> combined = builtInMappings(mode);
                combined.putAll(getStoredShortcuts(context));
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

    private static LinkedHashMap<String, String> builtInMappings(String mode) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        if (MODE_GRAMMATICAL.equals(mode) || MODE_REFINED.equals(mode)) {
            result.put("to", "estou");
            result.put("tô", "estou");
            result.put("ta", "está");
            result.put("tá", "está");
            result.put("tb", "também");
            result.put("tbm", "também");
            result.put("pq", "porque");
            result.put("q", "que");
        }
        if (MODE_REFINED.equals(mode)) {
            result.put("cê", "você");
            result.put("pra", "para");
            result.put("pro", "para o");
            result.put("mto", "muito");
            result.put("mt", "muito");
            result.put("dps", "depois");
            result.put("hj", "hoje");
            result.put("agr", "agora");
            result.put("qnd", "quando");
            result.put("blz", "tudo bem");
        }
        return result;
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
        try {
            if (fragment == null) return;
            Context context = fragmentContext(fragment);
            if (context == null) return;

            Object screen = preferenceScreen != null
                    ? preferenceScreen : invoke(fragment, "getPreferenceScreen", new Class<?>[0]);
            if (screen == null) {
                Log.w(TAG, "Gboard Text correction PreferenceScreen is not available yet.");
                return;
            }

            ClassLoader loader = fragment.getClass().getClassLoader();
            if (loader == null) loader = context.getClassLoader();
            Class<?> preferenceClass = Class.forName("androidx.preference.Preference", true, loader);
            if (containsPreference(screen, CATEGORY_KEY)) return;

            Class<?> categoryClass = Class.forName("androidx.preference.PreferenceCategory", true, loader);
            Object category = categoryClass.getConstructor(Context.class).newInstance(context);
            setPreference(category, "setKey", new Class<?>[]{String.class}, CATEGORY_KEY);
            setPreference(category, "setTitle", new Class<?>[]{CharSequence.class}, "Abreviações e modos de escrita");
            setPreference(category, "setSummary", new Class<?>[]{CharSequence.class},
                    "Lista de regras, expansão automática e perfil de escrita.");
            addPreference(screen, preferenceClass, category);

            Class<?> switchClass = Class.forName("androidx.preference.SwitchPreferenceCompat", true, loader);
            Object enabled = switchClass.getConstructor(Context.class).newInstance(context);
            setPreference(enabled, "setKey", new Class<?>[]{String.class}, ENABLED_KEY);
            setPreference(enabled, "setTitle", new Class<?>[]{CharSequence.class}, "Ativar expansão automática");
            setPreference(enabled, "setSummary", new Class<?>[]{CharSequence.class},
                    "Expande somente palavras completas ao inserir espaço ou pontuação.");
            setPreference(enabled, "setPersistent", new Class<?>[]{boolean.class}, false);
            setPreference(enabled, "setChecked", new Class<?>[]{boolean.class}, isExpansionEnabled(context));
            installChangeListener(enabled, context, preferenceClass);
            addPreference(category, preferenceClass, enabled);

            Object list = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(list, "setKey", new Class<?>[]{String.class}, LIST_KEY);
            setPreference(list, "setTitle", new Class<?>[]{CharSequence.class}, "Ver lista de abreviações");
            setPreference(list, "setSummary", new Class<?>[]{CharSequence.class},
                    "Mostra todas as regras ativas no modo selecionado.");
            installClickListener(list, context, preferenceClass, "list");
            addPreference(category, preferenceClass, list);

            Object manage = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(manage, "setKey", new Class<?>[]{String.class}, MANAGE_KEY);
            setPreference(manage, "setTitle", new Class<?>[]{CharSequence.class}, "Gerenciar abreviações");
            setPreference(manage, "setSummary", new Class<?>[]{CharSequence.class},
                    "Uma regra por linha: abreviação = texto completo.");
            installClickListener(manage, context, preferenceClass, "manage");
            addPreference(category, preferenceClass, manage);

            Object mode = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(mode, "setKey", new Class<?>[]{String.class}, MODE_PREF_KEY);
            setPreference(mode, "setTitle", new Class<?>[]{CharSequence.class}, "Modo automático de escrita");
            setPreference(mode, "setSummary", new Class<?>[]{CharSequence.class}, modeSummary(getWritingMode(context)));
            installClickListener(mode, context, preferenceClass, "mode");
            addPreference(category, preferenceClass, mode);

            Log.i(TAG, "Shortcut list, editor and writing modes attached to Gboard Text correction.");
        } catch (Throwable error) {
            Log.e(TAG, "Could not add shortcut controls to Text correction.", error);
        }
    }

    private static Context fragmentContext(Object fragment) {
        if (fragment != null) {
            for (String name : new String[]{"getContext", "getActivity"}) {
                try {
                    Method method = findMethod(fragment.getClass(), name);
                    Object value = method == null ? null : method.invoke(fragment);
                    if (value instanceof Context) return (Context) value;
                } catch (Throwable ignored) {}
            }
        }
        return applicationContext();
    }

    private static boolean containsPreference(Object screen, String key) {
        try {
            Method count = findMethod(screen.getClass(), "getPreferenceCount");
            Method get = findMethod(screen.getClass(), "getPreference", int.class);
            if (count == null || get == null) return false;
            int size = ((Number) count.invoke(screen)).intValue();
            for (int i = 0; i < size; i++) {
                Object preference = get.invoke(screen, i);
                Object existing = invoke(preference, "getKey", new Class<?>[0]);
                if (key.equals(existing)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void addPreference(Object group, Class<?> preferenceClass, Object preference) throws Exception {
        for (Class<?> type = group.getClass(); type != null; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (!"addPreference".equals(method.getName()) || method.getParameterTypes().length != 1) continue;
                if (!method.getParameterTypes()[0].isAssignableFrom(preferenceClass)) continue;
                method.setAccessible(true);
                method.invoke(group, preference);
                return;
            }
        }
        throw new NoSuchMethodException("PreferenceGroup.addPreference");
    }

    private static void installChangeListener(Object preference, Context context, Class<?> preferenceClass)
            throws Exception {
        ClassLoader loader = preferenceClass.getClassLoader();
        Class<?> listenerType = Class.forName(
                "androidx.preference.Preference$OnPreferenceChangeListener", true, loader);
        InvocationHandler handler = (proxy, method, args) -> {
            if ("onPreferenceChange".equals(method.getName()) && args != null && args.length > 1) {
                saveExpansionEnabled(context, Boolean.TRUE.equals(args[1]));
                return Boolean.TRUE;
            }
            return proxyObjectMethod(proxy, method, args);
        };
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{listenerType}, handler);
        Method setter = findMethod(preference.getClass(), "setOnPreferenceChangeListener", listenerType);
        if (setter == null) throw new NoSuchMethodException("setOnPreferenceChangeListener");
        setter.invoke(preference, listener);
    }

    private static void installClickListener(
            Object preference, Context context, Class<?> preferenceClass, String action) throws Exception {
        ClassLoader loader = preferenceClass.getClassLoader();
        Class<?> listenerType = Class.forName(
                "androidx.preference.Preference$OnPreferenceClickListener", true, loader);
        InvocationHandler handler = (proxy, method, args) -> {
            if ("onPreferenceClick".equals(method.getName())) {
                if ("list".equals(action)) openListDialog(context);
                else if ("manage".equals(action)) openEditor(context);
                else if ("mode".equals(action)) openModePicker(context, preference);
                return Boolean.TRUE;
            }
            return proxyObjectMethod(proxy, method, args);
        };
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{listenerType}, handler);
        Method setter = findMethod(preference.getClass(), "setOnPreferenceClickListener", listenerType);
        if (setter == null) throw new NoSuchMethodException("setOnPreferenceClickListener");
        setter.invoke(preference, listener);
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

    private static void openListDialog(Context context) {
        if (context == null || settingsDialogVisible) return;
        try {
            String value = ShortcutExpansionRules.formatMappings(getShortcuts(context));
            if (value.trim().isEmpty()) value = "Nenhuma abreviação cadastrada neste modo.";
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
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
            dialog.show();
        } catch (Throwable error) {
            settingsDialogVisible = false;
            Log.e(TAG, "Could not open the shortcut list.", error);
        }
    }

    private static String modeSummary(String mode) {
        if (MODE_GRAMMATICAL.equals(mode)) {
            return "Gramatical: amplia contrações comuns e mantém a autocorreção do Gboard.";
        }
        if (MODE_REFINED.equals(mode)) {
            return "Refinado: normaliza mais abreviações e vocabulário informal.";
        }
        return "Casual: expande suas abreviações sem formalizar o restante.";
    }

    private static void openModePicker(Context context, Object preference) {
        if (context == null || settingsDialogVisible) return;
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
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
            dialog.show();
        } catch (Throwable error) {
            settingsDialogVisible = false;
            Log.e(TAG, "Could not open the writing-mode selector.", error);
        }
    }

    private static void openEditor(Context context) {
        if (context == null || settingsDialogVisible) return;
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
                    .setMessage("Uma regra por linha. Use: abreviação = texto completo.")
                    .setView(editor)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Salvar", (d, which) -> {
                        saveMappings(context, editor.getText().toString());
                        Toast.makeText(context, "Abreviações salvas", Toast.LENGTH_SHORT).show();
                    })
                    .create();
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
            dialog.show();
        } catch (Throwable error) {
            settingsDialogVisible = false;
            Log.e(TAG, "Could not open the custom shortcut editor.", error);
        }
    }

    private static void setPreference(Object preference, String name, Class<?>[] parameters, Object value) {
        Method method = findMethod(preference.getClass(), name, parameters);
        if (method == null) throw new IllegalStateException("Missing preference method: " + name);
        try {
            method.invoke(preference, value);
        } catch (Throwable error) {
            throw new IllegalStateException("Could not call preference method: " + name, error);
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

    private static Method findMethod(Class<?> type, String name, Class<?>... parameters) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (Throwable ignored) {}
        }
        return null;
    }
}