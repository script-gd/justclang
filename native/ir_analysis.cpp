// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/DenseMap.h>
#include <llvm/ADT/SmallVector.h>
#include <llvm/Analysis/AliasAnalysis.h>
#include <llvm/Analysis/AssumptionCache.h>
#include <llvm/Analysis/LoopInfo.h>
#include <llvm/Analysis/MemoryLocation.h>
#include <llvm/Analysis/PostDominators.h>
#include <llvm/Analysis/SimplifyQuery.h>
#include <llvm/Analysis/TargetLibraryInfo.h>
#include <llvm/Analysis/ValueTracking.h>
#include <llvm/IR/Dominators.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/PassManager.h>
#include <llvm/IR/ValueHandle.h>
#include <llvm/IR/Verifier.h>
#include <llvm/Support/SaveAndRestore.h>
#include <llvm/Support/raw_ostream.h>
#include <atomic>

namespace justclang::ir {
namespace {

struct AnalysisScope {
    llvm::Module &module;
    llvm::Function *function;
    llvm::FunctionAnalysisManager &manager;
    jlong token;
    // LLVM CFG analyses store block pointers. Guard results against block deletion
    // while a Java callback makes edits, without scanning the CFG for each query.
    using TrackedBlocks = llvm::DenseMap<llvm::BasicBlock *, llvm::WeakVH>;
    llvm::DenseMap<llvm::Function *, TrackedBlocks> trackedBlocks{};
};

thread_local AnalysisScope *activeAnalyses = nullptr;
std::atomic<jlong> nextAnalysisToken{1};

void trackBlocks(llvm::Function &function) {
    auto &functions = activeAnalyses->trackedBlocks;
    if (functions.contains(&function)) return;
    AnalysisScope::TrackedBlocks tracked;
    for (auto &block : function) tracked.try_emplace(&block, &block);
    functions.try_emplace(&function, std::move(tracked));
}

void requireAnalyzable(llvm::Function &function) {
    if (function.isDeclaration()) throw std::invalid_argument("A function definition is required");
    std::string diagnostics;
    llvm::raw_string_ostream out(diagnostics);
    if (llvm::verifyFunction(function, &out)) {
        throw std::logic_error(diagnostics.empty() ? "LLVM function verification failed" : diagnostics);
    }
}

struct FunctionAnalyses {
    llvm::Function &function;
    llvm::FunctionAnalysisManager &manager;

