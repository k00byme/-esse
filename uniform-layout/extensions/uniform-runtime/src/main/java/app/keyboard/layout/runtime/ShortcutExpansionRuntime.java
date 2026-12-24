package app.keyboard.layout.runtime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.text.InputType;
import android.util.Log;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Runtime that expands only complete, standalone shortcuts before Gboard commits text. */
public final class ShortcutExpansionRuntime {
    private static final String TAG = "GboardShortcutExpansion";
    private static final String PREFS_SUFFIX = "_preferences";
    private static final String ENABLED_KEY = "shortcut_expansion_enabled";
    private static final String MAPPINGS_KEY = "shortcut_mappings";
    private static final String CATEGORY_KEY = "gboard_custom_shortcuts_category";
    private static final String MANAGE_KEY = "gboard_custom_shortcuts_manage";
    private static final int CONTEXT_WINDOW = 256;

    private static volatile Map<String, String> shortcutCache;
    private static volatile boolean shortcutEditorVisible;

    private ShortcutExpansionRuntime() {}

    /**
     * Called before Gboard's InputConnectionUtil.commitText.
     *
     * A complete word commit (including a selected suggestion) is checked as a
     * whole. A separator-only commit checks the complete word immediately before
     * the cursor. Neither path rewrites a suffix inside another word.
     */
    public static CharSequence expandBeforeCommit(Object connectionObject, CharSequence incoming) {
        if (!(connectionObject instanceof InputConnection) || incoming == null || incoming.length() == 0) {
            return incoming;
        }
        if (shortcutEditorVisible) return incoming;

        InputConnection connection = (InputConnection) connectionObject;
        try {
            Context context = applicationContext();
            if (context == null || !isExpansionEnabled(context)) return incoming;

            Map<String, String> mappings = getShortcuts(context);
            if (mappings.isEmpty()) return incoming;
            String committed = incoming.toString();

            // Suggestions are often committed as one complete token while the
            // previous composing text is still visible through InputConnection.
            // Match the complete commit itself; never search inside a longer commit.
            ShortcutExpansionRules.Candidate direct =
                    ShortcutExpansionRules.findSingleTokenCandidate(committed, mappings);
            if (direct != null) {
                String replacement = ShortcutExpansionRules.adjustCase(direct.token, direct.replacement);
                if (!replacement.equals(direct.token)) {
                    return committed.substring(0, direct.start)
                            + replacement + committed.substring(direct.end);
                }
            }

            // When the IME commits only punctuation/space, replace the exact word
            // before the cursor and let Gboard commit the separator normally.
            if (!ShortcutExpansionRules.isSeparatorOnly(committed)) return incoming;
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

            String token = textBefore.substring(tokenStart, tokenEnd);
            String replacement = mappings.get(token.toLowerCase(Locale.ROOT));
            if (replacement == null || replacement.trim().isEmpty()) return incoming;

            CharSequence selected = connection.getSelectedText(0);
            if (selected != null && selected.length() > 0) return incoming;

            String adjusted = ShortcutExpansionRules.adjustCase(token, replacement);
            if (adjusted.equals(token)) return incoming;
            if (!connection.deleteSurroundingText(token.length(), 0)) {
                Log.w(TAG, "InputConnection refused deletion of a complete shortcut.");
                return incoming;
            }
            return adjusted + committed;
        } catch (Throwable error) {
            Log.w(TAG, "Shortcut expansion skipped; native commit remains unchanged.", error);
            return incoming;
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

    private static Map<String, String> getShortcuts(Context context) {
        Map<String, String> cached = shortcutCache;
        if (cached != null) return cached;
        synchronized (ShortcutExpansionRuntime.class) {
            if (shortcutCache == null) {
                String raw = preferences(context).getString(MAPPINGS_KEY, null);
                LinkedHashMap<String, String> parsed = raw == null
                        ? defaultMappings() : ShortcutExpansionRules.parseMappings(raw);
                shortcutCache = Collections.unmodifiableMap(parsed);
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
            shortcutCache = Collections.unmodifiableMap(parsed);
        } catch (Throwable error) {
            Log.w(TAG, "Could not save custom shortcuts.", error);
        }
    }

    /** Adds the enable switch and custom mapping editor to Gboard's Text correction screen. */
    public static void attachSettingsPreference(Object fragment, Object preferenceScreen) {
        try {
            Context context = fragmentContext(fragment);
            if (context == null || preferenceScreen == null) return;

            ClassLoader loader = fragment.getClass().getClassLoader();
            Class<?> preferenceClass = Class.forName("androidx.preference.Preference", true, loader);
            if (containsPreference(preferenceScreen, CATEGORY_KEY)) return;

            Class<?> categoryClass = Class.forName("androidx.preference.PreferenceCategory", true, loader);
            Object category = categoryClass.getConstructor(Context.class).newInstance(context);
            setPreference(category, "setKey", new Class<?>[]{String.class}, CATEGORY_KEY);
            setPreference(category, "setTitle", new Class<?>[]{CharSequence.class}, "Abreviações personalizadas");
            setPreference(category, "setSummary", new Class<?>[]{CharSequence.class},
                    "Expande palavras completas sem alterar sufixos de outras palavras.");
            addPreference(preferenceScreen, preferenceClass, category);

            Class<?> switchClass = Class.forName("androidx.preference.SwitchPreferenceCompat", true, loader);
            Object enabled = switchClass.getConstructor(Context.class).newInstance(context);
            setPreference(enabled, "setKey", new Class<?>[]{String.class}, ENABLED_KEY);
            setPreference(enabled, "setTitle", new Class<?>[]{CharSequence.class}, "Ativar expansão automática");
            setPreference(enabled, "setSummary", new Class<?>[]{CharSequence.class},
                    "Expande abreviações ao confirmar uma palavra, pressionar espaço ou pontuação.");
            setPreference(enabled, "setPersistent", new Class<?>[]{boolean.class}, false);
            setPreference(enabled, "setChecked", new Class<?>[]{boolean.class}, isExpansionEnabled(context));
            installChangeListener(enabled, context, preferenceClass);
            addPreference(category, preferenceClass, enabled);

            Object manage = preferenceClass.getConstructor(Context.class).newInstance(context);
            setPreference(manage, "setKey", new Class<?>[]{String.class}, MANAGE_KEY);
            setPreference(manage, "setTitle", new Class<?>[]{CharSequence.class}, "Gerenciar abreviações");
            setPreference(manage, "setSummary", new Class<?>[]{CharSequence.class},
                    "Uma regra por linha: abreviação = texto completo.");
            installClickListener(manage, context, preferenceClass);
            addPreference(category, preferenceClass, manage);
            Log.i(TAG, "Shortcut controls added to Gboard Text correction.");
        } catch (Throwable error) {
            Log.w(TAG, "Could not add shortcut controls to Text correction.", error);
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

    private static void installClickListener(Object preference, Context context, Class<?> preferenceClass)
            throws Exception {
        ClassLoader loader = preferenceClass.getClassLoader();
        Class<?> listenerType = Class.forName(
                "androidx.preference.Preference$OnPreferenceClickListener", true, loader);
        InvocationHandler handler = (proxy, method, args) -> {
            if ("onPreferenceClick".equals(method.getName())) {
                openEditor(context);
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

    private static void openEditor(Context context) {
        if (context == null || shortcutEditorVisible) return;
        try {
            EditText editor = new EditText(context);
            editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            editor.setSingleLine(false);
            editor.setMinLines(5);
            editor.setMaxLines(12);
            editor.setText(ShortcutExpansionRules.formatMappings(getShortcuts(context)));
            editor.setHint("vc = você\ndnv = de novo\nmais = regras");
            editor.setSelection(editor.length());

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle("Abreviações personalizadas")
                    .setMessage("Uma regra por linha. Use: abreviação = texto completo.")
                    .setView(editor)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Salvar", (d, which) -> {
                        saveMappings(context, editor.getText().toString());
                        Toast.makeText(context, "Abreviações salvas", Toast.LENGTH_SHORT).show();
                    })
                    .create();
            shortcutEditorVisible = true;
            dialog.setOnDismissListener(d -> shortcutEditorVisible = false);
            dialog.show();
        } catch (Throwable error) {
            shortcutEditorVisible = false;
            Log.w(TAG, "Could not open the custom shortcut editor.", error);
        }
    }

    private static void setPreference(Object preference, String name, Class<?>[] parameters, Object value) {
        invoke(preference, name, parameters, new Object[]{value});
    }

    private static Object invoke(Object target, String name, Class<?>[] parameters) {
        return invoke(target, name, parameters, new Object[0]);
    }

    private static Object invoke(Object target, String name, Class<?>[] parameters, Object[] args) {
        if (target == null) return null;
        try {
            Method method = findMethod(target.getClass(), name, parameters);
            if (method == null) return null;
            return method.invoke(target, args);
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