// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/SmallPtrSet.h>
#include <llvm/ADT/SmallVector.h>
#include <llvm/IR/CFG.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/InlineAsm.h>
#include <llvm/IR/IntrinsicInst.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/Verifier.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/Transforms/Utils/Cloning.h>

#include <algorithm>
#include <limits>

namespace justclang::ir {
namespace {
using namespace llvm;

unsigned indexIn(jint index, unsigned size, const char *what) {
    if (index < 0 || static_cast<unsigned>(index) >= size)
        throw std::out_of_range(what);
    return static_cast<unsigned>(index);
}

jint javaCount(unsigned size) {
    if (size > static_cast<unsigned>(std::numeric_limits<jint>::max()))
        throw std::overflow_error("LLVM IR count does not fit a Java int");
    return static_cast<jint>(size);
}

unsigned reserveCount(jint count) {
    if (count < 0) throw std::invalid_argument("Reserved count must be non-negative");
    return static_cast<unsigned>(count);
}

BasicBlock *destination(const BasicBlock *origin, jlong id) {
    auto &target = asValue<BasicBlock>(id);
    if (!origin || !origin->getParent() || target.getParent() != origin->getParent())
        throw std::invalid_argument("Expected a destination in the same LLVM function");
    return &target;
}

unsigned successorCount(const Instruction &instruction) {
    return instruction.isTerminator() ? instruction.getNumSuccessors() : 0;
}

std::vector<jlong> handlesForBlocks(iterator_range<succ_iterator> blocks) {
    std::vector<jlong> ids;
    for (auto *block : blocks) ids.push_back(rememberValue(block));
    return ids;
}

void requireVerifiedFunction(const Function &function) {
    std::string diagnostics;
    raw_string_ostream out(diagnostics);
    if (verifyFunction(function, &out)) {
        throw std::invalid_argument(diagnostics.empty() ? "Invalid LLVM function" : diagnostics);
    }
}

jlong JNICALL blockAddress(JNIEnv *env, jclass, jlong blockId, jlong functionId, jboolean lookupOnly) {
    return guarded(env, [&] {
        auto &block = asValue<BasicBlock>(blockId);
        auto *function = block.getParent();
        if (!function || !function->getParent() ||
            (functionId && &asValue<Function>(functionId) != function))
            throw std::invalid_argument("Expected a basic block in the attached function");
        if (lookupOnly) return rememberValue(BlockAddress::lookup(&block));
        if (block.isEntryBlock()) throw std::invalid_argument("LLVM entry blocks have no block address");
        return rememberValue(BlockAddress::get(function, &block));
    });
}

jlong JNICALL blockAddressBlock(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<BlockAddress>(id).getBasicBlock()); });
}

jlong JNICALL blockAddressFunction(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<BlockAddress>(id).getFunction()); });
}

jlongArray JNICALL predecessorsOf(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &block = asValue<BasicBlock>(id);
        std::vector<jlong> ids;
        if (block.getParent()) {
            for (auto *predecessor : predecessors(&block)) {
                if (predecessor) ids.push_back(rememberValue(predecessor));
            }
        }
        return toJavaLongArray(env, ids);
    });
}

jlongArray JNICALL successorsOf(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &block = asValue<BasicBlock>(id);
        auto *term = block.getTerminator();
        return toJavaLongArray(env, term ? handlesForBlocks(successors(term)) : std::vector<jlong>{});
    });
}

jlong JNICALL splitBasicBlock(JNIEnv *env, jclass, jlong blockId, jlong pointId, jstring name) {
    return guarded(env, [&] {
        auto &block = asValue<BasicBlock>(blockId);
        auto &position = asValue<Instruction>(pointId);
        if (!block.getParent() || !block.getModule() || !block.getTerminator() || position.getParent() != &block)
            throw std::invalid_argument("Expected an instruction in a terminated, attached basic block");
        if (isa<PHINode>(position) || position.isEHPad())
            throw std::invalid_argument("A block split must follow its PHI nodes and exception pad");
        for (const auto &instruction : make_range(block.begin(), position.getIterator())) {
            auto *call = dyn_cast<CallInst>(&instruction);
            if (call && call->isMustTailCall())
                throw std::invalid_argument("A block split cannot separate musttail from its return");
        }
        for (const auto &instruction : make_range(position.getIterator(), block.end())) {
            auto *intrinsic = dyn_cast<IntrinsicInst>(&instruction);
            if (intrinsic && intrinsic->getIntrinsicID() == Intrinsic::callbr_landingpad)
                throw std::invalid_argument("A block split cannot detach a callbr landing pad from its predecessor");
        }
        requireVerifiedFunction(*block.getParent());
        return rememberValue(block.splitBasicBlock(&position, utf8(env, name)));
    });
}

