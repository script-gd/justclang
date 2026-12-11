// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/IR/CallingConv.h>
#include <llvm/IR/InlineAsm.h>
#include <llvm/Support/Error.h>

#include <array>

namespace justclang::ir {
namespace {

using namespace llvm;

template <typename Action>
decltype(auto) withCallable(jlong id, Action &&action) {
    auto &target = value(id);
    if (auto *function = dyn_cast<Function>(&target)) return action(*function);
    if (auto *call = dyn_cast<CallBase>(&target)) return action(*call);
    throw std::invalid_argument("Expected an LLVM function or call site");
}

jint JNICALL getCallingConv(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        return withCallable(id, [](auto &target) { return static_cast<jint>(target.getCallingConv()); });
    });
}

void JNICALL setCallingConv(JNIEnv *env, jclass, jlong id, jint convention) {
    guarded(env, [&] {
        if (convention < 0 || convention > CallingConv::MaxID)
            throw std::invalid_argument("LLVM calling convention ID must be in [0, 1023]");
        withCallable(id, [&](auto &target) { target.setCallingConv(static_cast<CallingConv::ID>(convention)); });
    });
}

jint JNICALL getTailCallKind(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return static_cast<jint>(asValue<CallInst>(id).getTailCallKind()); });
}

void JNICALL setTailCallKind(JNIEnv *env, jclass, jlong id, jint kind) {
    guarded(env, [&] {
        constexpr std::array kinds{CallInst::TCK_None, CallInst::TCK_Tail, CallInst::TCK_MustTail, CallInst::TCK_NoTail};
        if (kind < 0 || static_cast<std::size_t>(kind) >= kinds.size())
            throw std::invalid_argument("Invalid LLVM tail-call kind");
        asValue<CallInst>(id).setTailCallKind(kinds[static_cast<std::size_t>(kind)]);
    });
}

jlong JNICALL getCalledOperand(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<CallBase>(id).getCalledOperand()); });
}

jlong JNICALL getCalledFunction(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<CallBase>(id).getCalledFunction()); });
}

jlong JNICALL getCallFunctionType(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberType(asValue<CallBase>(id).getFunctionType()); });
}

jlong JNICALL getArgOperand(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &call = asValue<CallBase>(id);
        if (index < 0 || static_cast<unsigned>(index) >= call.arg_size())
            throw std::out_of_range("LLVM call argument index out of range");
        return rememberValue(call.getArgOperand(static_cast<unsigned>(index)));
    });
}

jlongArray JNICALL getCallArguments(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &call = asValue<CallBase>(id);
        std::vector<jlong> result;
        result.reserve(call.arg_size());
        for (auto &argument : call.args()) result.push_back(rememberValue(argument.get()));
        return toJavaLongArray(env, result);
    });
}

jobjectArray JNICALL getBundleTags(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jobjectArray {
        auto &call = asValue<CallBase>(id);
        auto element = env->FindClass("java/lang/String");
        if (!element) return nullptr;
        auto result = env->NewObjectArray(static_cast<jsize>(call.getNumOperandBundles()), element, nullptr);
        if (!result) return nullptr;
        for (unsigned index = 0; index < call.getNumOperandBundles(); ++index) {
            auto tag = toJavaString(env, call.getOperandBundleAt(index).getTagName().str());
            if (!tag) return nullptr;
            env->SetObjectArrayElement(result, static_cast<jsize>(index), tag);
            env->DeleteLocalRef(tag);
            if (env->ExceptionCheck()) return nullptr;
        }
        return result;
    });
}

jobjectArray JNICALL getBundleOperands(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jobjectArray {
        auto &call = asValue<CallBase>(id);
        auto element = env->FindClass("[J");
        if (!element) return nullptr;
        auto result = env->NewObjectArray(static_cast<jsize>(call.getNumOperandBundles()), element, nullptr);
        if (!result) return nullptr;
        for (unsigned index = 0; index < call.getNumOperandBundles(); ++index) {
            auto bundle = call.getOperandBundleAt(index);
            std::vector<jlong> operands;
            operands.reserve(bundle.Inputs.size());
            for (const auto &input : bundle.Inputs) operands.push_back(rememberValue(input.get()));
            auto values = toJavaLongArray(env, operands);
            if (!values) return nullptr;
            env->SetObjectArrayElement(result, static_cast<jsize>(index), values);
            env->DeleteLocalRef(values);
            if (env->ExceptionCheck()) return nullptr;
        }
        return result;
    });
}

