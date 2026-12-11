// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/STLExtras.h>
#include <llvm/IR/CFG.h>
#include <llvm/IR/Instructions.h>
#include <llvm/IR/Verifier.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/Transforms/Utils/BasicBlockUtils.h>
#include <llvm/Transforms/Utils/Local.h>

namespace justclang::ir {
namespace {
using namespace llvm;

void requireDefinition(const Function *function) {
    if (!function || !function->getParent() || function->isDeclaration())
        throw std::invalid_argument("An attached LLVM function definition is required");
    std::string diagnostics;
    raw_string_ostream out(diagnostics);
    if (verifyFunction(*function, &out))
        throw std::logic_error(diagnostics.empty() ? "LLVM function verification failed" : diagnostics);
}

Instruction &branchOrSwitch(BasicBlock &block) {
    auto *terminator = block.getTerminator();
    if (!isa_and_nonnull<BranchInst, SwitchInst>(terminator))
        throw std::invalid_argument("Expected an edge from an LLVM branch or switch");
    return *terminator;
}

void requireOrdinaryDestination(const BasicBlock &target) {
    if (target.isEHPad())
        throw std::invalid_argument("An edge to an LLVM exception pad cannot be split by this operation");
}

jlong JNICALL splitEdge(JNIEnv *env, jclass, jlong fromId, jlong toId, jstring name) {
    return guarded(env, [&] {
        auto &from = asValue<BasicBlock>(fromId);
        auto &to = asValue<BasicBlock>(toId);
        auto *function = from.getParent();
        if (!function || to.getParent() != function)
            throw std::invalid_argument("Expected blocks in the same LLVM function");
        requireDefinition(function);
        auto &terminator = branchOrSwitch(from);
        requireOrdinaryDestination(to);
        if (llvm::count(successors(&terminator), &to) != 1)
            throw std::invalid_argument("Expected exactly one LLVM CFG edge between the blocks");
        return rememberValue(SplitEdge(&from, &to, nullptr, nullptr, nullptr, utf8(env, name)));
    });
}

jlong JNICALL splitCriticalEdge(JNIEnv *env, jclass, jlong id, jint index, jstring name) {
    return guarded(env, [&] {
        auto &terminator = asValue<Instruction>(id);
        auto *block = terminator.getParent();
        requireDefinition(block ? block->getParent() : nullptr);
        if (&branchOrSwitch(*block) != &terminator)
            throw std::invalid_argument("An LLVM branch or switch terminator is required");
        if (index < 0 || static_cast<unsigned>(index) >= terminator.getNumSuccessors())
            throw std::out_of_range("LLVM edge index is outside the terminator's successors");
        const auto successorIndex = static_cast<unsigned>(index);
        requireOrdinaryDestination(*terminator.getSuccessor(successorIndex));
        return rememberValue(SplitCriticalEdge(&terminator, successorIndex,
                                               CriticalEdgeSplittingOptions{}, utf8(env, name)));
    });
}

jboolean JNICALL mergeBlockIntoPredecessor(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &block = asValue<BasicBlock>(id);
        auto *function = block.getParent();
        requireDefinition(function);
        auto *predecessor = block.getUniquePredecessor();
        if (!predecessor || block.isEHPad() ||
            !isa<BranchInst, SwitchInst>(predecessor->getTerminator()))
            return JNI_FALSE;
        if (!MergeBlockIntoPredecessor(&block))
            return JNI_FALSE;
        pruneErasedValues(function->getContext());
        return JNI_TRUE;
    });
}

jboolean JNICALL removeUnreachableBlocks(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &function = asValue<Function>(id);
        requireDefinition(&function);
        if (!llvm::removeUnreachableBlocks(function))
            return JNI_FALSE;
        pruneErasedValues(function.getContext());
        return JNI_TRUE;
    });
}

} // namespace

bool registerCfgTransforms(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("splitEdge", "(JJLjava/lang/String;)J", splitEdge),
        IR_JNI_METHOD("splitCriticalEdge", "(JILjava/lang/String;)J", splitCriticalEdge),
        IR_JNI_METHOD("mergeBlockIntoPredecessor", "(J)Z", mergeBlockIntoPredecessor),
        IR_JNI_METHOD("removeUnreachableBlocks", "(J)Z", removeUnreachableBlocks),
    };
    return registerMethods(env, "gd/script/justclang/llvm/CfgTransformNative", methods, std::size(methods));
}

} // namespace justclang::ir
