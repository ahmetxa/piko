/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.blur

import app.morphe.patcher.patch.classDefForEach
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.settings.SettingReadRegisterConstraint
import app.crimera.patches.settings.ToggleSettingDefinition
import app.crimera.patches.settings.injectRead
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.common.requireExactlyOne
import app.crimera.bytecode.RegisterLimit
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val HAZE_SCOPE = "Ldev/chrisbanes/haze/"
private const val BOOLEAN_DESCRIPTOR = "Z"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val BOOLEAN_VALUE_OF_DESCRIPTOR = "Ljava/lang/Boolean;->valueOf(Z)Ljava/lang/Boolean;"
private const val COLLECTION_DESCRIPTOR = "Ljava/util/Collection;"
private const val RESOLVED_HAZE_BLUR_STYLE_MARKER = "ResolvedHazeBlurStyle(blurEnabled="

/**
 * 12.30 moved blur configuration off the Haze node property into the effect-scope recorder: the
 * scope lambda is invoked on a class that appends `(overrideKey, value)` entries to a list instead
 * of writing a node field. The boolean override is the only `(Z)V` method in the Haze scope that
 * boxes its parameter for an entry and appends the entry to the scope list, so this is the path
 * every `blurEnabled = ...` write takes.
 */
private fun Method.isHazeBlurEnabledRecorder(): Boolean {
    if (AccessFlags.STATIC.isSet(accessFlags) || !AccessFlags.PUBLIC.isSet(accessFlags)) return false
    if (returnType != "V" || parameterTypes.map(CharSequence::toString) != listOf(BOOLEAN_DESCRIPTOR)) {
        return false
    }

    val instructions = implementation?.instructions?.toList() ?: return false
    val inputRegister = p0Register + 1
    val boxCalls =
        instructions.filter { instruction ->
            instruction.opcode == Opcode.INVOKE_STATIC &&
                instruction.getReference<MethodReference>()?.toString() == BOOLEAN_VALUE_OF_DESCRIPTOR
        }
    if (boxCalls.size != 1) return false
    if ((boxCalls.single() as? Instruction35c)?.registerC != inputRegister) return false

    return instructions.any { instruction ->
        instruction.opcode == Opcode.INVOKE_INTERFACE &&
            instruction.getReference<MethodReference>()?.let { reference ->
                reference.definingClass == COLLECTION_DESCRIPTOR && reference.name == "add"
            } == true
    }
}

private fun Method.isResolvedHazeBlurStyleToString(): Boolean {
    if (name != "toString" || parameterTypes.isNotEmpty() || returnType != STRING_DESCRIPTOR) return false
    val instructions = implementation?.instructions ?: return false
    return instructions.any { instruction ->
        instruction.opcode == Opcode.CONST_STRING &&
            instruction.getReference<StringReference>()?.string == RESOLVED_HAZE_BLUR_STYLE_MARKER
    }
}

private fun resolveHazeBlurDisabledTarget(): Pair<Boolean, MutableMethod> {
    val recorderClasses = mutableListOf<String>()
    val styleClasses = mutableListOf<String>()
    classDefForEach { classDef ->
        if (!classDef.type.startsWith(HAZE_SCOPE)) return@classDefForEach
        if (classDef.methods.any { method -> method.implementation != null && method.isHazeBlurEnabledRecorder() }) {
            recorderClasses += classDef.type
        }
        if (classDef.methods.any { method -> method.isResolvedHazeBlurStyleToString() }) {
            styleClasses += classDef.type
        }
    }
    if (recorderClasses.isNotEmpty()) {
        val recorderClass =
            requireExactlyOne("NewX Haze blur override recorder class", recorderClasses) { it }
        val recorderMethods =
            mutableClassDefBy(recorderClass).methods.filter { method ->
                method.isHazeBlurEnabledRecorder()
            }
        return false to requireExactlyOne("NewX Haze blur override recorder setter", recorderMethods) {
            it.toString()
        }
    }
    val styleClass =
        requireExactlyOne("NewX Haze blur style class", styleClasses) { it }
    val styleMutableClass = mutableClassDefBy(styleClass)
    val constructors = styleMutableClass.methods.filter { it.name == "<init>" && it.returnType == "V" }
    return true to requireExactlyOne("NewX Haze blur style constructor", constructors) { it.toString() }
}