jlong JNICALL inlineAsm(JNIEnv *env, jclass, jlong typeId, jstring assembly, jstring constraints,
                       jboolean hasSideEffects, jboolean alignStack, jint dialect, jboolean canThrow) {
    return guarded(env, [&] {
        auto &signature = asType<FunctionType>(typeId);
        auto text = utf8(env, assembly);
        auto constraintText = utf8(env, constraints);
        if (dialect < 0 || dialect > 1) throw std::invalid_argument("Invalid LLVM inline assembly dialect");
        if (auto error = InlineAsm::verify(&signature, constraintText))
            throw std::invalid_argument(toString(std::move(error)));
        return rememberValue(InlineAsm::get(&signature, text, constraintText, hasSideEffects, alignStack,
                                            static_cast<InlineAsm::AsmDialect>(dialect), canThrow));
    });
}

jlong JNICALL inlineAsmType(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberType(asValue<InlineAsm>(id).getFunctionType()); });
}

jstring JNICALL inlineAsmString(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, asValue<InlineAsm>(id).getAsmString()); });
}

jstring JNICALL inlineAsmConstraints(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, asValue<InlineAsm>(id).getConstraintString()); });
}

jint JNICALL inlineAsmFlags(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jint {
        auto &assembly = asValue<InlineAsm>(id);
        return (assembly.hasSideEffects() ? 1 : 0) | (assembly.isAlignStack() ? 2 : 0)
               | (assembly.getDialect() == InlineAsm::AD_Intel ? 4 : 0) | (assembly.canThrow() ? 8 : 0);
    });
}

std::vector<Value *> decodeOperands(JNIEnv *env, IRBuilder<> &ir, jlongArray ids) {
    std::vector<Value *> operands;
    for (auto id : longArray(env, ids)) {
        auto &operand = value(id);
        checkBuilderOperand(ir, operand);
        operands.push_back(&operand);
    }
    return operands;
}

void checkResultName(const FunctionType &signature, StringRef name) {
    if (signature.getReturnType()->isVoidTy() && !name.empty())
        throw std::invalid_argument("A void call site cannot have a result name");
}

jlong JNICALL createCall(JNIEnv *env, jclass, jlong id, jlong typeId, jlong calleeId, jlongArray argumentIds,
                         jobjectArray tags, jobjectArray bundleOperands, jstring label) {
    return guarded(env, [&] {
        auto &ir = builder(id);
        checkBuilderInsertion(ir, false);
        auto &callee = value(calleeId);
        checkBuilderOperand(ir, callee);
        auto arguments = decodeOperands(env, ir, argumentIds);
        auto *signature = checkCallSignature(ir, typeId, &callee, arguments);
        auto name = utf8(env, label);
        checkResultName(*signature, name);
        auto bundles = decodeOperandBundles(env, ir, tags, bundleOperands);
        return rememberValue(ir.CreateCall(signature, &callee, arguments, bundles, name));
    });
}

jlong JNICALL createInvoke(JNIEnv *env, jclass, jlong id, jlong typeId, jlong calleeId,
                           jlong normalId, jlong unwindId, jlongArray argumentIds,
                           jobjectArray tags, jobjectArray bundleOperands, jstring label) {
    return guarded(env, [&] {
        auto &ir = builder(id);
        checkBuilderInsertion(ir, true);
        auto &normal = asValue<BasicBlock>(normalId);
        auto &unwind = asValue<BasicBlock>(unwindId);
        if (normal.getParent() != ir.GetInsertBlock()->getParent() ||
            unwind.getParent() != ir.GetInsertBlock()->getParent())
            throw std::invalid_argument("LLVM invoke successors must be in the caller's function");
        auto &callee = value(calleeId);
        checkBuilderOperand(ir, callee);
        auto arguments = decodeOperands(env, ir, argumentIds);
        auto *signature = checkCallSignature(ir, typeId, &callee, arguments);
        auto name = utf8(env, label);
        checkResultName(*signature, name);
        auto bundles = decodeOperandBundles(env, ir, tags, bundleOperands);
        return rememberValue(ir.CreateInvoke(signature, &callee, &normal, &unwind, arguments, bundles, name));
    });
}

} // namespace