    template<class Analysis>
    auto &get() {
        auto *cached = manager.getCachedResult<Analysis>(function);
        if (!cached) requireAnalyzable(function);
        // A query can cache a tree or loop analysis as a dependency before
        // returning any blocks. Track the original blocks on the first query.
        trackBlocks(function);
        return cached ? *cached : manager.getResult<Analysis>(function);
    }
};

FunctionAnalyses analyses(jlong token, llvm::Function &function) {
    if (!activeAnalyses || activeAnalyses->token != token) {
        throw std::logic_error("LLVM function analyses must be queried on the active pass thread");
    }
    if (function.getParent() != &activeAnalyses->module ||
        (activeAnalyses->function && activeAnalyses->function != &function)) {
        throw std::invalid_argument("LLVM analysis requires a function in the active pass unit");
    }
    if (function.isDeclaration()) throw std::invalid_argument("A function definition is required");
    return {function, activeAnalyses->manager};
}

FunctionAnalyses analyses(jlong token, jlong function) {
    return analyses(token, asValue<llvm::Function>(function));
}

template<class Analysis, class Query>
auto queryTree(jlong token, llvm::Function &function, Query &&query) {
    if (token != 0) return query(analyses(token, function).get<Analysis>());
    requireAnalyzable(function);
    typename Analysis::Result result(function);
    return query(result);
}

template<class Query>
auto queryDominatorTree(jlong token, llvm::Function &function, bool post, Query &&query) {
    if (post) return queryTree<llvm::PostDominatorTreeAnalysis>(token, function, query);
    return queryTree<llvm::DominatorTreeAnalysis>(token, function, query);
}

template<class Query>
auto queryLoops(jlong token, llvm::Function &function, Query &&query) {
    if (token != 0) return query(analyses(token, function).get<llvm::LoopAnalysis>());
    requireAnalyzable(function);
    llvm::DominatorTree tree(function);
    llvm::LoopInfo loops(tree);
    return query(loops);
}

llvm::BasicBlock &blockInFunction(const llvm::Function &function, jlong id) {
    auto &block = asValue<llvm::BasicBlock>(id);
    if (block.getParent() != &function) {
        throw std::invalid_argument("LLVM analysis requires a block in the active function");
    }
    return block;
}

llvm::Instruction &instructionInFunction(const llvm::Function &function, jlong id) {
    auto &instruction = asValue<llvm::Instruction>(id);
    if (!instruction.getParent() || instruction.getFunction() != &function) {
        throw std::invalid_argument("LLVM analysis requires an instruction in the active function");
    }
    return instruction;
}

llvm::Value &valueInFunction(const llvm::Function &function, jlong id) {
    auto &input = value(id);
    if (llvm::isa<llvm::Instruction>(input)) return instructionInFunction(function, id);
    if (auto *arg = llvm::dyn_cast<llvm::Argument>(&input); arg && arg->getParent() == &function) {
        return *arg;
    }
    if (auto *constant = llvm::dyn_cast<llvm::Constant>(&input)) {
        if (!function.getParent()) throw std::invalid_argument("An attached LLVM function is required");
        requireConstantInModule(*constant, *function.getParent());
        return *constant;
    }
    throw std::invalid_argument("LLVM analysis requires a constant or a value in the active function");
}

llvm::Instruction *queryPosition(FunctionAnalyses &scope, jlong id, const llvm::Value &input) {
    if (id == 0) return nullptr;
    auto &position = instructionInFunction(scope.function, id);
    if (!scope.get<llvm::DominatorTreeAnalysis>().dominates(&input, &position)) {
        throw std::invalid_argument("The LLVM value must be available at the analysis position");
    }
    return &position;
}

llvm::MemoryLocation memoryAccess(FunctionAnalyses &scope, jlong id) {
    auto &instruction = instructionInFunction(scope.function, id);
    auto location = llvm::MemoryLocation::getOrNone(&instruction);
    if (!location) throw std::invalid_argument("The LLVM instruction has no single memory location");
    return *location;
}

llvm::MemoryLocation memoryLocation(FunctionAnalyses &scope, jlong id, jlong byteSize) {
    auto &pointer = valueInFunction(scope.function, id);
    if (!pointer.getType()->isPointerTy() || byteSize < -1) {
        throw std::invalid_argument("An LLVM pointer and a byte size of -1 or greater are required");
    }
    if (byteSize == -1) return llvm::MemoryLocation::getBeforeOrAfter(&pointer);
    auto size = llvm::LocationSize::precise(static_cast<uint64_t>(byteSize));
    if (!size.hasValue()) throw std::invalid_argument("LLVM memory location size is too large");
    return llvm::MemoryLocation(&pointer, size);
}

void requireLiveBlock(jlong token, llvm::Function &function, llvm::BasicBlock *block) {
    if (token == 0) return;
    const auto &tracked = activeAnalyses->trackedBlocks.find(&function)->second;
    const auto found = tracked.find(block);
    if (found == tracked.end() || found->second != block || block->getParent() != &function) {
        throw std::logic_error("The LLVM CFG changed. Invalidate cached analyses before querying again");
    }
}

jlong liveBlockId(jlong token, llvm::Function &function, llvm::BasicBlock *block) {
    if (!block) return 0;
    requireLiveBlock(token, function, block);
    return rememberValue(block);
}

jboolean JNICALL dominatesBlock(JNIEnv *env, jclass, jlong token, jlong id, jboolean post,
                                jlong first, jlong second) {
    return guarded(env, [&]() -> jboolean {
        auto &function = asValue<llvm::Function>(id);
        auto &dominator = blockInFunction(function, first);
        auto &target = blockInFunction(function, second);
        return queryDominatorTree(token, function, post, [&](const auto &tree) {
            return tree.dominates(&dominator, &target);
        });
    });
}

jboolean JNICALL dominatesValue(JNIEnv *env, jclass, jlong token, jlong id, jlong first, jlong second) {
    return guarded(env, [&]() -> jboolean {
        auto &function = asValue<llvm::Function>(id);
        auto &definition = valueInFunction(function, first);
        auto &user = instructionInFunction(function, second);
        return queryTree<llvm::DominatorTreeAnalysis>(token, function, [&](const auto &tree) {
            return tree.dominates(&definition, &user);
        });
    });
}

jboolean JNICALL dominatesUse(JNIEnv *env, jclass, jlong token, jlong id, jlong def,
                              jlong previous, jlong userId, jint index) {
    return guarded(env, [&]() -> jboolean {
        auto &function = asValue<llvm::Function>(id);
        auto &definition = valueInFunction(function, def);
        auto &user = instructionInFunction(function, userId);
        auto &expected = value(previous);
        if (index < 0 || static_cast<unsigned>(index) >= user.getNumOperands() ||
            user.getOperand(static_cast<unsigned>(index)) != &expected) {
            throw std::logic_error("The LLVM use no longer refers to the original operand");
        }
        const llvm::Use &use = user.getOperandUse(static_cast<unsigned>(index));
        return queryTree<llvm::DominatorTreeAnalysis>(token, function, [&](const auto &tree) {
            return tree.dominates(&definition, use);
        });
    });
}

jboolean JNICALL postDominatesInstruction(JNIEnv *env, jclass, jlong token, jlong id,
                                          jlong first, jlong second) {
    return guarded(env, [&]() -> jboolean {
        auto &function = asValue<llvm::Function>(id);
        auto &dominator = instructionInFunction(function, first);
        auto &target = instructionInFunction(function, second);
        return queryTree<llvm::PostDominatorTreeAnalysis>(token, function, [&](const auto &tree) {
            return tree.dominates(&dominator, &target);
        });
    });
}

jboolean JNICALL reachableFromEntry(JNIEnv *env, jclass, jlong token, jlong id, jlong blockId) {
    return guarded(env, [&]() -> jboolean {
        auto &function = asValue<llvm::Function>(id);
        auto &block = blockInFunction(function, blockId);
        return queryTree<llvm::DominatorTreeAnalysis>(token, function, [&](const auto &tree) {
            return tree.isReachableFromEntry(&block);
        });
    });
}

jlong JNICALL immediateDominator(JNIEnv *env, jclass, jlong token, jlong id, jboolean post,
                                 jlong blockId) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        auto &block = blockInFunction(function, blockId);
        return queryDominatorTree(token, function, post, [&](const auto &tree) {
            auto *node = tree.getNode(&block);
            auto *parent = node ? node->getIDom() : nullptr;
            return liveBlockId(token, function, parent ? parent->getBlock() : nullptr);
        });
    });
}

