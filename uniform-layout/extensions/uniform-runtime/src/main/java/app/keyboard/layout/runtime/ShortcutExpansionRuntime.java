package app.keyboard.layout.runtime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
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
    private static final String ADD_KEY = "gboard_custom_shortcuts_add";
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
    private static volatile boolean settingsDialogVisible;
    private static volatile WeakReference<Context> settingsContext = new WeakReference<>(null);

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
            Context context = activeContext();
            if (context == null || !isExpansionEnabled(context)) return incoming;

            Map<String, String> mappings = getShortcuts(context);
            String committed = incoming.toString();

            // Do not inspect or rewrite a commit until its final character is a
            // real separator. Gboard also calls commitText for individual letters.
            if (ShortcutExpansionRules.hasTrailingSeparator(committed)) {
                ShortcutExpansionRules.Candidate sameCommit =
                        ShortcutExpansionRules.findTrailingWordCandidate(committed, mappings);
                if (sameCommit != null) {
                    String replacement = ShortcutExpansionRules.adjustCase(
                            sameCommit.token, sameCommit.replacement);
                    return committed.substring(0, sameCommit.start)
                            + replacement + committed.substring(sameCommit.end);
                }

                ShortcutExpansionRules.ModuleCandidate sameCommitModule =
                        ShortcutExpansionRules.findModuleCandidate(committed, getCustomModules(context));
                if (sameCommitModule != null) {
                    return committed.substring(0, sameCommitModule.start)
                            + sameCommitModule.replacement
                            + committed.substring(sameCommitModule.end);
                }

                ShortcutExpansionRules.ToneCandidate sameCommitTone =
                        ShortcutExpansionRules.findWritingToneCandidate(committed, getWritingMode(context));
                if (sameCommitTone != null) {
                    String replacement = ShortcutExpansionRules.adjustCase(
                            sameCommitTone.source, sameCommitTone.replacement);
                    return committed.substring(0, sameCommitTone.start)
                            + replacement + committed.substring(sameCommitTone.end);
                }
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
            if (replacement != null && !replacement.trim().isEmpty()) {
                String adjusted = ShortcutExpansionRules.adjustCase(token, replacement);
                if (adjusted.equals(token)) return incoming;

                int codePointLength = token.codePointCount(0, token.length());
                boolean deleted = connection.deleteSurroundingTextInCodePoints(codePointLength, 0);
                if (!deleted) {
                    Log.w(TAG, "InputConnection refused deletion of a complete shortcut.");
                    return incoming;
                }
                return adjusted + committed;
            }

            ShortcutExpansionRules.ModuleCandidate module =
                    ShortcutExpansionRules.findModuleCandidate(textBefore + committed, getCustomModules(context));
            if (module != null) {
                int codePointLength = module.source.codePointCount(0, module.source.length());
                boolean deleted = connection.deleteSurroundingTextInCodePoints(codePointLength, 0);
                if (!deleted) {
                    Log.w(TAG, "InputConnection refused deletion of a complete writing-module match.");
                    return incoming;
                }
                return module.replacement + committed;
            }

            ShortcutExpansionRules.ToneCandidate tone =
                    ShortcutExpansionRules.findWritingToneCandidate(textBefore, getWritingMode(context));
            if (tone == null || tone.end != textBefore.length()) return incoming;

            String adjusted = ShortcutExpansionRules.adjustCase(tone.source, tone.replacement);
            int codePointLength = tone.source.codePointCount(0, tone.source.length());
            boolean deleted = connection.deleteSurroundingTextInCodePoints(codePointLength, 0);
            if (!deleted) {
                Log.w(TAG, "InputConnection refused deletion of a complete writing-rule match.");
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

    private static String getWritingMode(Context context) {
        String mode = preferences(context).getString(MODE_KEY, MODE_CASUAL);
        if (MODE_GRAMMATICAL.equals(mode) || MODE_REFINED.equals(mode)) return mode;
        return MODE_CASUAL;
    }

    private static LinkedHashMap<String, String> getStoredShortcuts(Context context) {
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
    }

    private static List<ShortcutExpansionRules.CustomModule> getCustomModules(Context context) {
        List<ShortcutExpansionRules.CustomModule> result = new ArrayList<>();
        JSONArray stored = getStoredModules(context);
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
        return result;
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

    private static void openListDialog(Context context) {
        if (context == null || settingsDialogVisible) return;
        try {
            String mappings = ShortcutExpansionRules.formatMappings(getShortcuts(context));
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
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
            dialog.show();
        } catch (Throwable error) {
            settingsDialogVisible = false;
            Log.e(TAG, "Could not open the shortcut list.", error);
        }
    }

    private static String modeSummary(String mode) {
        return ShortcutExpansionRules.writingModeDescription(mode);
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

    private static void openAddShortcutDialog(Context context) {
        if (context == null || settingsDialogVisible) return;
        try {
            LinearLayout fields = new LinearLayout(context);
            fields.setOrientation(LinearLayout.VERTICAL);
            fields.setPadding(24, 12, 24, 4);

            EditText shortcut = new EditText(context);
            shortcut.setSingleLine(true);
            shortcut.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            shortcut.setHint("Abreviação (ex.: vc)");
            fields.addView(shortcut, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            EditText expansion = new EditText(context);
            expansion.setSingleLine(false);
            expansion.setMinLines(2);
            expansion.setMaxLines(4);
            expansion.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            expansion.setHint("Texto completo (ex.: você)");
            fields.addView(expansion, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle("Adicionar abreviação")
                    .setMessage("A substituição acontece após espaço ou pontuação.")
                    .setView(fields)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Salvar", (d, which) -> {
                        String key = shortcut.getText().toString().trim().toLowerCase(Locale.ROOT);
                        String value = expansion.getText().toString().trim();
                        if (!ShortcutExpansionRules.isValidShortcut(key)
                                || value.isEmpty() || value.length() > 120) {
                            Toast.makeText(context,
                                    "Confira a abreviação e o texto de substituição.",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }

                        LinkedHashMap<String, String> saved = getStoredShortcuts(context);
                        saved.put(key, value);
                        saveMappings(context, ShortcutExpansionRules.formatMappings(saved));
                        Toast.makeText(context, "Abreviação salva", Toast.LENGTH_SHORT).show();
                    })
                    .create();
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
            dialog.show();
        } catch (Throwable error) {
            settingsDialogVisible = false;
            Log.e(TAG, "Could not open the add-shortcut dialog.", error);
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
                    .setMessage("Uma regra por linha: abreviação = texto completo. Para remover uma regra, apague a linha correspondente.")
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


    private static void openModuleEditor(Context context, int editingIndex) {
        if (context == null || settingsDialogVisible) return;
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
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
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
            settingsDialogVisible = false;
            Log.e(TAG, "Could not open the custom writing-module editor.", error);
        }
    }

    private static void openModuleManagerDialog(Context context) {
        if (context == null || settingsDialogVisible) return;
        try {
            JSONArray modules = getStoredModules(context);
            if (modules.length() == 0) {
                new AlertDialog.Builder(context)
                        .setTitle("Módulos personalizados")
                        .setMessage("Nenhum módulo cadastrado. Use “Adicionar módulo personalizado” para criar o primeiro.")
                        .setPositiveButton("Fechar", null)
                        .show();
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
            settingsDialogVisible = true;
            dialog.setOnDismissListener(d -> settingsDialogVisible = false);
            dialog.show();
        } catch (Throwable error) {
            settingsDialogVisible = false;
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