std::vector<llvm::OperandBundleDef> decodeOperandBundles(JNIEnv *env, llvm::IRBuilder<> &ir,
                                                        jobjectArray tags, jobjectArray bundleOperands) {
    if (!tags || !bundleOperands || env->GetArrayLength(tags) != env->GetArrayLength(bundleOperands))
        throw std::invalid_argument("Invalid LLVM operand bundles");
    std::vector<llvm::OperandBundleDef> bundles;
    const auto count = env->GetArrayLength(tags);
    bundles.reserve(count);
    for (jsize index = 0; index < count; ++index) {
        auto text = static_cast<jstring>(env->GetObjectArrayElement(tags, index));
        if (env->ExceptionCheck()) throw std::runtime_error("Unable to read LLVM operand bundle tag");
        auto tag = utf8(env, text);
        env->DeleteLocalRef(text);
        auto values = static_cast<jlongArray>(env->GetObjectArrayElement(bundleOperands, index));
        if (env->ExceptionCheck()) throw std::runtime_error("Unable to read LLVM operand bundle operands");
        auto operands = decodeOperands(env, ir, values);
        env->DeleteLocalRef(values);
        for (const auto *operand : operands) {
            if (!operand->getType()->isFirstClassType())
                throw std::invalid_argument("LLVM operand bundle values must have first-class types");
        }
        bundles.emplace_back(std::move(tag), std::move(operands));
    }
    return bundles;
}

bool registerAbi(JNIEnv *env) {
    static const JNINativeMethod methods[] = {
        IR_JNI_METHOD("getCallingConv", "(J)I", getCallingConv),
        IR_JNI_METHOD("setCallingConv", "(JI)V", setCallingConv),
        IR_JNI_METHOD("getTailCallKind", "(J)I", getTailCallKind),
        IR_JNI_METHOD("setTailCallKind", "(JI)V", setTailCallKind),
        IR_JNI_METHOD("getCalledOperand", "(J)J", getCalledOperand),
        IR_JNI_METHOD("getCalledFunction", "(J)J", getCalledFunction),
        IR_JNI_METHOD("getCallFunctionType", "(J)J", getCallFunctionType),
        IR_JNI_METHOD("getArgOperand", "(JI)J", getArgOperand),
        IR_JNI_METHOD("getCallArguments", "(J)[J", getCallArguments),
        IR_JNI_METHOD("getBundleTags", "(J)[Ljava/lang/String;", getBundleTags),
        IR_JNI_METHOD("getBundleOperands", "(J)[[J", getBundleOperands),
        IR_JNI_METHOD("inlineAsm", "(JLjava/lang/String;Ljava/lang/String;ZZIZ)J", inlineAsm),
        IR_JNI_METHOD("inlineAsmType", "(J)J", inlineAsmType),
        IR_JNI_METHOD("inlineAsmString", "(J)Ljava/lang/String;", inlineAsmString),
        IR_JNI_METHOD("inlineAsmConstraints", "(J)Ljava/lang/String;", inlineAsmConstraints),
        IR_JNI_METHOD("inlineAsmFlags", "(J)I", inlineAsmFlags),
        IR_JNI_METHOD("createCall", "(JJJ[J[Ljava/lang/String;[[JLjava/lang/String;)J", createCall),
        IR_JNI_METHOD("createInvoke", "(JJJJJ[J[Ljava/lang/String;[[JLjava/lang/String;)J", createInvoke),
    };
    return registerMethods(env, "gd/script/justclang/llvm/AbiNative", methods, std::size(methods));
}
} // namespace justclang::ir