jlongArray JNICALL domTreeChildren(JNIEnv *env, jclass, jlong token, jlong id, jboolean post,
                                   jlong blockId) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        auto &block = blockInFunction(function, blockId);
        return queryDominatorTree(token, function, post, [&](const auto &tree) {
            std::vector<jlong> children;
            if (auto *node = tree.getNode(&block); node && !node->isLeaf()) {
                for (auto *child : node->children()) {
                    children.push_back(liveBlockId(token, function, child->getBlock()));
                }
            }
            return toJavaLongArray(env, children);
        });
    });
}

jlong JNICALL commonDominator(JNIEnv *env, jclass, jlong token, jlong id, jboolean post,
                              jlong first, jlong second) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        auto &a = blockInFunction(function, first);
        auto &b = blockInFunction(function, second);
        return queryDominatorTree(token, function, post, [&](const auto &tree) -> jlong {
            if (!tree.getNode(&a) || !tree.getNode(&b)) return 0;
            return liveBlockId(token, function, tree.findNearestCommonDominator(&a, &b));
        });
    });
}

jint JNICALL loopDepth(JNIEnv *env, jclass, jlong token, jlong id, jlong blockId) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        auto &block = blockInFunction(function, blockId);
        return queryLoops(token, function, [&](const llvm::LoopInfo &loops) {
            return static_cast<jint>(loops.getLoopDepth(&block));
        });
    });
}

jlong JNICALL loopHeader(JNIEnv *env, jclass, jlong token, jlong id, jlong blockId) {
    return guarded(env, [&]() -> jlong {
        auto &function = asValue<llvm::Function>(id);
        auto &block = blockInFunction(function, blockId);
        return queryLoops(token, function, [&](const llvm::LoopInfo &loops) {
            const auto *loop = loops.getLoopFor(&block);
            return liveBlockId(token, function, loop ? loop->getHeader() : nullptr);
        });
    });
}

const llvm::Loop &loopWithHeader(const llvm::LoopInfo &loops, llvm::BasicBlock &header) {
    const auto *loop = loops.getLoopFor(&header);
    if (!loop || loop->getHeader() != &header) {
        throw std::logic_error("The block is no longer an LLVM loop header");
    }
    return *loop;
}

jlong JNICALL loopBlock(JNIEnv *env, jclass, jlong token, jlong id, jlong headerId, jint kind) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        auto &header = blockInFunction(function, headerId);
        return queryLoops(token, function, [&](const llvm::LoopInfo &loops) {
            const auto &loop = loopWithHeader(loops, header);
            llvm::BasicBlock *block;
            switch (kind) {
            case 0:
                block = loop.getParentLoop() ? loop.getParentLoop()->getHeader() : nullptr;
                break;
            case 1:
                block = loop.getLoopPreheader();
                break;
            case 2:
                block = loop.getLoopLatch();
                break;
            default:
                throw std::invalid_argument("Unrecognized LLVM loop block kind");
            }
            return liveBlockId(token, function, block);
        });
    });
}