jlong JNICALL cloneFunction(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] {
        auto &original = asValue<Function>(id);
        const auto label = utf8(env, name);
        if (!original.getParent() || label.empty())
            throw std::invalid_argument("An attached LLVM function and a clone name are required");
        requireVerifiedFunction(original);
        ValueToValueMapTy mapping;
        auto *clone = CloneFunction(&original, mapping);
        clone->setName(label);
        return rememberValue(clone);
    });
}

jlong JNICALL cloneModule(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &original = module(id);
        std::string diagnostics;
        raw_string_ostream out(diagnostics);
        if (verifyModule(original, &out))
            throw std::invalid_argument(diagnostics.empty() ? "Invalid LLVM module" : diagnostics);
        return rememberModule(CloneModule(original));
    });
}

jboolean JNICALL isTerminator(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<Instruction>(id).isTerminator(); });
}

jint JNICALL numSuccessors(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return javaCount(successorCount(asValue<Instruction>(id))); });
}

jlong JNICALL successor(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        auto slot = indexIn(index, successorCount(instruction), "LLVM successor index is out of range");
        return rememberValue(instruction.getSuccessor(slot));
    });
}

void JNICALL setSuccessor(JNIEnv *env, jclass, jlong id, jint index, jlong target) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        const auto count = successorCount(instruction);
        auto slot = indexIn(index, count, "LLVM successor index is out of range");
        auto *block = destination(instruction.getParent(), target);
        if (isa<CallBrInst>(instruction)) {
            for (unsigned i = 0; i < count; ++i) {
                if (i != slot && instruction.getSuccessor(i) == block)
                    throw std::invalid_argument("LLVM callbr destinations must be distinct");
            }
        }
        instruction.setSuccessor(slot, block);
    });
}

jlongArray JNICALL useSlots(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> slots;
        for (const auto &edge : value(id).uses()) {
            slots.push_back(rememberValue(edge.getUser()));
            slots.push_back(javaCount(edge.getOperandNo()));
        }
        return toJavaLongArray(env, slots);
    });
}

Use &checkedUse(jlong owner, jint index, Value &expected) {
    auto &user = asValue<User>(owner);
    if (index < 0 || static_cast<unsigned>(index) >= user.getNumOperands() ||
        user.getOperand(static_cast<unsigned>(index)) != &expected)
        throw std::logic_error("The LLVM use no longer refers to the original operand");
    return user.getOperandUse(static_cast<unsigned>(index));
}

jlong JNICALL useValue(JNIEnv *env, jclass, jlong expected, jlong user, jint index) {
    return guarded(env, [&] { return rememberValue(checkedUse(user, index, value(expected)).get()); });
}

jboolean JNICALL isCallee(JNIEnv *env, jclass, jlong call, jlong expected, jlong user, jint index) {
    return guarded(env, [&]() -> jboolean {
        const auto &edge = checkedUse(user, index, value(expected));
        return asValue<CallBase>(call).isCallee(&edge);
    });
}

void validateUseReplacement(Use &edge, Value &replacement) {
    auto &user = *edge.getUser();
    if (auto *instruction = dyn_cast<Instruction>(&user)) {
        if (instruction == &replacement && !isa<PHINode>(instruction))
            throw std::invalid_argument("An LLVM instruction cannot use itself");
        if (isa<BasicBlock>(edge.get()) && !isa<BasicBlock>(replacement))
            throw std::invalid_argument("An LLVM basic block operand requires a basic block");
    } else if (auto *global = dyn_cast<GlobalVariable>(&user)) {
        if (!isa<Constant>(replacement) || replacement.getType() != global->getValueType())
            throw std::invalid_argument("An LLVM global initializer must be a constant of its value type");
    } else {
        throw std::invalid_argument("Selective replacement requires instruction operands or global initializers");
    }
    requireCompatibleOperand(user, replacement);
}

