package app.keyboard.layout.runtime;

import android.graphics.Rect;
import android.util.Log;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Source-level Gboard key remapping.
 *
 * This runtime swaps the complete state-mapping objects in
 * KeyboardViewDef.keyMappingDef before the keyboard's first frame is drawn.
 * A state-mapping object contains all SoftKeyDef variants for a physical key,
 * so the normal Gboard mapper still resolves lowercase, uppercase, auto-shift,
 * and other states. No SoftKeyView setter is intercepted or repeatedly forced.
 */
public final class UniformLayoutRuntime {
    private static final String TAG = "GboardSourceKeyMap";

    private static final String[] QWERTY_ROWS = {
            "qwertyuiop",
            "asdfghjkl",
            "zxcvbnm"
    };

    private static final String[] TARGET_ROWS = {
            "qfpzwglduh",
            "asryjneio",
            "tcxvbkm"
    };

    // Lpmz is a mapper instance. Weak keys ensure a discarded keyboard mapper
    // does not remain alive just because it was seen by this runtime.
    private static final WeakHashMap<Object, Boolean> PENDING = new WeakHashMap<>();
    private static final WeakHashMap<Object, Boolean> COMPLETE = new WeakHashMap<>();

    // The same KeyboardViewDef/KeyMappingDef can be reused by a newly created
    // mapper when the user returns from the symbols page. Track the actual
    // mapping definition by identity so the permutation is never applied twice.
    // KeyMappingDef overrides equals/hashCode, so a normal WeakHashMap would
    // incorrectly treat separate but equal definitions as the same object.
    private static final ArrayList<WeakReference<Object>> TRANSFORMED_KEY_MAPS =
            new ArrayList<>();

    private UniformLayoutRuntime() {}

    /**
     * Called at the start of SoftKeyViewsMapper.updateSoftKeyViews(long).
     * It only installs a one-shot pre-draw callback; it does not change keys
     * during Gboard's own state update.
     */
    public static void onMapperStateUpdate(final Object mapper) {
        if (mapper == null) return;

        final View root;
        try {
            synchronized (COMPLETE) {
                if (Boolean.TRUE.equals(COMPLETE.get(mapper))
                        || Boolean.TRUE.equals(PENDING.get(mapper))) {
                    return;
                }
            }

            Object keyboardView = readField(mapper, "c");
            if (!(keyboardView instanceof View)) return;
            root = (View) keyboardView;

            synchronized (PENDING) {
                if (Boolean.TRUE.equals(PENDING.get(mapper))) return;
                PENDING.put(mapper, Boolean.TRUE);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not prepare the keyboard mapper.", error);
            return;
        }

        Runnable install = () -> installPreDrawListener(mapper, root);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            install.run();
        } else if (!root.post(install)) {
            synchronized (PENDING) {
                PENDING.remove(mapper);
            }
        }
    }

    private static void installPreDrawListener(Object mapper, View root) {
        try {
            ViewTreeObserver observer = root.getViewTreeObserver();
            if (observer == null || !observer.isAlive()) {
                synchronized (PENDING) {
                    PENDING.remove(mapper);
                }
                return;
            }

            observer.addOnPreDrawListener(new SourceRemapPreDrawListener(
                    mapper, root, observer));
        } catch (Throwable error) {
            synchronized (PENDING) {
                PENDING.remove(mapper);
            }
            Log.w(TAG, "Could not observe the first keyboard draw.", error);
        }
    }

