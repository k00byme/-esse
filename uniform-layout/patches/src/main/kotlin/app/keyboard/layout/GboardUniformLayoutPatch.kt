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
 * Expands only after a real word boundary and adds controls to the native
 * Text correction page. It never rewrites a bare character commit.
 */
val gboardShortcutExpansionPatch = bytecodePatch(
    name = "Portuguese Shortcut Expansion",
    description = "Expands typed shortcuts after separators and expands exact whole-word suggestions immediately on selection; includes a visible shortcut list and writing profiles.",
    default = true,
) {
    compatibleWith(gboardCompatibility)
    extendWith("extensions/uniform-runtime/uniform-runtime.mpe")

    execute {
        fun zeroArgValue(instance: Any, name: String): Any? = runCatching {
            instance.javaClass.methods.firstOrNull {
                it.name == name && it.parameterCount == 0
            }?.invoke(instance)
        }.getOrNull()

        fun methodReference(instruction: Any): Any? =
            zeroArgValue(instruction, "getReference")

        fun referenceValue(reference: Any, name: String): Any? =
            zeroArgValue(reference, name)

        fun stringList(value: Any?): List<String>? =
            (value as? Iterable<*>)?.map { it.toString() }

        fun isSuggestionCommitReference(reference: Any?): Boolean {
            if (reference == null) return false
            val owner = referenceValue(reference, "getDefiningClass")?.toString()
            val name = referenceValue(reference, "getName")?.toString()
            val parameters = stringList(referenceValue(reference, "getParameterTypes"))
            val returnType = referenceValue(reference, "getReturnType")?.toString()

            val directInputConnectionCommit =
                owner == "Landroid/view/inputmethod/InputConnection;"
                    && name == "commitText"
                    && parameters == listOf("Ljava/lang/CharSequence;", "I")
                    && returnType == "Z"

            // Lpcr.run may call the existing InputConnectionUtil wrapper rather
            // than invoking InputConnection directly. Observe both forms.
            val inputConnectionUtilCommit =
                owner == "Lpdd;"
                    && name == "f"
                    && parameters == listOf(
                        "Landroid/view/inputmethod/InputConnection;",
                        "Ljava/lang/CharSequence;",
                        "I",
                    )
                    && returnType == "V"

            return directInputConnectionCommit || inputConnectionUtilCommit
        }

        fun hasSuggestionCommit(method: Any): Boolean {
            val implementation = zeroArgValue(method, "getImplementation") ?: return false
            val instructions = zeroArgValue(implementation, "getInstructions") as? Iterable<*>
                ?: return false
            return instructions.any { it != null && isSuggestionCommitReference(methodReference(it)) }
        }

        fun intValue(instance: Any, name: String): Int? =
            (zeroArgValue(instance, name) as? Number)?.toInt()

        fun commitRegisters(instruction: Any): Pair<Int, Int>? {
            // invoke-interface and invoke-static (35c) store explicit registers C/D.
            val receiver = intValue(instruction, "getRegisterC")
            val text = intValue(instruction, "getRegisterD")
            if (receiver != null && text != null) return receiver to text

            // invoke-*/range (3rc) stores a contiguous register range.
            val start = intValue(instruction, "getStartRegister")
            val count = intValue(instruction, "getRegisterCount")
            if (start != null && count != null && count >= 2) {
                return start to (start + 1)
            }
            return null
        }

        val suggestionRun = Fingerprint(
            definingClass = "Lpcr;",
            name = "run",
            returnType = "V",
            parameters = emptyList(),
            custom = { candidate, _ -> hasSuggestionCommit(candidate) },
        )
        check(suggestionRun.method.implementation != null) {
            "Lpcr;->run with a commitText call was not found in Gboard 18.5.4"
        }

        val suggestionMethod = suggestionRun.method
        val suggestionInstructions = suggestionMethod.implementation!!.instructions.toList()
        val suggestionCallIndices = suggestionInstructions.mapIndexedNotNull { index, instruction ->
            val reference = methodReference(instruction) ?: return@mapIndexedNotNull null
            if (isSuggestionCommitReference(reference)) index else null
        }
        check(suggestionCallIndices.isNotEmpty()) {
            "Lpcr;->run has no InputConnection.commitText or Lpdd;->f call"
        }

        suggestionCallIndices.asReversed().forEach { index ->
            val instruction = suggestionInstructions[index]
            val registers = commitRegisters(instruction)
                ?: error("Could not read commitText registers in Lpcr;->run")
            val connectionRegister = registers.first
            val textRegister = registers.second
            val call = when {
                connectionRegister <= 15 && textRegister <= 15 ->
                    "invoke-static {v$connectionRegister, v$textRegister}, Lapp/keyboard/layout/runtime/ShortcutExpansionRuntime;->expandAfterSuggestionCommit(Ljava/lang/Object;Ljava/lang/CharSequence;)V"
                textRegister == connectionRegister + 1 ->
                    "invoke-static/range {v$connectionRegister .. v$textRegister}, Lapp/keyboard/layout/runtime/ShortcutExpansionRuntime;->expandAfterSuggestionCommit(Ljava/lang/Object;Ljava/lang/CharSequence;)V"
                else -> error(
                    "Lpcr;->run commitText uses non-contiguous registers above v15; refusing an unsafe hook"
                )
            }

            val next = suggestionInstructions.getOrNull(index + 1)
            val hasMoveResult = next != null && runCatching {
                zeroArgValue(next, "getOpcode")?.toString()?.contains("MOVE_RESULT", ignoreCase = true) == true
            }.getOrDefault(false)
            val insertionIndex = index + if (hasMoveResult) 2 else 1
            suggestionMethod.addInstructions(insertionIndex, call)
        }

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
        val method = commitText.method
        val instructions = method.implementation!!.instructions.toList()
        val commitCallIndices = instructions.mapIndexedNotNull { index, instruction ->
            // Reflect over dexlib's reference instruction without adding a new
            // compile-time dependency to the Morphe patch module.
            val reference = runCatching {
                instruction.javaClass.methods
                    .firstOrNull { it.name == "getReference" && it.parameterCount == 0 }
                    ?.invoke(instruction)
            }.getOrNull() ?: return@mapIndexedNotNull null

            fun referenceValue(name: String): Any? = runCatching {
                reference.javaClass.methods
                    .first { it.name == name && it.parameterCount == 0 }
                    .invoke(reference)
            }.getOrNull()

            val parameters = (referenceValue("getParameterTypes") as? Iterable<*>)
                ?.map { it.toString() }
            if (referenceValue("getDefiningClass") == "Landroid/view/inputmethod/InputConnection;"
                && referenceValue("getName") == "commitText"
                && parameters == listOf("Ljava/lang/CharSequence;", "I")
                && referenceValue("getReturnType") == "Z"
            ) index else null
        }
        check(commitCallIndices.isNotEmpty()) {
            "Lpdd;->f não contém chamada a InputConnection.commitText(CharSequence, int); gancho pós-commit não aplicado"
        }

        // Insert after every real InputConnection.commitText invocation.
        // Keep move-result adjacent to its invoke instruction.
        commitCallIndices.asReversed().forEach { index ->
            val next = instructions.getOrNull(index + 1)
            val hasMoveResult = next != null && next.opcode.name.startsWith("MOVE_RESULT")
            val insertionIndex = index + if (hasMoveResult) 2 else 1
            method.addInstructions(
                insertionIndex,
                "invoke-static {p0, p1}, Lapp/keyboard/layout/runtime/ShortcutExpansionRuntime;->expandAfterCommit(Ljava/lang/Object;Ljava/lang/CharSequence;)V",
            )
        }

        // Base PreferenceFragment hook: the screen already exists as this argument.
        val settingsBase = Fingerprint(
            definingClass = "Lcom/google/android/libraries/inputmethod/preferencewidgets/CommonPreferenceFragment;",
            name = "az",
            returnType = "V",
            parameters = listOf("Landroidx/preference/PreferenceScreen;"),
        )
        check(settingsBase.method.implementation != null) {
            "CommonPreferenceFragment preference hook has no implementation"
        }
        settingsBase.method.addInstructions(
            0,
            "invoke-static {p0, p1}, Lapp/keyboard/layout/runtime/ShortcutExpansionRuntime;->attachSettingsPreference(Ljava/lang/Object;Ljava/lang/Object;)V",
        )


    }
}