package app.keyboard.layout

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch

private val gboardCompatibility = Compatibility(
    name = "Gboard",
    packageName = "com.google.android.inputmethod.latin",
    targets = listOf(AppTarget(version = "18.5.4.993608717-release-arm64-v8a")),
)

/**
 * Remaps the source KeyMappingDef entries before the first frame is drawn.
 *
 * The patch does not intercept SoftKeyView setters and does not cache a
 * particular lowercase/uppercase SoftKeyDef. It swaps the full state mapping
 * per physical key slot so Gboard continues to resolve Shift and auto-capitalization.
 */
val gboardSourceKeyMappingRemapPatch = bytecodePatch(
    name = "QWERTY Source Key-Mapping Remap",
    description = "Swaps complete native key-state mappings to qfpzwglduh / asryjneio / tcxvbkm while preserving physical QWERTY slots and native Shift behavior.",
    default = true,
) {
    compatibleWith(gboardCompatibility)
    extendWith("extensions/uniform-runtime/uniform-runtime.mpe")

    execute {
        // SoftKeyViewsMapper.updateSoftKeyViews(long). The mapper owns the
        // KeyMappingDef and receives the active state before updating views.
        // The runtime registers a one-shot pre-draw transform on its root view.
        val updateSoftKeyViews = Fingerprint(
            definingClass = "Lpmz;",
            name = "f",
            returnType = "V",
            parameters = listOf("J"),
        )

        val method = updateSoftKeyViews.method
        check(method.implementation != null) {
            "SoftKeyViewsMapper.updateSoftKeyViews has no implementation"
        }

        method.addInstructions(
            0,
            "invoke-static {p0}, Lapp/keyboard/layout/runtime/UniformLayoutRuntime;->onMapperStateUpdate(Ljava/lang/Object;)V",
        )
    }
}

/**
 * Expands only an exact standalone shortcut at Gboard's commit boundary.
 * This hook is independent of keyboard geometry and source-key remapping.
 */
val gboardShortcutExpansionPatch = bytecodePatch(
    name = "Portuguese Shortcut Expansion",
    description = "Expands exact standalone shortcuts on word commit or separator input, preserves capitalization, and never rewrites a suffix inside a longer word.",
    default = true,
) {
    compatibleWith(gboardCompatibility)
    extendWith("extensions/uniform-runtime/uniform-runtime.mpe")

    execute {
        val commitText = Fingerprint(
            definingClass = "Lpdd;",
            name = "f",
            returnType = "V",
            parameters = listOf(
                "Landroid/view/inputmethod/InputConnection;",
                "Ljava/lang/CharSequence;",
                "I",
            ),
        )
        check(commitText.method.implementation != null) {
            "InputConnectionUtil.commitText has no implementation"
        }
        commitText.method.addInstructions(
            0,
            "invoke-static {p0, p1}, Lapp/keyboard/layout/runtime/ShortcutExpansionRuntime;->expandBeforeCommit(Ljava/lang/Object;Ljava/lang/CharSequence;)Ljava/lang/CharSequence;\nmove-result-object p1",
        )

        val settings = Fingerprint(
            definingClass = "Lcom/google/android/libraries/inputmethod/preferencewidgets/CommonPreferenceFragment;",
            name = "az",
            returnType = "V",
            parameters = listOf("Landroidx/preference/PreferenceScreen;"),
        )
        check(settings.method.implementation != null) {
            "CommonPreferenceFragment preference hook has no implementation"
        }
        settings.method.addInstructions(
            0,
            "invoke-static {p0, p1}, Lapp/keyboard/layout/runtime/ShortcutExpansionRuntime;->attachSettingsPreference(Ljava/lang/Object;Ljava/lang/Object;)V",
        )
    }
}