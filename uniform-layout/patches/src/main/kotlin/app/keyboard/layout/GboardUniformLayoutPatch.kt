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
