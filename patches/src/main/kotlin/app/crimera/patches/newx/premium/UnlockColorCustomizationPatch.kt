/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.premium

import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.bytecode.insertHook
import app.crimera.patches.common.isAssignableTo
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAllOrNull
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

// Parent packages move between releases (12.32 inserted `legacy/`), so the scope is the feature
// segment only, matched anywhere in the descriptor. The Function5/Function6 bridge shape alone is
// not unique: unrelated settings screens (privacy/chats/notifications) or R8-merged coroutines
// share it, so the feature segment is the discriminator and the premium-result shape is the guard.
private const val DISPLAY_SETTINGS_SCOPE = "/accessibility/display/"
private const val FUNCTION5_DESCRIPTOR = "Lkotlin/jvm/functions/Function5;"
private const val FUNCTION6_DESCRIPTOR = "Lkotlin/jvm/functions/Function6;"
private val SUPPORTED_COMBINER_INTERFACES = listOf(FUNCTION5_DESCRIPTOR, FUNCTION6_DESCRIPTOR)
private val COMBINER_PARAMETER_COUNTS = 5..6
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val BOOLEAN_DESCRIPTOR = "Ljava/lang/Boolean;"
private const val CONTINUATION_DESCRIPTOR = "Lkotlin/coroutines/Continuation;"

/**
 * The display settings state combines the premium flow with the theme preferences before the
 * Compose screen consumes it. The fifth/fourth Function5/6 argument is the all-tier premium result;
 * it is copied into DisplaySettingsState and controls whether the color selector is enabled.
 */
private fun premiumResultIndices(
    instructions: List<Instruction>,
    constructedType: String,
): List<Int> =
    instructions.indices.filter { invokeIndex ->
        val invoke = instructions[invokeIndex]
        if (invoke.opcode != Opcode.INVOKE_VIRTUAL) return@filter false

        val reference = invoke.getReference<MethodReference>() ?: return@filter false
        if (
            reference.definingClass != BOOLEAN_DESCRIPTOR ||
                reference.name != "booleanValue" ||
                reference.returnType != "Z" ||
                reference.parameterTypes.isNotEmpty()
        ) {
            return@filter false
        }

        val booleanCast = instructions.getOrNull(invokeIndex - 1)
        if (
            booleanCast?.opcode != Opcode.CHECK_CAST ||
                booleanCast.getReference<TypeReference>()?.type != BOOLEAN_DESCRIPTOR
        ) {
            return@filter false
        }

        val castRegister = booleanCast.registersUsed.firstOrNull()
        val invokeRegister = invoke.registersUsed.firstOrNull()
        if (castRegister == null || castRegister != invokeRegister) return@filter false

        val resultIndex = invokeIndex + 1
        val result = instructions.getOrNull(resultIndex)
        if (result?.opcode != Opcode.MOVE_RESULT) return@filter false
        if (result.registersUsed.firstOrNull() == null) return@filter false

        val continuationCast = instructions.getOrNull(invokeIndex + 2)
        if (
            continuationCast?.opcode != Opcode.CHECK_CAST ||
                continuationCast.getReference<TypeReference>()?.type != CONTINUATION_DESCRIPTOR
        ) {
            return@filter false
        }

        val newLambda = instructions.getOrNull(invokeIndex + 3)
        newLambda?.opcode == Opcode.NEW_INSTANCE &&
            newLambda.getReference<TypeReference>()?.type == constructedType
    }

internal fun displaySettingsScopedPremiumResultIndices(
    instructions: List<Instruction>,
    constructedType: String,
    scope: String = DISPLAY_SETTINGS_SCOPE,
): List<Int> {
    val resultPositions = premiumResultIndices(instructions, constructedType)
    if (constructedType.contains(scope)) return resultPositions
    return resultPositions.filterIndexed { position, invokeIndex ->
        val endIndex =
            if (position + 1 < resultPositions.size) {
                resultPositions[position + 1]
            } else {
                instructions.size
            }
        (invokeIndex + 3 until endIndex).any { index ->
            val instruction = instructions[index]
            val typeDescriptor = instruction.getReference<TypeReference>()?.type
            val methodRef = instruction.getReference<MethodReference>()
            (typeDescriptor != null && typeDescriptor.contains(scope)) ||
                (
                    methodRef != null && (
                        methodRef.definingClass.contains(scope) ||
                            methodRef.parameterTypes.any { it.toString().contains(scope) }
                        )
                    )
        }
    }
}

private fun isDisplaySettingsCombinerInterface(descriptor: String): Boolean =
    SUPPORTED_COMBINER_INTERFACES.any { iface -> isAssignableTo(descriptor, iface) }

private fun isDisplaySettingsStateCombiner(method: Method, classDef: ClassDef): Boolean {
    if (!isDisplaySettingsCombinerInterface(classDef.type)) return false
    if (method.returnType != OBJECT_DESCRIPTOR) return false
    val params = method.parameterTypes.map(CharSequence::toString)
    if (params.size !in COMBINER_PARAMETER_COUNTS || params.any { it != OBJECT_DESCRIPTOR }) return false

    val instructions = method.implementation?.instructions?.toList().orEmpty()
    return displaySettingsScopedPremiumResultIndices(instructions, classDef.type).isNotEmpty()
}