void JNICALL replaceUses(JNIEnv *env, jclass, jlong expectedId, jlong newId, jlongArray selectedSlots) {
    guarded(env, [&] {
        auto &original = value(expectedId);
        auto &replacement = value(newId);
        if (original.getType() != replacement.getType())
            throw std::invalid_argument("LLVM replacement value has the wrong type");
        requireCompatibleOperand(original, replacement);
        auto slots = longArray(env, selectedSlots);
        if (slots.size() % 2 != 0) throw std::invalid_argument("Missing operand indexes");
        SmallVector<Use *, 8> edges;
        for (size_t i = 0; i < slots.size(); i += 2) {
            if (slots[i + 1] < 0 || slots[i + 1] > std::numeric_limits<jint>::max())
                throw std::invalid_argument("Invalid LLVM operand index");
            auto &edge = checkedUse(slots[i], static_cast<jint>(slots[i + 1]), original);
            if (&original != &replacement) validateUseReplacement(edge, replacement);
            edges.push_back(&edge);
        }
        if (&original == &replacement) return;
        for (auto *edge : edges) edge->set(&replacement);
    });
}

unsigned checkedIncoming(PHINode &phi, jint index) {
    return indexIn(index, phi.getNumIncomingValues(), "LLVM PHI incoming index is out of range");
}

jint JNICALL numIncoming(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return javaCount(asValue<PHINode>(id).getNumIncomingValues()); });
}

jlong JNICALL incomingValue(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &phi = asValue<PHINode>(id);
        return rememberValue(phi.getIncomingValue(checkedIncoming(phi, index)));
    });
}

jlong JNICALL incomingBlock(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &phi = asValue<PHINode>(id);
        return rememberValue(phi.getIncomingBlock(checkedIncoming(phi, index)));
    });
}

jint JNICALL incomingBlockIndex(JNIEnv *env, jclass, jlong id, jlong blockId) {
    return guarded(env, [&]() -> jint {
        auto &phi = asValue<PHINode>(id);
        auto &block = asValue<BasicBlock>(blockId);
        requireCompatibleOperand(phi, block);
        return phi.getBasicBlockIndex(&block);
    });
}

void JNICALL setIncomingValue(JNIEnv *env, jclass, jlong id, jint index, jlong operandId) {
    guarded(env, [&] {
        auto &phi = asValue<PHINode>(id);
        auto &operand = value(operandId);
        if (operand.getType() != phi.getType())
            throw std::invalid_argument("LLVM PHI incoming value has the wrong type");
        requireCompatibleOperand(phi, operand);
        phi.setIncomingValue(checkedIncoming(phi, index), &operand);
    });
}

void JNICALL setIncomingBlock(JNIEnv *env, jclass, jlong id, jint index, jlong blockId) {
    guarded(env, [&] {
        auto &phi = asValue<PHINode>(id);
        phi.setIncomingBlock(checkedIncoming(phi, index), destination(phi.getParent(), blockId));
    });
}

jlong JNICALL removeIncomingValue(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &phi = asValue<PHINode>(id);
        return rememberValue(phi.removeIncomingValue(checkedIncoming(phi, index), false));
    });
}

jboolean JNICALL conditionalBranch(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<BranchInst>(id).isConditional(); });
}

Value *condition(Instruction &instruction) {
    if (auto *branch = dyn_cast<BranchInst>(&instruction)) {
        if (!branch->isConditional()) throw std::logic_error("An unconditional branch has no condition");
        return branch->getCondition();
    }
    if (auto *switchInstruction = dyn_cast<SwitchInst>(&instruction)) return switchInstruction->getCondition();
    throw std::invalid_argument("Expected an LLVM branch or switch");
}

jlong JNICALL getCondition(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(condition(asValue<Instruction>(id))); });
}

void JNICALL setCondition(JNIEnv *env, jclass, jlong id, jlong conditionId) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        auto &test = value(conditionId);
        if (test.getType() != condition(instruction)->getType())
            throw std::invalid_argument("LLVM condition has the wrong type");
        requireCompatibleOperand(instruction, test);
        if (auto *branch = dyn_cast<BranchInst>(&instruction))
            branch->setCondition(&test);
        else
            cast<SwitchInst>(instruction).setCondition(&test);
    });
}