private fun resolveHazeStyleBlurEnabledField(styleClassType: String): FieldReference {
    val styleClass = mutableClassDefBy(styleClassType)
    val toStringMethod =
        requireExactlyOne(
            "NewX Haze blur style toString",
            styleClass.methods.filter { it.isResolvedHazeBlurStyleToString() },
        ) { it.toString() }
    val instructions =
        toStringMethod.implementation?.instructions?.toList()
            ?: throw PatchException("NewX Haze blur style toString has no implementation")
    val markerIndex =
        requireExactlyOne(
            "NewX Haze blurEnabled toString marker",
            instructions.mapIndexedNotNull { index, instruction ->
                index.takeIf {
                    instruction.opcode == Opcode.CONST_STRING &&
                        instruction.getReference<StringReference>()?.string == RESOLVED_HAZE_BLUR_STYLE_MARKER
                }
            },
        ) { "index $it" }
    val blurEnabledRead =
        (markerIndex + 1 until instructions.size)
            .firstNotNullOfOrNull { index ->
                val instruction = instructions[index]
                if (instruction.opcode != Opcode.IGET_BOOLEAN) return@firstNotNullOfOrNull null
                val field = instruction.getReference<FieldReference>() ?: return@firstNotNullOfOrNull null
                field.takeIf { it.definingClass == styleClassType && it.type == BOOLEAN_DESCRIPTOR }
            }
            ?: throw PatchException("NewX Haze blurEnabled field read not found after marker in $styleClassType")
    return blurEnabledRead
}

private fun patchHazeBlurStyleConstructor(
    method: MutableMethod,
    disableBlur: ToggleSettingDefinition,
) {
    val blurEnabledField = resolveHazeStyleBlurEnabledField(method.definingClass)
    val instructions =
        method.implementation?.instructions?.toList()
            ?: throw PatchException("NewX Haze blur style constructor has no implementation")
    val returnIndex =
        requireExactlyOne(
            "NewX Haze blur style constructor return",
            instructions.mapIndexedNotNull { index, instruction ->
                index.takeIf { instruction.opcode == Opcode.RETURN_VOID }
            },
        ) { "index $it" }
    val receiverRegister = method.p0Register
    val read =
        disableBlur.injectRead(
            method = method,
            index = returnIndex,
            excludedRegisters = listOf(receiverRegister),
            registerConstraint = SettingReadRegisterConstraint.FOUR_BIT,
        )
    method.insertHook(
        index = read.nextIndex,
        relocateBranchTargets = false,
    ) {
        ifEqz(read.register, Target.Original)
        val targetReceiver =
            if (receiverRegister in 0..15) {
                receiverRegister
            } else {
                scratchRegister(RegisterLimit.FOUR_BIT).also {
                    move(it, receiverRegister, method.definingClass)
                }
            }
        constInt(read.register, 0)
        iput(read.register, targetReceiver, blurEnabledField)
    }
}

private fun patchHazeBlurSetter(
    method: MutableMethod,
    disableBlur: ToggleSettingDefinition,
) {
    val receiverRegister = method.p0Register
    val inputRegister = receiverRegister + 1
    if (inputRegister > 255) {
        throw PatchException(
            "NewX Haze blur setter input register exceeds bytecode limits: v$inputRegister",
        )
    }

    val read =
        disableBlur.injectRead(
            method = method,
            index = 0,
            excludedRegisters = listOf(receiverRegister, inputRegister),
            registerConstraint = SettingReadRegisterConstraint.FOUR_BIT,
        )
    if (read.register == receiverRegister || read.register == inputRegister) {
        throw PatchException(
            "NewX Haze blur setting register aliases a setter parameter: v${read.register}",
        )
    }

    // The old external label was anchored on the setter's original first instruction, which is
    // exactly the instruction the injected read left behind its own block, so
    // `Target.Original` addresses it. The plain insertion kept incoming labels on that
    // instruction, so the branch policy stays `false`.
    method.insertHook(
        index = read.nextIndex,
        relocateBranchTargets = false,
    ) {
        ifEqz(read.register, Target.Original)
        constInt(inputRegister, 0)
    }
}

@Suppress("unused")
val newXDisableBlurPatch =
    patch(
        name = "NewX: Disable blur effects",
        description =
            "Disables Haze blur in NewX Compose UI while preserving configured fallback tint and scrim effects.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val disableBlur =
            newXToggle(
                id = "newx.appearance.disable_blur",
                category = Categories.APPEARANCE,
                strings = settingStrings("piko_newx_disable_blur"),
                order = 100,
                defaultValue = false,
                rebootApp = true,
            )

        execute {
            val (isStyleConstructor, target) = resolveHazeBlurDisabledTarget()
            if (isStyleConstructor) {
                patchHazeBlurStyleConstructor(target, disableBlur)
            } else {
                patchHazeBlurSetter(target, disableBlur)
            }
        }
    }
