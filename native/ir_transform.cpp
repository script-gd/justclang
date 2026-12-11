// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/SmallVector.h>
#include <llvm/Analysis/ConstantFolding.h>
#include <llvm/Analysis/InstructionSimplify.h>
#include <llvm/Analysis/TargetLibraryInfo.h>
#include <llvm/Analysis/ValueTracking.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/Verifier.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/TargetParser/Triple.h>
#include <llvm/Transforms/Utils/Local.h>

namespace justclang::ir {
namespace {

llvm::Function &attachedFunction(llvm::BasicBlock *block) {
    auto *function = block ? block->getParent() : nullptr;
    if (!function || !function->getParent()) {
        throw std::invalid_argument("An LLVM instruction or block attached to a module is required");
    }
    return *function;
}

struct LocalQuery {
    const llvm::DataLayout &layout;
    llvm::TargetLibraryInfoImpl libraryImpl;
    llvm::TargetLibraryInfo library;

    explicit LocalQuery(const llvm::Function &function)
        : layout(function.getParent()->getDataLayout()),
          libraryImpl(llvm::Triple(function.getParent()->getTargetTriple())), library(libraryImpl, &function) {}
};

void verifyFunctionForCfgTransform(const llvm::Function &function) {
    std::string diagnostics;
    llvm::raw_string_ostream out(diagnostics);
    if (llvm::verifyFunction(function, &out)) {
        throw std::logic_error(diagnostics.empty() ? "LLVM function verification failed" : diagnostics);
    }
}

jlong JNICALL simplifyInstruction(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &instruction = asValue<llvm::Instruction>(id);
        const LocalQuery query(attachedFunction(instruction.getParent()));
        return rememberValue(llvm::simplifyInstruction(&instruction, {query.layout, &query.library, nullptr,
                             nullptr, &instruction}));
    });
}

jlong JNICALL constantFoldInstruction(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &instruction = asValue<llvm::Instruction>(id);
        const LocalQuery query(attachedFunction(instruction.getParent()));
        return rememberValue(llvm::ConstantFoldInstruction(&instruction, query.layout, &query.library));
    });
}

jboolean JNICALL isInstructionTriviallyDead(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &instruction = asValue<llvm::Instruction>(id);
        const LocalQuery query(attachedFunction(instruction.getParent()));
        return llvm::isInstructionTriviallyDead(&instruction, &query.library);
    });
}

jboolean JNICALL wouldInstructionBeTriviallyDead(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &instruction = asValue<llvm::Instruction>(id);
        const LocalQuery query(attachedFunction(instruction.getParent()));
        return llvm::wouldInstructionBeTriviallyDead(&instruction, &query.library);
    });
}

jboolean JNICALL recursivelyDeleteTriviallyDeadInstructions(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &instruction = asValue<llvm::Instruction>(id);
        const LocalQuery query(attachedFunction(instruction.getParent()));
        return llvm::RecursivelyDeleteTriviallyDeadInstructions(&instruction, &query.library);
    });
}

jboolean JNICALL constantFoldTerminator(JNIEnv *env, jclass, jlong id, jboolean deleteDeadConditions) {
    return guarded(env, [&]() -> jboolean {
        auto &block = asValue<llvm::BasicBlock>(id);
        auto &function = attachedFunction(&block);
        verifyFunctionForCfgTransform(function);
        const LocalQuery query(function);
        return llvm::ConstantFoldTerminator(&block, deleteDeadConditions != JNI_FALSE, &query.library);
    });
}

jboolean JNICALL isSafeToSpeculativelyExecute(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &instruction = asValue<llvm::Instruction>(id);
        const LocalQuery query(attachedFunction(instruction.getParent()));
        return llvm::isSafeToSpeculativelyExecute(&instruction, static_cast<const llvm::Instruction *>(nullptr),
                                                   nullptr, nullptr, &query.library);
    });
}

jboolean JNICALL mayReadFromMemory(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<llvm::Instruction>(id).mayReadFromMemory(); });
}

jboolean JNICALL mayWriteToMemory(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<llvm::Instruction>(id).mayWriteToMemory(); });
}

jboolean JNICALL mayHaveSideEffects(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<llvm::Instruction>(id).mayHaveSideEffects(); });
}