    private static final class SourceRemapPreDrawListener
            implements ViewTreeObserver.OnPreDrawListener {
        private final Object mapper;
        private final View root;
        private final ViewTreeObserver observer;
        private int notReadyAttempts;

        SourceRemapPreDrawListener(
                Object mapper, View root, ViewTreeObserver observer) {
            this.mapper = mapper;
            this.root = root;
            this.observer = observer;
        }

        @Override
        public boolean onPreDraw() {
            try {
                ApplyResult result = applySourceMapping(mapper, root);

                if (result == ApplyResult.NOT_READY && notReadyAttempts++ < 4) {
                    return true;
                }

                removeListener();
                synchronized (PENDING) {
                    PENDING.remove(mapper);
                }

                if (result == ApplyResult.APPLIED
                        || result == ApplyResult.ALREADY_APPLIED) {
                    synchronized (COMPLETE) {
                        COMPLETE.put(mapper, Boolean.TRUE);
                    }

                    if (result == ApplyResult.APPLIED) {
                        // The first QWERTY frame is cancelled. Gboard's own
                        // mapper has already refreshed the keys with the new
                        // source definitions, so the next frame is the remapped one.
                        root.invalidate();
                        return false;
                    }
                }
                return true;
            } catch (Throwable error) {
                removeListener();
                synchronized (PENDING) {
                    PENDING.remove(mapper);
                }
                Log.e(TAG, "Source key-map transformation failed safely.", error);
                return true;
            }
        }

        private void removeListener() {
            try {
                if (observer.isAlive()) {
                    observer.removeOnPreDrawListener(this);
                }
            } catch (Throwable ignored) {}
        }
    }

    private enum ApplyResult {
        APPLIED,
        ALREADY_APPLIED,
        NOT_READY,
        NOT_TARGET_LAYOUT
    }

    private static ApplyResult applySourceMapping(Object mapper, View root)
            throws Exception {
        if (!(root instanceof ViewGroup)) return ApplyResult.NOT_TARGET_LAYOUT;

        // The mapper stores KeyboardViewDef in b; that definition stores its
        // native KeyMappingDef in h. KeyMappingDef.b maps physical key IDs to
        // qdh state maps (all SoftKeyDef variants for that key).
        Object keyboardViewDef = readField(mapper, "b");
        if (keyboardViewDef == null) return ApplyResult.NOT_READY;

        Object keyMappingDef = readField(keyboardViewDef, "h");
        if (keyMappingDef == null) return ApplyResult.NOT_READY;

        Object mappingObject = readField(keyMappingDef, "b");
        if (!(mappingObject instanceof SparseArray)) {
            return ApplyResult.NOT_TARGET_LAYOUT;
        }

        // Track the actual SparseArray, not just the KeyMappingDef wrapper:
        // Gboard can create a new mapper or wrapper while reusing this same
        // mutable table when navigating away from and back to the letter page.
        // Repermuting this array composes the layout transform and scrambles
        // the physical key order, so an already-transformed table is left alone.
        if (isKeyMapTransformed(mappingObject)) {
            Log.d(TAG, "This native key mapping table was already remapped; skipping it.");
            return ApplyResult.ALREADY_APPLIED;
        }

        @SuppressWarnings("unchecked")
        SparseArray<Object> keyMappings = (SparseArray<Object>) mappingObject;

        SparseArray<?> keyViews = readSoftKeyViews(root);
        if (keyViews == null || keyViews.size() < 26) {
            return ApplyResult.NOT_READY;
        }

        List<KeySlot> slots = collectLetterSlots(root, keyViews);
        if (slots.size() < 26) return ApplyResult.NOT_READY;

        List<List<KeySlot>> rows = clusterRows(root, slots);
        if (rows.size() != 3
                || rows.get(0).size() != 10
                || rows.get(1).size() != 9
                || rows.get(2).size() != 7) {
            return ApplyResult.NOT_TARGET_LAYOUT;
        }

        Map<Character, KeySlot> byLetter = new LinkedHashMap<>();
        String[] visibleRows = new String[3];

        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            List<KeySlot> row = rows.get(rowIndex);
            Collections.sort(row, Comparator.comparingInt(slot -> slot.centerX));

            StringBuilder letters = new StringBuilder(row.size());
            for (KeySlot slot : row) {
                if (byLetter.put(slot.letter, slot) != null) {
                    return ApplyResult.NOT_TARGET_LAYOUT;
                }
                letters.append(slot.letter);
            }
            visibleRows[rowIndex] = letters.toString();
        }