jlongArray JNICALL loopBlocks(JNIEnv *env, jclass, jlong token, jlong id, jlong headerId, jint kind) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        auto &header = blockInFunction(function, headerId);
        return queryLoops(token, function, [&](const llvm::LoopInfo &loops) -> jlongArray {
            const auto &loop = loopWithHeader(loops, header);
            std::vector<jlong> result;
            auto append = [&](llvm::BasicBlock *block) {
                result.push_back(liveBlockId(token, function, block));
            };
            switch (kind) {
            case 0:
                for (auto *block : loop.blocks()) append(block);
                break;
            case 1:
                for (const auto *child : loop.getSubLoops()) append(child->getHeader());
                break;
            case 2: {
                for (auto *block : loop.blocks()) {
                    requireLiveBlock(token, function, block);
                    if (!block->getTerminator()) {
                        throw std::logic_error("LLVM loop blocks must have terminators");
                    }
                }
                llvm::SmallVector<llvm::BasicBlock *, 4> exits;
                loop.getUniqueExitBlocks(exits);
                for (auto *block : exits) append(block);
                break;
            }
            default:
                throw std::invalid_argument("Unrecognized LLVM loop block list");
            }
            return toJavaLongArray(env, result);
        });
    });
}

jlongArray JNICALL topLevelLoopHeaders(JNIEnv *env, jclass, jlong token, jlong id) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(id);
        return queryLoops(token, function, [&](const llvm::LoopInfo &loops) {
            std::vector<jlong> headers;
            for (const auto *loop : loops.getTopLevelLoops()) {
                headers.push_back(liveBlockId(token, function, loop->getHeader()));
            }
            return toJavaLongArray(env, headers);
        });
    });
}

jint aliasResult(llvm::AliasResult result) {
    switch (static_cast<llvm::AliasResult::Kind>(result)) {
    case llvm::AliasResult::NoAlias: return 0;
    case llvm::AliasResult::MayAlias: return 1;
    case llvm::AliasResult::PartialAlias: return 2;
    case llvm::AliasResult::MustAlias: return 3;
    }
    throw std::logic_error("Unknown LLVM alias result");
}

jint JNICALL aliasAccesses(JNIEnv *env, jclass, jlong token, jlong function, jlong first, jlong second) {
    return guarded(env, [&] {
        auto scope = analyses(token, function);
        auto a = memoryAccess(scope, first);
        auto b = memoryAccess(scope, second);
        return aliasResult(scope.get<llvm::AAManager>().alias(a, b));
    });
}

jint JNICALL aliasPointers(JNIEnv *env, jclass, jlong token, jlong function, jlong first, jlong firstSize,
                           jlong second, jlong secondSize) {
    return guarded(env, [&] {
        auto scope = analyses(token, function);
        auto a = memoryLocation(scope, first, firstSize);
        auto b = memoryLocation(scope, second, secondSize);
        return aliasResult(scope.get<llvm::AAManager>().alias(a, b));
    });
}

jint JNICALL modRef(JNIEnv *env, jclass, jlong token, jlong function, jlong access, jlong pointer, jlong size) {
    return guarded(env, [&] {
        auto scope = analyses(token, function);
        auto &instruction = instructionInFunction(scope.function, access);
        auto location = memoryLocation(scope, pointer, size);
        auto result = scope.get<llvm::AAManager>().getModRefInfo(&instruction, location);
        return static_cast<jint>((llvm::isModSet(result) ? 2 : 0) | (llvm::isRefSet(result) ? 1 : 0));
    });
}

jboolean JNICALL knownNonZero(JNIEnv *env, jclass, jlong token, jlong function, jlong identifier, jlong at) {
    return guarded(env, [&]() -> jboolean {
        auto scope = analyses(token, function);
        auto &input = valueInFunction(scope.function, identifier);
        if (!input.getType()->isIntOrIntVectorTy() && !input.getType()->isPointerTy()) {
            throw std::invalid_argument("LLVM nonzero analysis requires an integer, integer vector, or pointer");
        }
        auto *position = queryPosition(scope, at, input);
        auto &dominatorTree = scope.get<llvm::DominatorTreeAnalysis>();
        auto &assumptions = scope.get<llvm::AssumptionAnalysis>();
        auto &library = scope.get<llvm::TargetLibraryAnalysis>();
        llvm::SimplifyQuery query(scope.function.getParent()->getDataLayout(), &library,
                                  &dominatorTree, &assumptions, position);
        return llvm::isKnownNonZero(&input, query);
    });
}