jboolean JNICALL isIdenticalTo(JNIEnv *env, jclass, jlong id, jlong other) {
    return guarded(env, [&]() -> jboolean {
        return asValue<llvm::Instruction>(id).isIdenticalTo(&asValue<llvm::Instruction>(other));
    });
}

jboolean JNICALL hasSameMetadata(JNIEnv *env, jclass, jlong id, jlong other) {
    return guarded(env, [&]() -> jboolean {
        llvm::SmallVector<std::pair<unsigned, llvm::MDNode *>, 4> left, right;
        asValue<llvm::Instruction>(id).getAllMetadataOtherThanDebugLoc(left);
        asValue<llvm::Instruction>(other).getAllMetadataOtherThanDebugLoc(right);
        return left == right;
    });
}

bool isMustTailCall(const llvm::Instruction *instruction) {
    const auto *call = llvm::dyn_cast_if_present<llvm::CallInst>(instruction);
    return call && call->isMustTailCall();
}

bool followsMustTailCall(const llvm::Instruction &instruction) {
    const auto *previous = instruction.getPrevNonDebugInstruction();
    return isMustTailCall(previous) || (llvm::isa_and_present<llvm::BitCastInst>(previous)
        && isMustTailCall(previous->getPrevNonDebugInstruction()));
}

void JNICALL moveInstruction(JNIEnv *env, jclass, jlong id, jlong anchorId, jboolean after) {
    guarded(env, [&] {
        auto &instruction = asValue<llvm::Instruction>(id);
        auto &anchor = asValue<llvm::Instruction>(anchorId);
        if (&attachedFunction(instruction.getParent()) != &attachedFunction(anchor.getParent())) {
            throw std::invalid_argument("LLVM instruction moves require one function");
        }
        if (&instruction == &anchor) return;
        if (instruction.isTerminator() || llvm::isa<llvm::PHINode>(instruction)
                || instruction.isEHPad() || instruction.isDebugOrPseudoInst()
                || isMustTailCall(&instruction) || followsMustTailCall(instruction)) {
            throw std::invalid_argument("Expected an ordinary movable LLVM instruction");
        }
        if (after && anchor.isTerminator()) {
            throw std::invalid_argument("An LLVM instruction cannot follow a terminator");
        }
        auto *next = after ? anchor.getNextNode() : &anchor;
        while (next && next->isDebugOrPseudoInst()) next = next->getNextNode();
        if (next && (llvm::isa<llvm::PHINode>(*next) || next->isEHPad() || followsMustTailCall(*next))) {
            throw std::invalid_argument("Cannot place an instruction before a PHI or EH pad or within a musttail return");
        }
        if (after) {
            instruction.moveAfterPreserving(&anchor);
        } else {
            instruction.moveBeforePreserving(anchor.getIterator());
        }
    });
}

} // namespace

bool registerTransforms(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("simplifyInstruction", "(J)J", simplifyInstruction),
        IR_JNI_METHOD("constantFoldInstruction", "(J)J", constantFoldInstruction),
        IR_JNI_METHOD("isInstructionTriviallyDead", "(J)Z", isInstructionTriviallyDead),
        IR_JNI_METHOD("wouldInstructionBeTriviallyDead", "(J)Z", wouldInstructionBeTriviallyDead),
        IR_JNI_METHOD("recursivelyDeleteTriviallyDeadInstructions", "(J)Z", recursivelyDeleteTriviallyDeadInstructions),
        IR_JNI_METHOD("constantFoldTerminator", "(JZ)Z", constantFoldTerminator),
        IR_JNI_METHOD("isSafeToSpeculativelyExecute", "(J)Z", isSafeToSpeculativelyExecute),
        IR_JNI_METHOD("mayReadFromMemory", "(J)Z", mayReadFromMemory),
        IR_JNI_METHOD("mayWriteToMemory", "(J)Z", mayWriteToMemory),
        IR_JNI_METHOD("mayHaveSideEffects", "(J)Z", mayHaveSideEffects),
        IR_JNI_METHOD("isIdenticalTo", "(JJ)Z", isIdenticalTo),
        IR_JNI_METHOD("hasSameMetadata", "(JJ)Z", hasSameMetadata),
        IR_JNI_METHOD("moveInstruction", "(JJZ)V", moveInstruction),
    };
    return registerMethods(env, "gd/script/justclang/llvm/TransformNative", methods, std::size(methods));
}

} // namespace justclang::ir