        if (byLetter.size() != 26) return ApplyResult.NOT_TARGET_LAYOUT;
        for (char letter = 'a'; letter <= 'z'; letter++) {
            if (!byLetter.containsKey(letter)) return ApplyResult.NOT_TARGET_LAYOUT;
        }

        if (matches(visibleRows, TARGET_ROWS)) {
            markKeyMapTransformed(mappingObject);
            Log.d(TAG, "This keyboard instance already uses the target source mapping.");
            return ApplyResult.ALREADY_APPLIED;
        }

        if (!matches(visibleRows, QWERTY_ROWS)) {
            Log.d(TAG, "Ignoring a non-QWERTY Latin layout or a symbol page.");
            return ApplyResult.NOT_TARGET_LAYOUT;
        }

        Map<Integer, Object> originalMappings = new HashMap<>();
        for (char letter = 'a'; letter <= 'z'; letter++) {
            int id = byLetter.get(letter).id;
            int index = keyMappings.indexOfKey(id);
            if (index < 0) {
                Log.w(TAG, "A visible letter key has no native state mapping: " + letter);
                return ApplyResult.NOT_TARGET_LAYOUT;
            }

            Object stateMap = keyMappings.valueAt(index);
            if (stateMap == null) return ApplyResult.NOT_TARGET_LAYOUT;
            originalMappings.put(id, stateMap);
        }

        // Assign each physical QWERTY slot the full state map belonging to its
        // target letter. The qdh object carries all state variants, not just
        // the currently displayed lowercase or uppercase SoftKeyDef.
        for (int rowIndex = 0; rowIndex < QWERTY_ROWS.length; rowIndex++) {
            String physicalRow = QWERTY_ROWS[rowIndex];
            String wantedRow = TARGET_ROWS[rowIndex];

            for (int column = 0; column < physicalRow.length(); column++) {
                int physicalId = byLetter.get(physicalRow.charAt(column)).id;
                int sourceId = byLetter.get(wantedRow.charAt(column)).id;
                Object wantedStateMap = originalMappings.get(sourceId);
                if (wantedStateMap == null) {
                    restoreMappings(keyMappings, originalMappings);
                    return ApplyResult.NOT_TARGET_LAYOUT;
                }
                keyMappings.put(physicalId, wantedStateMap);
            }
        }