jlongArray JNICALL switchCases(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> slots;
        for (const auto &entry : asValue<SwitchInst>(id).cases()) {
            slots.push_back(rememberValue(entry.getCaseValue()));
            slots.push_back(rememberValue(entry.getCaseSuccessor()));
        }
        return toJavaLongArray(env, slots);
    });
}

void JNICALL removeSwitchCase(JNIEnv *env, jclass, jlong id, jint index) {
    guarded(env, [&] {
        auto &instruction = asValue<SwitchInst>(id);
        auto slot = indexIn(index, instruction.getNumCases(), "LLVM switch case index is out of range");
        auto *profile = instruction.getMetadata(LLVMContext::MD_prof);
        if (!profile) {
            instruction.removeCase(instruction.case_begin() + slot);
            return;
        }
        // The LLVM wrapper assumes already valid, attached branch weight metadata.
        auto *kind = profile->getNumOperands() > 0 ? dyn_cast_or_null<MDString>(profile->getOperand(0).get()) : nullptr;
        if (!kind || kind->getString() != "branch_weights" || profile->getNumOperands() < 3 ||
            !instruction.getParent() || !profile->getOperand(1).get())
            throw std::invalid_argument("Invalid LLVM switch profile metadata");
        auto *origin = dyn_cast<MDString>(profile->getOperand(1).get());
        if (origin && origin->getString() != "expected")
            throw std::invalid_argument("Invalid LLVM switch profile origin");
        const unsigned start = origin ? 2 : 1;
        if (profile->getNumOperands() - start != instruction.getNumSuccessors())
            throw std::invalid_argument("LLVM switch weights must match the successor count");
        for (unsigned i = start; i < profile->getNumOperands(); ++i) {
            auto *weight = mdconst::dyn_extract_or_null<ConstantInt>(profile->getOperand(i));
            if (!weight || weight->getValue().getActiveBits() > 32)
                throw std::invalid_argument("Invalid LLVM switch branch weight");
        }
        SwitchInstProfUpdateWrapper(instruction).removeCase(instruction.case_begin() + slot);
    });
}

void JNICALL setSwitchCaseValue(JNIEnv *env, jclass, jlong id, jint index, jlong caseId) {
    guarded(env, [&] {
        auto &instruction = asValue<SwitchInst>(id);
        auto &newCase = asValue<ConstantInt>(caseId);
        auto slot = indexIn(index, instruction.getNumCases(), "LLVM switch case index is out of range");
        if (newCase.getType() != instruction.getCondition()->getType())
            throw std::invalid_argument("LLVM switch case has the wrong type");
        auto match = instruction.findCaseValue(&newCase);
        if (match != instruction.case_default() && match->getCaseIndex() != slot)
            throw std::invalid_argument("Duplicate LLVM switch case");
        (instruction.case_begin() + slot)->setValue(&newCase);
    });
}

SmallVector<Value *, 8> builderValues(JNIEnv *env, IRBuilder<> &ir, jlongArray ids) {
    SmallVector<Value *, 8> values;
    for (auto id : longArray(env, ids)) {
        auto &operand = value(id);
        checkBuilderOperand(ir, operand);
        if (operand.getType()->isVoidTy())
            throw std::invalid_argument("A void instruction is not an LLVM operand");
        values.push_back(&operand);
    }
    return values;
}

void checkPadPosition(IRBuilder<> &ir, bool terminator) {
    checkBuilderInsertion(ir, terminator);
    auto *block = ir.GetInsertBlock();
    if (!std::all_of(block->begin(), ir.GetInsertPoint(), [](const Instruction &instruction) {
            return isa<PHINode>(instruction);
        }))
        throw std::logic_error("An exception pad must be the first non-PHI instruction in its block");
}

Value *parentPad(IRBuilder<> &ir, jlong id, bool isCatch) {
    if (!id) {
        if (isCatch) throw std::invalid_argument("A catchpad requires its catchswitch");
        return ConstantTokenNone::get(ir.getContext());
    }
    auto &parent = value(id);
    checkBuilderOperand(ir, parent);
    if (!isCatch && !isa<ConstantTokenNone>(parent) && !isa<FuncletPadInst>(parent))
        throw std::invalid_argument("A parent must be an LLVM funclet pad");
    if (isCatch && !isa<CatchSwitchInst>(parent))
        throw std::invalid_argument("A catchpad requires its catchswitch");
    return &parent;
}