private object NewXDisplaySettingsPremiumStateFingerprint : Fingerprint(
    definingClass = DISPLAY_SETTINGS_SCOPE,
    returnType = OBJECT_DESCRIPTOR,
    custom = { method, classDef -> isDisplaySettingsStateCombiner(method, classDef) },
)

private object NewXDisplaySettingsInitializerFingerprint : Fingerprint(
    definingClass = DISPLAY_SETTINGS_SCOPE,
    name = "<init>",
    returnType = "V",
)

private fun resolveDisplaySettingsCombinerMethods(): List<MutableMethod> {
    val directMatches =
        NewXDisplaySettingsPremiumStateFingerprint.scopedMatchAllOrNull().orEmpty()
            .map { it.method }

    val screenAllocatedHolders =
        NewXDisplaySettingsInitializerFingerprint.scopedMatchAllOrNull().orEmpty()
            .flatMap { match ->
                val instructions = match.originalMethod.implementation?.instructions?.toList().orEmpty()
                instructions.mapNotNull { instruction ->
                    if (instruction.opcode != Opcode.INVOKE_DIRECT &&
                        instruction.opcode != Opcode.INVOKE_DIRECT_RANGE
                    ) {
                        return@mapNotNull null
                    }
                    val ref = instruction.getReference<MethodReference>() ?: return@mapNotNull null
                    if (ref.name != "<init>") return@mapNotNull null
                    if (ref.parameterTypes.none { it.toString().contains(DISPLAY_SETTINGS_SCOPE) }) {
                        return@mapNotNull null
                    }
                    if (!isDisplaySettingsCombinerInterface(ref.definingClass)) return@mapNotNull null
                    ref.definingClass
                }
            }.distinct()

    val indirectMatches =
        screenAllocatedHolders.flatMap { holderDescriptor ->
            val holderClass = classDefByOrNull(holderDescriptor) ?: return@flatMap emptyList()
            val mutableHolder = mutableClassDefBy(holderDescriptor)
            mutableHolder.methods.filter { method ->
                isDisplaySettingsStateCombiner(method, holderClass)
            }
        }

    return (directMatches + indirectMatches).distinctBy { method ->
        "${method.definingClass}->${method.name}(${method.parameterTypes.joinToString("")})${method.returnType}"
    }
}

/**
 * The Function5/Function6 bridge carries one premium-result case per display-settings coroutine.
 * 12.33 alpha.02 merged the legacy and current screens' combiners into one bridge with a two-case
 * switch, and 12.52.0 merged the coroutine into an external Function5 holder, so every scoped
 * premium-result arm is patched; each must own exactly one state write after its result.
 */
private fun unlockColorCustomization(method: MutableMethod) {
    val instructions = method.instructions.toList()
    val resultIndices = displaySettingsScopedPremiumResultIndices(instructions, method.definingClass)
    if (resultIndices.isEmpty()) {
        throw PatchException(
            "Expected at least one NewX display-settings premium result: $method",
        )
    }

    val overrides =
        resultIndices.mapIndexed { position, resultIndex ->
            val nextResultIndex = resultIndices.getOrNull(position + 1) ?: instructions.size
            val resultRegister =
                instructions[resultIndex].registersUsed.firstOrNull()
                    ?: throw PatchException("NewX display-settings premium result has no destination register")
            val stateWriteIndices =
                (resultIndex + 1 until nextResultIndex).filter { index ->
                    instructions[index].opcode == Opcode.IPUT_BOOLEAN
                }
            if (stateWriteIndices.size != 1) {
                throw PatchException(
                    "Expected one NewX display-settings premium state write after result " +
                        "$resultIndex, found ${stateWriteIndices.size}: $method",
                )
            }
            stateWriteIndices.single() to resultRegister
        }

    // Override the value immediately before it is stored; never split invoke/move-result.
    // `constInt` is register-aware, so it picks the same encoding the old `const/4`-vs-`const/16`
    // choice produced. `relocateBranchTargets = false` keeps the plain-insertion semantics of the
    // previous `addInstruction`: an incoming label stays on the store, so a path that branched
    // straight to it still skips the override. Highest index first keeps the others valid.
    overrides.sortedByDescending { (stateWriteIndex, _) -> stateWriteIndex }
        .forEach { (stateWriteIndex, resultRegister) ->
            method.insertHook(
                index = stateWriteIndex,
                relocateBranchTargets = false,
            ) {
                constInt(resultRegister, 1)
            }
        }
}

@Suppress("unused")
val newXUnlockColorCustomizationPatch =
    patch(
        name = "NewX: Unlock color customization",
        description = "Unlocks the built-in app color selector for non-Premium users.",
    ) {
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            val matches = resolveDisplaySettingsCombinerMethods()
            val target = requireExactlyOne("NewX display-settings state combiner", matches)
            unlockColorCustomization(target)
        }
    }