        try {
            long activeState = readLongField(mapper, "f");
            Method updateSoftKeyViews = findMethod(mapper.getClass(), "f", long.class);
            if (updateSoftKeyViews == null) {
                restoreMappings(keyMappings, originalMappings);
                Log.e(TAG, "Native updateSoftKeyViews(long) method was not found.");
                return ApplyResult.NOT_TARGET_LAYOUT;
            }

            // Set COMPLETE before calling the native mapper again. The injected
            // entry hook will therefore do nothing during this one native refresh.
            // Mark the definition before the native refresh so a secondary
            // mapper created during the same transition cannot apply the
            // permutation a second time.
            markKeyMapTransformed(keyMappingDef);

            synchronized (COMPLETE) {
                COMPLETE.put(mapper, Boolean.TRUE);
            }

            updateSoftKeyViews.invoke(mapper, activeState);
            root.invalidate();

            Log.i(TAG, "Swapped the 26 native per-key state maps. "
                    + "Physical slots are unchanged; target is "
                    + "qfpzwglduh / asryjneio / tcxvbkm.");
            return ApplyResult.APPLIED;
        } catch (Throwable error) {
            restoreMappings(keyMappings, originalMappings);
            unmarkKeyMapTransformed(mappingObject);
            synchronized (COMPLETE) {
                COMPLETE.remove(mapper);
            }
            throw error;
        }
    }

    private static boolean isKeyMapTransformed(Object keyMappingDef) {
        synchronized (TRANSFORMED_KEY_MAPS) {
            for (int index = TRANSFORMED_KEY_MAPS.size() - 1; index >= 0; index--) {
                Object candidate = TRANSFORMED_KEY_MAPS.get(index).get();
                if (candidate == null) {
                    TRANSFORMED_KEY_MAPS.remove(index);
                } else if (candidate == keyMappingDef) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void markKeyMapTransformed(Object keyMappingDef) {
        synchronized (TRANSFORMED_KEY_MAPS) {
            if (isKeyMapTransformed(keyMappingDef)) return;
            TRANSFORMED_KEY_MAPS.add(new WeakReference<>(keyMappingDef));
        }
    }

    private static void unmarkKeyMapTransformed(Object keyMappingDef) {
        synchronized (TRANSFORMED_KEY_MAPS) {
            for (int index = TRANSFORMED_KEY_MAPS.size() - 1; index >= 0; index--) {
                Object candidate = TRANSFORMED_KEY_MAPS.get(index).get();
                if (candidate == null || candidate == keyMappingDef) {
                    TRANSFORMED_KEY_MAPS.remove(index);
                }
            }
        }
    }

    private static void restoreMappings(
            SparseArray<Object> keyMappings, Map<Integer, Object> originalMappings) {
        for (Map.Entry<Integer, Object> entry : originalMappings.entrySet()) {
            keyMappings.put(entry.getKey(), entry.getValue());
        }
    }

    private static SparseArray<?> readSoftKeyViews(View root) throws Exception {
        // F is the native SparseArray<Int, SoftKeyView> used by SoftKeyboardView.L().
        Object value = readField(root, "F");
        return value instanceof SparseArray ? (SparseArray<?>) value : null;
    }

    private static List<KeySlot> collectLetterSlots(
            View root, SparseArray<?> keyViews) {
        ArrayList<KeySlot> slots = new ArrayList<>();

        for (int index = 0; index < keyViews.size(); index++) {
            int id = keyViews.keyAt(index);
            Object object = keyViews.valueAt(index);
            if (!(object instanceof View)) continue;

            View keyView = (View) object;
            if (keyView.getVisibility() != View.VISIBLE) continue;

            char letter = readDisplayedLetter(keyView);
            if (letter == 0) continue;

            int width = keyView.getWidth();
            int height = keyView.getHeight();
            if (width <= 0 || height <= 0) continue;

            int[] location = new int[2];
            keyView.getLocationOnScreen(location);

            slots.add(new KeySlot(
                    id,
                    letter,
                    location[0] + width / 2,
                    location[1] + height / 2,
                    height));
        }

        return slots;
    }

    private static char readDisplayedLetter(View keyView) {
        TextCandidate candidate = new TextCandidate();
        collectTextCandidates(keyView, candidate);

        if (candidate.letter != 0) return candidate.letter;

        try {
            CharSequence description = keyView.getContentDescription();
            if (description != null) return toAsciiLetter(description.toString());
        } catch (Throwable ignored) {}
        return 0;
    }

    private static void collectTextCandidates(View view, TextCandidate best) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;

        if (view instanceof TextView) {
            TextView textView = (TextView) view;
            CharSequence text = textView.getText();
            char letter = text == null ? 0 : toAsciiLetter(text.toString());
            if (letter != 0) {
                float size = textView.getTextSize();
                int area = textView.getWidth() * textView.getHeight();
                if (size > best.textSize
                        || (Float.compare(size, best.textSize) == 0 && area > best.area)) {
                    best.letter = letter;
                    best.textSize = size;
                    best.area = area;
                }
            }
        }

        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                collectTextCandidates(group.getChildAt(index), best);
            }
        }
    }

    private static char toAsciiLetter(String value) {
        if (value == null) return 0;
        String trimmed = value.trim();
        if (trimmed.length() != 1) return 0;

        char letter = Character.toLowerCase(trimmed.charAt(0));
        return letter >= 'a' && letter <= 'z' ? letter : 0;
    }

    private static List<List<KeySlot>> clusterRows(View root, List<KeySlot> slots) {
        ArrayList<KeySlot> byY = new ArrayList<>(slots);
        Collections.sort(byY, Comparator.comparingInt(slot -> slot.centerY));

        ArrayList<Integer> heights = new ArrayList<>();
        for (KeySlot slot : slots) heights.add(slot.height);
        Collections.sort(heights);
        int medianHeight = heights.get(heights.size() / 2);
        int tolerance = Math.max(dp(root, 10), Math.round(medianHeight * 0.32f));

        ArrayList<List<KeySlot>> rows = new ArrayList<>();
        ArrayList<Integer> rowCenters = new ArrayList<>();

        for (KeySlot slot : byY) {
            int bestRow = -1;
            int bestDistance = Integer.MAX_VALUE;

            for (int rowIndex = 0; rowIndex < rowCenters.size(); rowIndex++) {
                int distance = Math.abs(rowCenters.get(rowIndex) - slot.centerY);
                if (distance <= tolerance && distance < bestDistance) {
                    bestRow = rowIndex;
                    bestDistance = distance;
                }
            }

            if (bestRow >= 0) {
                List<KeySlot> row = rows.get(bestRow);
                row.add(slot);
                int count = row.size();
                rowCenters.set(bestRow,
                        ((count - 1) * rowCenters.get(bestRow) + slot.centerY) / count);
            } else {
                int insertAt = 0;
                while (insertAt < rowCenters.size()
                        && rowCenters.get(insertAt) < slot.centerY) {
                    insertAt++;
                }

                ArrayList<KeySlot> row = new ArrayList<>();
                row.add(slot);
                rows.add(insertAt, row);
                rowCenters.add(insertAt, slot.centerY);
            }
        }

        return rows;
    }

    private static boolean matches(String[] actual, String[] expected) {
        if (actual.length != expected.length) return false;
        for (int index = 0; index < actual.length; index++) {
            if (!expected[index].equals(actual[index])) return false;
        }
        return true;
    }

    private static int dp(View view, float value) {
        return Math.round(value * view.getResources().getDisplayMetrics().density);
    }

    private static Object readField(Object instance, String name) throws Exception {
        Field field = findField(instance.getClass(), name);
        if (field == null) throw new NoSuchFieldException(instance.getClass().getName() + "." + name);
        return field.get(instance);
    }

    private static long readLongField(Object instance, String name) throws Exception {
        Field field = findField(instance.getClass(), name);
        if (field == null) throw new NoSuchFieldException(instance.getClass().getName() + "." + name);
        return field.getLong(instance);
    }

    private static Field findField(Class<?> start, String name) {
        for (Class<?> type = start; type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // Continue up the view/mapper hierarchy.
            } catch (Throwable error) {
                Log.w(TAG, "Could not access field " + name, error);
                return null;
            }
        }
        return null;
    }

    private static Method findMethod(
            Class<?> start, String name, Class<?> parameterType) {
        for (Class<?> type = start; type != null; type = type.getSuperclass()) {
            try {
                Method method = type.getDeclaredMethod(name, parameterType);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Continue up the mapper hierarchy.
            } catch (Throwable error) {
                Log.w(TAG, "Could not access method " + name, error);
                return null;
            }
        }
        return null;
    }

    private static final class KeySlot {
        final int id;
        final char letter;
        final int centerX;
        final int centerY;
        final int height;

        KeySlot(int id, char letter, int centerX, int centerY, int height) {
            this.id = id;
            this.letter = letter;
            this.centerX = centerX;
            this.centerY = centerY;
            this.height = height;
        }
    }

    private static final class TextCandidate {
        char letter;
        float textSize = -1f;
        int area = -1;
    }
}