jlong JNICALL indirectBr(JNIEnv *env, jclass, jlong builderId, jlong addressId, jint reserved) {
    return guarded(env, [&] {
        auto &ir = builder(builderId);
        checkBuilderInsertion(ir, true);
        auto &address = value(addressId);
        checkBuilderOperand(ir, address);
        if (!address.getType()->isPointerTy())
            throw std::invalid_argument("An LLVM indirect branch requires a pointer");
        if (auto *directAddress = dyn_cast<BlockAddress>(&address))
            if (directAddress->getFunction() != ir.GetInsertBlock()->getParent())
                throw std::invalid_argument("An LLVM indirect branch address must belong to its function");
        return rememberValue(ir.CreateIndirectBr(&address, reserveCount(reserved)));
    });
}

void JNICALL addIndirectDestination(JNIEnv *env, jclass, jlong id, jlong blockId) {
    guarded(env, [&] {
        auto &instruction = asValue<IndirectBrInst>(id);
        instruction.addDestination(destination(instruction.getParent(), blockId));
    });
}

void JNICALL removeIndirectDestination(JNIEnv *env, jclass, jlong id, jint index) {
    guarded(env, [&] {
        auto &instruction = asValue<IndirectBrInst>(id);
        instruction.removeDestination(indexIn(index, instruction.getNumDestinations(),
                                              "LLVM indirect branch destination index is out of range"));
    });
}

jlong JNICALL callBr(JNIEnv *env, jclass, jlong builderId, jlong signatureId, jlong calleeId, jlong fallthrough,
                     jlongArray destinationIds, jlongArray argumentIds, jobjectArray bundleTags,
                     jobjectArray bundleOperands, jstring label) {
    return guarded(env, [&] {
        auto &ir = builder(builderId);
        checkBuilderInsertion(ir, true);
        auto &callee = asValue<InlineAsm>(calleeId);
        checkBuilderOperand(ir, callee);
        auto arguments = builderValues(env, ir, argumentIds);
        auto *signature = checkCallSignature(ir, signatureId, &callee, arguments);
        if (callee.getFunctionType() != signature || callee.canThrow())
            throw std::invalid_argument("An LLVM callbr requires a matching non-unwinding inline assembly callee");
        auto *defaultDest = destination(ir.GetInsertBlock(), fallthrough);
        SmallVector<BasicBlock *, 8> indirects;
        SmallPtrSet<BasicBlock *, 8> seen;
        seen.insert(defaultDest);
        for (auto id : longArray(env, destinationIds)) {
            auto *target = destination(ir.GetInsertBlock(), id);
            if (!seen.insert(target).second)
                throw std::invalid_argument("LLVM callbr destinations must be distinct");
            indirects.push_back(target);
        }
        const auto constraints = callee.ParseConstraints();
        const auto labelCount = std::count_if(constraints.begin(), constraints.end(), [](const auto &constraint) {
            return constraint.Type == InlineAsm::isLabel;
        });
        if (static_cast<size_t>(labelCount) != indirects.size())
            throw std::invalid_argument("LLVM callbr label constraints must match its indirect destinations");
        auto bundles = decodeOperandBundles(env, ir, bundleTags, bundleOperands);
        auto name = utf8(env, label);
        if (signature->getReturnType()->isVoidTy() && !name.empty())
            throw std::invalid_argument("An LLVM void callbr cannot have a name");
        return rememberValue(ir.CreateCallBr(signature, &callee, defaultDest, indirects, arguments, bundles, name));
    });
}

jlong JNICALL vaArg(JNIEnv *env, jclass, jlong builderId, jlong listId, jlong resultId, jstring label) {
    return guarded(env, [&] {
        auto &ir = builder(builderId);
        checkBuilderInsertion(ir);
        auto &list = value(listId);
        auto &result = type(resultId);
        checkBuilderOperand(ir, list);
        if (!list.getType()->isPointerTy() || !result.isSized() || !result.isFirstClassType() ||
            &result.getContext() != &ir.getContext())
            throw std::invalid_argument("LLVM va_arg requires a list pointer and a sized result type in its context");
        return rememberValue(ir.CreateVAArg(&list, &result, utf8(env, label)));
    });
}