jboolean JNICALL guaranteedDefined(JNIEnv *env, jclass, jlong token, jlong function, jlong identifier, jlong at) {
    return guarded(env, [&]() -> jboolean {
        auto scope = analyses(token, function);
        auto &input = valueInFunction(scope.function, identifier);
        if (input.getType()->isVoidTy()) {
            throw std::invalid_argument("LLVM definedness analysis requires a non-void value");
        }
        auto *position = queryPosition(scope, at, input);
        auto &dominatorTree = scope.get<llvm::DominatorTreeAnalysis>();
        auto &assumptions = scope.get<llvm::AssumptionAnalysis>();
        return llvm::isGuaranteedNotToBeUndefOrPoison(&input, &assumptions, position, &dominatorTree);
    });
}

void JNICALL requireFunction(JNIEnv *env, jclass, jlong token, jlong function) {
    guarded(env, [&] { analyses(token, function); });
}

void JNICALL invalidate(JNIEnv *env, jclass, jlong token, jlong function) {
    guarded(env, [&] {
        auto scope = analyses(token, function);
        scope.manager.clear(scope.function, scope.function.getName());
        activeAnalyses->trackedBlocks.erase(&scope.function);
    });
}

void withAnalysisScope(llvm::Module &module, llvm::Function *function, llvm::FunctionAnalysisManager &manager,
                       const std::function<void(jlong)> &callback) {
    AnalysisScope scope{module, function, manager, nextAnalysisToken.fetch_add(1, std::memory_order_relaxed)};
    llvm::SaveAndRestore<AnalysisScope *> active(activeAnalyses, &scope);
    callback(scope.token);
}

} // namespace

void withFunctionAnalyses(llvm::Function &function, llvm::FunctionAnalysisManager &manager,
                          const std::function<void(jlong)> &callback) {
    withAnalysisScope(*function.getParent(), &function, manager, callback);
}

void withFunctionAnalyses(llvm::Module &module, llvm::FunctionAnalysisManager &manager,
                          const std::function<void(jlong)> &callback) {
    withAnalysisScope(module, nullptr, manager, callback);
}

bool registerAnalysis(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("dominatesBlock", "(JJZJJ)Z", dominatesBlock),
        IR_JNI_METHOD("dominatesValue", "(JJJJ)Z", dominatesValue),
        IR_JNI_METHOD("dominatesUse", "(JJJJJI)Z", dominatesUse),
        IR_JNI_METHOD("postDominatesInstruction", "(JJJJ)Z", postDominatesInstruction),
        IR_JNI_METHOD("reachableFromEntry", "(JJJ)Z", reachableFromEntry),
        IR_JNI_METHOD("immediateDominator", "(JJZJ)J", immediateDominator),
        IR_JNI_METHOD("domTreeChildren", "(JJZJ)[J", domTreeChildren),
        IR_JNI_METHOD("commonDominator", "(JJZJJ)J", commonDominator),
        IR_JNI_METHOD("loopDepth", "(JJJ)I", loopDepth),
        IR_JNI_METHOD("loopHeader", "(JJJ)J", loopHeader),
        IR_JNI_METHOD("loopBlock", "(JJJI)J", loopBlock),
        IR_JNI_METHOD("loopBlocks", "(JJJI)[J", loopBlocks),
        IR_JNI_METHOD("topLevelLoopHeaders", "(JJ)[J", topLevelLoopHeaders),
        IR_JNI_METHOD("aliasAccesses", "(JJJJ)I", aliasAccesses),
        IR_JNI_METHOD("aliasPointers", "(JJJJJJ)I", aliasPointers),
        IR_JNI_METHOD("modRef", "(JJJJJ)I", modRef),
        IR_JNI_METHOD("knownNonZero", "(JJJJ)Z", knownNonZero),
        IR_JNI_METHOD("guaranteedDefined", "(JJJJ)Z", guaranteedDefined),
        IR_JNI_METHOD("requireFunction", "(JJ)V", requireFunction),
        IR_JNI_METHOD("invalidate", "(JJ)V", invalidate),
    };
    return registerMethods(env, "gd/script/justclang/llvm/AnalysisNative", methods, std::size(methods));
}

} // namespace justclang::ir
