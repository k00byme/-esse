# Gboard QWERTY source key-mapping remap

Single-purpose Morphe patch for Gboard
`18.5.4.993608717-release-arm64-v8a`.

## Behavior

The physical keyboard keeps its original QWERTY slots, key views, widths,
heights, and spacing. The patch changes the source `KeyMappingDef` used by
Gboard's `SoftKeyViewsMapper`, rather than moving `SoftKeyView` instances
or replacing definitions in the setter.

Target labels in the unchanged physical slots:

```text
qfpzwglduh
asryjneio
tcxvbkm
```

The mapper's per-key `qdh` state object contains all `SoftKeyDef` variants
for that physical key. The runtime permutes those complete objects inside the
native `KeyMappingDef` after the key views have been laid out, but before the
first frame is drawn. Gboard then continues to resolve the active definition
through its own mapper for each state.

This is important for native behavior:
- Lowercase and uppercase definitions remain paired with the mapped key.
- Shift and auto-capitalization continue to use Gboard's normal state logic.
- No `SoftKeyView` setter is intercepted.
- There is no repeating full-keyboard refresh or cached lowercase-only key
  definition.
- The patch does not inject text directly into the app.

## Runtime checks

The runtime reads the actual visible letter keys from the native
`SoftKeyboardView` and their physical screen positions. It only applies the
permutation when it confirms the complete QWERTY 10/9/7 rows and a corresponding
native mapping for all 26 letters. Numeric/symbol pages, incomplete layouts,
and other keyboard arrangements are left untouched.

If the keyboard instance already has the target rows, the transformation is
skipped. If the validation fails, the source map is not modified.

## Target and installation

- Package: `com.google.android.inputmethod.latin`
- Version: `18.5.4.993608717-release-arm64-v8a`
- Build/apply using the original, unmodified Gboard 18.5.4 APK/XAPK.
- Do not stack this on an APK containing an earlier physical-key reorder or
  setter-hook experiment.

CI success confirms compilation and packaging, not physical-device behavior.
The final check is to verify on the target phone that several taps do not
revert the layout and that Shift, auto-capitalization, and lower/uppercase
switching remain native.


## Regression fix: symbols-page navigation

The source-level permutation is tracked against the actual `KeyMappingDef`
object by object identity, not against the short-lived
`SoftKeyViewsMapper` instance. Gboard can create another mapper when the
user returns from the symbols page while reusing the same native key mapping.
The runtime therefore skips an already-transformed definition rather than
permuting its entries a second time. Separate `KeyMappingDef` instances remain
independent, and non-Latin pages are ignored.