jlong JNICALL catchSwitch(JNIEnv *env, jclass, jlong builderId, jlong parentId, jlong unwindId, jint handlers,
                          jstring label) {
    return guarded(env, [&] {
        auto &ir = builder(builderId);
        checkPadPosition(ir, true);
        auto *parent = parentPad(ir, parentId, false);
        auto *unwind = unwindId ? destination(ir.GetInsertBlock(), unwindId) : nullptr;
        return rememberValue(ir.CreateCatchSwitch(parent, unwind, reserveCount(handlers), utf8(env, label)));
    });
}

jlong JNICALL getCatchSwitchParent(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<CatchSwitchInst>(id).getParentPad()); });
}

jlong JNICALL getCatchSwitchUnwind(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<CatchSwitchInst>(id).getUnwindDest()); });
}

jlongArray JNICALL catchSwitchHandlers(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        for (auto *block : asValue<CatchSwitchInst>(id).handlers()) ids.push_back(rememberValue(block));
        return toJavaLongArray(env, ids);
    });
}

void JNICALL addCatchSwitchHandler(JNIEnv *env, jclass, jlong id, jlong blockId) {
    guarded(env, [&] {
        auto &instruction = asValue<CatchSwitchInst>(id);
        auto *handler = destination(instruction.getParent(), blockId);
        if (llvm::is_contained(instruction.handlers(), handler))
            throw std::invalid_argument("Duplicate LLVM catchswitch handler");
        instruction.addHandler(handler);
    });
}

void JNICALL removeCatchSwitchHandler(JNIEnv *env, jclass, jlong id, jint index) {
    guarded(env, [&] {
        auto &instruction = asValue<CatchSwitchInst>(id);
        auto slot = indexIn(index, instruction.getNumHandlers(), "LLVM catchswitch handler index is out of range");
        auto handler = instruction.handler_begin();
        std::advance(handler, slot);
        instruction.removeHandler(handler);
    });
}

jlong JNICALL funcletPad(JNIEnv *env, jclass, jlong builderId, jboolean isCatch, jlong parentId,
                         jlongArray argumentIds, jstring label) {
    return guarded(env, [&] {
        auto &ir = builder(builderId);
        checkPadPosition(ir, false);
        auto *parent = parentPad(ir, parentId, isCatch);
        auto arguments = builderValues(env, ir, argumentIds);
        auto name = utf8(env, label);
        FuncletPadInst *pad = isCatch
                ? static_cast<FuncletPadInst *>(ir.CreateCatchPad(parent, arguments, name))
                : static_cast<FuncletPadInst *>(ir.CreateCleanupPad(parent, arguments, name));
        return rememberValue(pad);
    });
}

jlong JNICALL getFuncletPadParent(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<FuncletPadInst>(id).getParentPad()); });
}

jlongArray JNICALL funcletPadArgs(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        for (const auto &argument : asValue<FuncletPadInst>(id).arg_operands())
            ids.push_back(rememberValue(argument.get()));
        return toJavaLongArray(env, ids);
    });
}

jlong JNICALL funcletReturn(JNIEnv *env, jclass, jlong builderId, jboolean isCatch, jlong padId,
                            jlong targetId) {
    return guarded(env, [&] {
        auto &ir = builder(builderId);
        checkBuilderInsertion(ir, true);
        auto *block = ir.GetInsertBlock();
        if (isCatch) {
            auto &pad = asValue<CatchPadInst>(padId);
            checkBuilderOperand(ir, pad);
            return rememberValue(ir.CreateCatchRet(&pad, destination(block, targetId)));
        }
        auto &pad = asValue<CleanupPadInst>(padId);
        checkBuilderOperand(ir, pad);
        return rememberValue(ir.CreateCleanupRet(&pad, targetId ? destination(block, targetId) : nullptr));
    });
}

jlong JNICALL returnPad(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        if (auto *ret = dyn_cast<CatchReturnInst>(&instruction))
            return rememberValue(ret->getCatchPad());
        if (auto *ret = dyn_cast<CleanupReturnInst>(&instruction))
            return rememberValue(ret->getCleanupPad());
        throw std::invalid_argument("An LLVM funclet return is required");
    });
}
} // namespace

bool registerCfg(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("blockAddress", "(JJZ)J", blockAddress),
        IR_JNI_METHOD("blockAddressBlock", "(J)J", blockAddressBlock),
        IR_JNI_METHOD("blockAddressFunction", "(J)J", blockAddressFunction),
        IR_JNI_METHOD("predecessors", "(J)[J", predecessorsOf),
        IR_JNI_METHOD("successors", "(J)[J", successorsOf),
        IR_JNI_METHOD("splitBasicBlock", "(JJLjava/lang/String;)J", splitBasicBlock),
        IR_JNI_METHOD("cloneFunction", "(JLjava/lang/String;)J", cloneFunction),
        IR_JNI_METHOD("cloneModule", "(J)J", cloneModule),
        IR_JNI_METHOD("isTerminator", "(J)Z", isTerminator),
        IR_JNI_METHOD("numSuccessors", "(J)I", numSuccessors),
        IR_JNI_METHOD("successor", "(JI)J", successor),
        IR_JNI_METHOD("setSuccessor", "(JIJ)V", setSuccessor),
        IR_JNI_METHOD("uses", "(J)[J", useSlots),
        IR_JNI_METHOD("useValue", "(JJI)J", useValue),
        IR_JNI_METHOD("isCallee", "(JJJI)Z", isCallee),
        IR_JNI_METHOD("replaceUses", "(JJ[J)V", replaceUses),
        IR_JNI_METHOD("numIncoming", "(J)I", numIncoming),
        IR_JNI_METHOD("incomingValue", "(JI)J", incomingValue),
        IR_JNI_METHOD("incomingBlock", "(JI)J", incomingBlock),
        IR_JNI_METHOD("incomingBlockIndex", "(JJ)I", incomingBlockIndex),
        IR_JNI_METHOD("setIncomingValue", "(JIJ)V", setIncomingValue),
        IR_JNI_METHOD("setIncomingBlock", "(JIJ)V", setIncomingBlock),
        IR_JNI_METHOD("removeIncomingValue", "(JI)J", removeIncomingValue),
        IR_JNI_METHOD("conditionalBranch", "(J)Z", conditionalBranch),
        IR_JNI_METHOD("condition", "(J)J", getCondition),
        IR_JNI_METHOD("setCondition", "(JJ)V", setCondition),
        IR_JNI_METHOD("switchCases", "(J)[J", switchCases),
        IR_JNI_METHOD("removeSwitchCase", "(JI)V", removeSwitchCase),
        IR_JNI_METHOD("setSwitchCaseValue", "(JIJ)V", setSwitchCaseValue),
        IR_JNI_METHOD("indirectBr", "(JJI)J", indirectBr),
        IR_JNI_METHOD("addIndirectDestination", "(JJ)V", addIndirectDestination),
        IR_JNI_METHOD("removeIndirectDestination", "(JI)V", removeIndirectDestination),
        IR_JNI_METHOD("callBr", "(JJJJ[J[J[Ljava/lang/String;[[JLjava/lang/String;)J", callBr),
        IR_JNI_METHOD("vaArg", "(JJJLjava/lang/String;)J", vaArg),
        IR_JNI_METHOD("catchSwitch", "(JJJILjava/lang/String;)J", catchSwitch),
        IR_JNI_METHOD("getCatchSwitchParent", "(J)J", getCatchSwitchParent),
        IR_JNI_METHOD("getCatchSwitchUnwind", "(J)J", getCatchSwitchUnwind),
        IR_JNI_METHOD("catchSwitchHandlers", "(J)[J", catchSwitchHandlers),
        IR_JNI_METHOD("addCatchSwitchHandler", "(JJ)V", addCatchSwitchHandler),
        IR_JNI_METHOD("removeCatchSwitchHandler", "(JI)V", removeCatchSwitchHandler),
        IR_JNI_METHOD("funcletPad", "(JZJ[JLjava/lang/String;)J", funcletPad),
        IR_JNI_METHOD("getFuncletPadParent", "(J)J", getFuncletPadParent),
        IR_JNI_METHOD("funcletPadArgs", "(J)[J", funcletPadArgs),
        IR_JNI_METHOD("funcletReturn", "(JZJJ)J", funcletReturn),
        IR_JNI_METHOD("returnPad", "(J)J", returnPad),
    };
    return registerMethods(env, "gd/script/justclang/llvm/CfgNative", methods, std::size(methods));
}
} // namespace justclang::ir
