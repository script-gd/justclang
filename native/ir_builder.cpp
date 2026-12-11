// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/SmallVector.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/DerivedTypes.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/IRBuilder.h>
#include <llvm/IR/InlineAsm.h>
#include <llvm/IR/Instructions.h>
#include <llvm/IR/Module.h>
#include <llvm/Support/AtomicOrdering.h>
#include <llvm/Support/MathExtras.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <iterator>
#include <limits>
#include <optional>
#include <stdexcept>
#include <vector>

namespace justclang::ir {
namespace {
using namespace llvm;

enum class Position { Normal, Phi, Terminator, LandingPad };

void checkPosition(IRBuilder<> &result, Position position) {
    auto *block = result.GetInsertBlock();
    if (!block || !block->getParent() || !block->getModule()) {
        throw std::logic_error("IRBuilder requires an insertion point in an attached function");
    }
    auto where = result.GetInsertPoint();
    auto end = block->end();
    if (where == end && block->getTerminator()) {
        throw std::logic_error("Cannot insert after a basic block terminator");
    }
    if (position == Position::Terminator && where != end) {
        throw std::logic_error("A terminator must be inserted at the end of its block");
    }
    if (position == Position::Phi || position == Position::LandingPad) {
        if (!std::all_of(block->begin(), where, [](const Instruction &instruction) {
                return isa<PHINode>(instruction);
            })) {
            throw std::logic_error("PHI nodes and landing pads must precede ordinary instructions");
        }
        if (position == Position::LandingPad && where != end &&
            (isa<PHINode>(*where) || where->isEHPad())) {
            throw std::logic_error("A landing pad must follow all PHI nodes and precede ordinary instructions");
        }
    } else if (where != end && (isa<PHINode>(*where) || where->isEHPad())) {
        throw std::logic_error("An ordinary instruction must follow PHI nodes and exception pads");
    }
}

IRBuilder<> &at(jlong id, Position position = Position::Normal) {
    auto &result = builder(id);
    checkPosition(result, position);
    return result;
}

Value *operand(IRBuilder<> &ir, jlong id) {
    auto &result = value(id);
    requireCompatibleOperand(*ir.GetInsertBlock(), result);
    return &result;
}

Type *builderType(IRBuilder<> &ir, jlong id) {
    auto &result = type(id);
    if (&result.getContext() != &ir.getContext()) {
        throw std::invalid_argument("LLVM type belongs to another context");
    }
    return &result;
}

BasicBlock *destination(const BasicBlock &origin, jlong id) {
    auto &target = asValue<BasicBlock>(id);
    if (!origin.getParent() || target.getParent() != origin.getParent()) {
        throw std::invalid_argument("The destination belongs to a different function");
    }
    return &target;
}

SmallVector<Value *, 8> operands(JNIEnv *env, IRBuilder<> &ir, jlongArray values) {
    SmallVector<Value *, 8> result;
    for (auto id : longArray(env, values)) {
        result.push_back(operand(ir, id));
    }
    return result;
}

std::vector<jint> ints(JNIEnv *env, jintArray array) {
    if (!array) throw std::invalid_argument("Missing integer array");
    std::vector<jint> result(env->GetArrayLength(array));
    if (!result.empty()) {
        env->GetIntArrayRegion(array, 0, static_cast<jsize>(result.size()), result.data());
        if (env->ExceptionCheck()) throw std::runtime_error("Unable to read integer array");
    }
    return result;
}

void requirePointer(const Value &pointer) {
    if (!pointer.getType()->isPointerTy()) throw std::invalid_argument("Expected a pointer operand");
}

void requireMemoryType(Type *ty) {
    if (!ty->isFirstClassType() || !ty->isSized()) {
        throw std::invalid_argument("Expected a sized LLVM type");
    }
}

MaybeAlign optionalAlignment(jint alignment) {
    if (alignment < 0 || (alignment && !isPowerOf2_32(static_cast<uint32_t>(alignment)))) {
        throw std::invalid_argument("Alignment must be zero or a supported power of two");
    }
    return MaybeAlign(static_cast<unsigned>(alignment));
}

unsigned reserveCount(jint count) {
    if (count < 0) throw std::invalid_argument("Reserved count must be non-negative");
    return static_cast<unsigned>(count);
}

template <typename T, std::size_t N>
T enumValue(const std::array<T, N> &values, jint index) {
    if (index < 0 || static_cast<std::size_t>(index) >= N) throw std::invalid_argument("Invalid LLVM enum value");
    return values[static_cast<std::size_t>(index)];
}

AtomicOrdering ordering(jint ordinal) {
    constexpr std::array values{AtomicOrdering::NotAtomic, AtomicOrdering::Unordered,
                                AtomicOrdering::Monotonic, AtomicOrdering::Acquire, AtomicOrdering::Release,
                                AtomicOrdering::AcquireRelease, AtomicOrdering::SequentiallyConsistent};
    return enumValue(values, ordinal);
}

SyncScope::ID scope(LLVMContext &context, StringRef name) {
    if (name.empty()) return SyncScope::System;
    if (name == "singlethread") return SyncScope::SingleThread;
    SmallVector<StringRef, 8> existing;
    context.getSyncScopeNames(existing);
    if (existing.size() > std::numeric_limits<SyncScope::ID>::max() &&
        std::find(existing.begin(), existing.end(), name) == existing.end()) {
        throw std::invalid_argument("Too many LLVM synchronization scopes in this context");
    }
    return context.getOrInsertSyncScopeID(name);
}

GEPNoWrapFlags gepFlags(jint mask) {
    if (mask < 0 || mask > 7) throw std::invalid_argument("Invalid GEP flags");
    auto result = GEPNoWrapFlags::none();
    if (mask & 1) result |= GEPNoWrapFlags::inBounds();
    if (mask & 2) result |= GEPNoWrapFlags::noUnsignedSignedWrap();
    if (mask & 4) result |= GEPNoWrapFlags::noUnsignedWrap();
    return result;
}

void requireAtomicSize(Type *ty, const DataLayout &layout) {
    auto size = layout.getTypeSizeInBits(ty);
    if (size.isScalable() || size.getFixedValue() < 8 || !isPowerOf2_64(size.getFixedValue())) {
        throw std::invalid_argument("Atomic operand size must be a fixed power of two of at least eight bits");
    }
}

void requireAtomicAccess(Type *ty, const DataLayout &layout) {
    if (!ty->isIntOrPtrTy() && !ty->isFloatingPointTy()) {
        throw std::invalid_argument("Atomic loads and stores require an integer, pointer, or floating-point type");
    }
    requireAtomicSize(ty, layout);
}

jlong JNICALL create(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberBuilder(std::make_unique<IRBuilder<>>(context(id))); });
}

void JNICALL dispose(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] { eraseBuilder(id); });
}

void JNICALL setInsertPoint(JNIEnv *env, jclass, jlong id, jlong where, jboolean beforeInstruction) {
    guarded(env, [&] {
        if (beforeInstruction) setBuilderInsertPoint(id, &asValue<Instruction>(where));
        else setBuilderInsertPoint(id, &asValue<BasicBlock>(where));
    });
}

void JNICALL clearInsertionPoint(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] { clearBuilderInsertPoint(id); });
}

jlong JNICALL getInsertBlock(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jlong {
        auto *block = builderInsertBlock(id);
        return block ? rememberValue(block) : 0;
    });
}

jlongArray JNICALL saveInsertionPoint(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto *block = builderInsertBlock(id);
        if (!block) return toJavaLongArray(env, {0, 0});
        auto position = builder(id).GetInsertPoint();
        return toJavaLongArray(env, {rememberValue(block),
                                    position == block->end() ? 0 : rememberValue(&*position)});
    });
}

void JNICALL positionBuilder(JNIEnv *env, jclass, jlong id, jlong valueId, jint mode) {
    guarded(env, [&] {
        if (mode == 0) {
            auto &instruction = asValue<Instruction>(valueId);
            auto *block = instruction.getParent();
            if (!block || instruction.isTerminator())
                throw std::invalid_argument("Expected an attached non-terminator instruction");
            auto next = std::next(instruction.getIterator());
            if (next == block->end()) setBuilderInsertPoint(id, block);
            else setBuilderInsertPoint(id, &*next);
            return;
        }
        if (mode == 1) {
            auto &block = asValue<BasicBlock>(valueId);
            auto first = block.getFirstInsertionPt();
            if (first == block.end()) setBuilderInsertPoint(id, &block);
            else setBuilderInsertPoint(id, &*first);
            return;
        }
        auto &function = asValue<Function>(valueId);
        if (mode != 2 || function.isDeclaration() || &function.getContext() != &builderContext(id))
            throw std::invalid_argument("Expected a function definition in the builder context");
        auto &state = builderState(id);
        state.SetInsertPointPastAllocas(&function);
        auto &block = function.getEntryBlock();
        auto position = state.GetInsertPoint();
        if (position == block.end()) setBuilderInsertPoint(id, &block);
        else setBuilderInsertPoint(id, &*position);
    });
}

FastMathFlags fastMathFlags(jint mask) {
    if (mask < 0 || mask > 127) throw std::invalid_argument("Invalid fast-math flags");
    FastMathFlags flags;
    flags.setAllowReassoc(mask & 1);
    flags.setNoNaNs(mask & 2);
    flags.setNoInfs(mask & 4);
    flags.setNoSignedZeros(mask & 8);
    flags.setAllowReciprocal(mask & 16);
    flags.setAllowContract(mask & 32);
    flags.setApproxFunc(mask & 64);
    return flags;
}

jint fastMathMask(FastMathFlags flags) {
    return (flags.allowReassoc() ? 1 : 0) | (flags.noNaNs() ? 2 : 0) |
           (flags.noInfs() ? 4 : 0) | (flags.noSignedZeros() ? 8 : 0) |
           (flags.allowReciprocal() ? 16 : 0) | (flags.allowContract() ? 32 : 0) |
           (flags.approxFunc() ? 64 : 0);
}

void JNICALL setFastMathFlags(JNIEnv *env, jclass, jlong id, jint mask) {
    guarded(env, [&] { builderState(id).setFastMathFlags(fastMathFlags(mask)); });
}

jint JNICALL getFastMathFlags(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return fastMathMask(builderState(id).getFastMathFlags()); });
}

Instruction &fpInstruction(jlong id) {
    auto &result = asValue<Instruction>(id);
    if (!isa<FPMathOperator>(result)) throw std::invalid_argument("LLVM instruction does not accept fast-math flags");
    return result;
}

jint JNICALL getInstructionFastMathFlags(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return fastMathMask(fpInstruction(id).getFastMathFlags()); });
}

void JNICALL setInstructionFastMathFlags(JNIEnv *env, jclass, jlong id, jint mask) {
    guarded(env, [&] { fpInstruction(id).copyFastMathFlags(fastMathFlags(mask)); });
}

jint JNICALL getGEPFlags(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jint {
        auto flags = asValue<GetElementPtrInst>(id).getNoWrapFlags();
        return (flags.isInBounds() ? 1 : 0) | (flags.hasNoUnsignedSignedWrap() ? 2 : 0) |
               (flags.hasNoUnsignedWrap() ? 4 : 0);
    });
}

void JNICALL setGEPFlags(JNIEnv *env, jclass, jlong id, jint mask) {
    guarded(env, [&] { asValue<GetElementPtrInst>(id).setNoWrapFlags(gepFlags(mask)); });
}

void JNICALL setSameSign(JNIEnv *env, jclass, jlong id, jboolean enabled) {
    guarded(env, [&] { asValue<ICmpInst>(id).setSameSign(enabled); });
}

void JNICALL setDisjoint(JNIEnv *env, jclass, jlong id, jboolean enabled) {
    guarded(env, [&] { asValue<PossiblyDisjointInst>(id).setIsDisjoint(enabled); });
}

void JNICALL setConstrainedFP(JNIEnv *env, jclass, jlong id, jboolean enabled,
                             jint roundingMode, jint exceptionBehavior) {
    guarded(env, [&] {
        constexpr std::array modes{RoundingMode::Dynamic, RoundingMode::NearestTiesToEven,
            RoundingMode::TowardZero, RoundingMode::TowardPositive, RoundingMode::TowardNegative,
            RoundingMode::NearestTiesToAway};
        constexpr std::array behaviors{fp::ebIgnore, fp::ebMayTrap, fp::ebStrict};
        auto mode = enumValue(modes, roundingMode);
        auto behavior = enumValue(behaviors, exceptionBehavior);
        auto &ir = builderState(id);
        ir.setDefaultConstrainedRounding(mode);
        ir.setDefaultConstrainedExcept(behavior);
        ir.setIsFPConstrained(enabled);
    });
}

void JNICALL setConstrainedFPFunctionAttr(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] { builder(id).setConstrainedFPFunctionAttr(); });
}

void JNICALL insert(JNIEnv *env, jclass, jlong id, jlong instructionId) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(instructionId);
        auto position = instruction.isTerminator() ? Position::Terminator :
                        isa<PHINode>(instruction) ? Position::Phi :
                        isa<LandingPadInst>(instruction) ? Position::LandingPad : Position::Normal;
        at(id, position);
        insertBuilderInstruction(id, instructionId);
    });
}

jlong JNICALL binary(JNIEnv *env, jclass, jlong id, jint op, jlong left, jlong right, jstring label, jint flags) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *lhs = operand(ir, left);
        auto *rhs = operand(ir, right);
        constexpr std::array opcodes{Instruction::Add, Instruction::Sub, Instruction::Mul, Instruction::UDiv,
            Instruction::SDiv, Instruction::URem, Instruction::SRem, Instruction::Shl, Instruction::LShr,
            Instruction::AShr, Instruction::And, Instruction::Or, Instruction::Xor, Instruction::FAdd,
            Instruction::FSub, Instruction::FMul, Instruction::FDiv, Instruction::FRem};
        auto opcode = enumValue(opcodes, op);
        bool floating = opcode == Instruction::FAdd || opcode == Instruction::FSub ||
                        opcode == Instruction::FMul || opcode == Instruction::FDiv || opcode == Instruction::FRem;
        if (lhs->getType() != rhs->getType() ||
            !(floating ? lhs->getType()->isFPOrFPVectorTy() : lhs->getType()->isIntOrIntVectorTy())) {
            throw std::invalid_argument("Binary operands must have the same compatible LLVM type");
        }
        const auto name = utf8(env, label);
        bool nuw = flags & 1;
        bool nsw = flags & 2;
        bool exact = flags & 4;
        switch (opcode) {
        case Instruction::Add: return rememberValue(ir.CreateAdd(lhs, rhs, name, nuw, nsw));
        case Instruction::Sub: return rememberValue(ir.CreateSub(lhs, rhs, name, nuw, nsw));
        case Instruction::Mul: return rememberValue(ir.CreateMul(lhs, rhs, name, nuw, nsw));
        case Instruction::Shl: return rememberValue(ir.CreateShl(lhs, rhs, name, nuw, nsw));
        case Instruction::UDiv: return rememberValue(ir.CreateUDiv(lhs, rhs, name, exact));
        case Instruction::SDiv: return rememberValue(ir.CreateSDiv(lhs, rhs, name, exact));
        case Instruction::LShr: return rememberValue(ir.CreateLShr(lhs, rhs, name, exact));
        case Instruction::AShr: return rememberValue(ir.CreateAShr(lhs, rhs, name, exact));
        case Instruction::FAdd: return rememberValue(ir.CreateFAdd(lhs, rhs, name));
        case Instruction::FSub: return rememberValue(ir.CreateFSub(lhs, rhs, name));
        case Instruction::FMul: return rememberValue(ir.CreateFMul(lhs, rhs, name));
        case Instruction::FDiv: return rememberValue(ir.CreateFDiv(lhs, rhs, name));
        case Instruction::FRem: return rememberValue(ir.CreateFRem(lhs, rhs, name));
        default: return rememberValue(ir.CreateBinOp(opcode, lhs, rhs, name));
        }
    });
}

jlong JNICALL unary(JNIEnv *env, jclass, jlong id, jint op, jlong input, jstring label, jint flags) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *arg = operand(ir, input);
        auto *ty = arg->getType();
        const auto name = utf8(env, label);
        switch (op) {
        case 0:
        case 1:
            if (!ty->isIntOrIntVectorTy()) throw std::invalid_argument("Expected an integer operand");
            return rememberValue(op == 0 ? ir.CreateNeg(arg, name, (flags & 2) != 0) : ir.CreateNot(arg, name));
        case 2:
            if (!ty->isFPOrFPVectorTy()) throw std::invalid_argument("Expected a floating-point operand");
            return rememberValue(ir.CreateFNeg(arg, name));
        case 3:
            if (!ty->isFirstClassType() || ty->isTokenTy() || ty->isMetadataTy() || ty->isLabelTy()) {
                throw std::invalid_argument("Expected a freeze-compatible operand");
            }
            return rememberValue(ir.CreateFreeze(arg, name));
        default:
            throw std::invalid_argument("Invalid LLVM unary operation");
        }
    });
}

jlong JNICALL compare(JNIEnv *env, jclass, jlong id, jboolean floating, jint predicate,
                      jlong left, jlong right, jstring label, jboolean signaling) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *lhs = operand(ir, left);
        auto *rhs = operand(ir, right);
        auto *ty = lhs->getType();
        if (ty != rhs->getType()) throw std::invalid_argument("Comparison operands must have the same type");
        const auto name = utf8(env, label);
        if (floating) {
            constexpr std::array predicates{CmpInst::FCMP_FALSE, CmpInst::FCMP_OEQ, CmpInst::FCMP_OGT,
                CmpInst::FCMP_OGE, CmpInst::FCMP_OLT, CmpInst::FCMP_OLE, CmpInst::FCMP_ONE, CmpInst::FCMP_ORD,
                CmpInst::FCMP_UNO, CmpInst::FCMP_UEQ, CmpInst::FCMP_UGT, CmpInst::FCMP_UGE, CmpInst::FCMP_ULT,
                CmpInst::FCMP_ULE, CmpInst::FCMP_UNE, CmpInst::FCMP_TRUE};
            if (!ty->isFPOrFPVectorTy()) throw std::invalid_argument("Expected a floating-point type");
            auto p = enumValue(predicates, predicate);
            return rememberValue(signaling ? ir.CreateFCmpS(p, lhs, rhs, name) : ir.CreateFCmp(p, lhs, rhs, name));
        }
        constexpr std::array predicates{CmpInst::ICMP_EQ, CmpInst::ICMP_NE, CmpInst::ICMP_UGT, CmpInst::ICMP_UGE,
            CmpInst::ICMP_ULT, CmpInst::ICMP_ULE, CmpInst::ICMP_SGT, CmpInst::ICMP_SGE, CmpInst::ICMP_SLT,
            CmpInst::ICMP_SLE};
        if (!ty->isIntOrIntVectorTy() && !ty->isPtrOrPtrVectorTy()) {
            throw std::invalid_argument("Expected an integer or pointer comparison operand");
        }
        return rememberValue(ir.CreateICmp(enumValue(predicates, predicate), lhs, rhs, name));
    });
}

jlong JNICALL castValue(JNIEnv *env, jclass, jlong id, jint op, jlong input, jlong typeId, jstring label, jint flags) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *arg = operand(ir, input);
        auto *ty = builderType(ir, typeId);
        constexpr std::array opcodes{Instruction::Trunc, Instruction::ZExt, Instruction::SExt, Instruction::FPToUI,
            Instruction::FPToSI, Instruction::UIToFP, Instruction::SIToFP, Instruction::FPTrunc, Instruction::FPExt,
            Instruction::PtrToInt, Instruction::IntToPtr, Instruction::BitCast, Instruction::AddrSpaceCast};
        auto opcode = enumValue(opcodes, op);
        if (!CastInst::castIsValid(opcode, arg, ty)) throw std::invalid_argument("Invalid LLVM cast types");
        const auto name = utf8(env, label);
        switch (opcode) {
        case Instruction::Trunc: return rememberValue(ir.CreateTrunc(arg, ty, name, flags & 1, flags & 2));
        case Instruction::ZExt: return rememberValue(ir.CreateZExt(arg, ty, name, flags & 8));
        case Instruction::FPToUI: return rememberValue(ir.CreateFPToUI(arg, ty, name));
        case Instruction::FPToSI: return rememberValue(ir.CreateFPToSI(arg, ty, name));
        case Instruction::UIToFP: return rememberValue(ir.CreateUIToFP(arg, ty, name, flags & 8));
        case Instruction::SIToFP: return rememberValue(ir.CreateSIToFP(arg, ty, name));
        case Instruction::FPTrunc: return rememberValue(ir.CreateFPTrunc(arg, ty, name));
        case Instruction::FPExt: return rememberValue(ir.CreateFPExt(arg, ty, name));
        default: return rememberValue(ir.CreateCast(opcode, arg, ty, name));
        }
    });
}

jlong JNICALL selectValue(JNIEnv *env, jclass, jlong id, jlong condition, jlong trueId, jlong falseId, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *test = operand(ir, condition);
        auto *ifTrue = operand(ir, trueId);
        auto *ifFalse = operand(ir, falseId);
        auto *selectedType = ifTrue->getType();
        if (!selectedType->isFirstClassType() || selectedType->isLabelTy() || selectedType->isMetadataTy()) {
            throw std::invalid_argument("Invalid LLVM select result type");
        }
        if (const auto *reason = SelectInst::areInvalidOperands(test, ifTrue, ifFalse)) {
            throw std::invalid_argument(reason);
        }
        return rememberValue(ir.CreateSelect(test, ifTrue, ifFalse, utf8(env, label)));
    });
}

jlong JNICALL allocaValue(JNIEnv *env, jclass, jlong id, jlong typeId, jlong count, jint addressSpace, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *ty = builderType(ir, typeId);
        requireMemoryType(ty);
        auto *size = count ? operand(ir, count) : nullptr;
        if (size && !size->getType()->isIntegerTy()) throw std::invalid_argument("Allocation count must be an integer");
        const auto name = utf8(env, label);
        if (addressSpace < -1 || addressSpace > 0x00ffffff) {
            throw std::invalid_argument("Address space is out of range");
        }
        return rememberValue(addressSpace == -1 ? ir.CreateAlloca(ty, size, name) :
                             ir.CreateAlloca(ty, static_cast<unsigned>(addressSpace), size, name));
    });
}

jlong JNICALL loadValue(JNIEnv *env, jclass, jlong id, jlong typeId, jlong pointer, jboolean isVolatile,
                        jint alignment, jstring label, jint memoryOrdering, jstring scopeName) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *ty = builderType(ir, typeId);
        auto *ptr = operand(ir, pointer);
        requireMemoryType(ty);
        requirePointer(*ptr);
        auto order = ordering(memoryOrdering);
        if (order == AtomicOrdering::Release || order == AtomicOrdering::AcquireRelease)
            throw std::invalid_argument("Invalid atomic load ordering");
        SyncScope::ID sync = SyncScope::System;
        if (order != AtomicOrdering::NotAtomic) {
            requireAtomicAccess(ty, ir.GetInsertBlock()->getDataLayout());
            sync = scope(ir.getContext(), utf8(env, scopeName));
        }
        auto *result = ir.CreateAlignedLoad(ty, ptr, optionalAlignment(alignment), isVolatile, utf8(env, label));
        result->setAtomic(order, sync);
        return rememberValue(result);
    });
}

jlong JNICALL storeValue(JNIEnv *env, jclass, jlong id, jlong input, jlong pointer, jboolean isVolatile,
                         jint alignment, jint memoryOrdering, jstring scopeName) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *stored = operand(ir, input);
        auto *ptr = operand(ir, pointer);
        requireMemoryType(stored->getType());
        requirePointer(*ptr);
        auto order = ordering(memoryOrdering);
        if (order == AtomicOrdering::Acquire || order == AtomicOrdering::AcquireRelease)
            throw std::invalid_argument("Invalid atomic store ordering");
        SyncScope::ID sync = SyncScope::System;
        if (order != AtomicOrdering::NotAtomic) {
            requireAtomicAccess(stored->getType(), ir.GetInsertBlock()->getDataLayout());
            sync = scope(ir.getContext(), utf8(env, scopeName));
        }
        auto *result = ir.CreateAlignedStore(stored, ptr, optionalAlignment(alignment), isVolatile);
        result->setAtomic(order, sync);
        return rememberValue(result);
    });
}

jlong JNICALL gepValue(JNIEnv *env, jclass, jlong id, jlong typeId, jlong pointer, jlongArray indices,
                       jint flags, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *ty = builderType(ir, typeId);
        auto *ptr = operand(ir, pointer);
        auto args = operands(env, ir, indices);
        requireMemoryType(ty);
        if (!ptr->getType()->isPtrOrPtrVectorTy()) throw std::invalid_argument("Expected a GEP pointer");
        std::optional<ElementCount> lanes;
        auto checkLanes = [&](Type *part) {
            if (auto *vector = dyn_cast<VectorType>(part)) {
                auto count = vector->getElementCount();
                if (lanes && *lanes != count) throw std::invalid_argument("Incompatible GEP vector lane counts");
                lanes = count;
            }
        };
        checkLanes(ptr->getType());
        for (auto *index : args) {
            if (!index->getType()->isIntOrIntVectorTy()) throw std::invalid_argument("GEP indices must be integers");
            checkLanes(index->getType());
        }
        if (!GetElementPtrInst::getIndexedType(ty, args)) throw std::invalid_argument("Invalid GEP indices");
        const auto name = utf8(env, label);
        return rememberValue(ir.CreateGEP(ty, ptr, args, name, gepFlags(flags)));
    });
}

void JNICALL setMemoryOrdering(JNIEnv *env, jclass, jlong id, jint ordinal, jstring scopeName) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        auto order = ordering(ordinal);
        auto *module = instruction.getParent() ? instruction.getModule() : nullptr;
        if (order != AtomicOrdering::NotAtomic && !module) throw std::logic_error("Atomic access requires an attached module");
        auto name = utf8(env, scopeName);
        if (order == AtomicOrdering::NotAtomic && !name.empty()) {
            throw std::invalid_argument("Non-atomic memory access requires system scope");
        }
        if (auto *load = dyn_cast<LoadInst>(&instruction)) {
            if (order == AtomicOrdering::Release || order == AtomicOrdering::AcquireRelease) {
                throw std::invalid_argument("Invalid atomic load ordering");
            }
            if (order != AtomicOrdering::NotAtomic) requireAtomicAccess(load->getType(), module->getDataLayout());
            load->setAtomic(order, scope(load->getContext(), name));
        } else if (auto *store = dyn_cast<StoreInst>(&instruction)) {
            if (order == AtomicOrdering::Acquire || order == AtomicOrdering::AcquireRelease) {
                throw std::invalid_argument("Invalid atomic store ordering");
            }
            if (order != AtomicOrdering::NotAtomic) {
                requireAtomicAccess(store->getValueOperand()->getType(), module->getDataLayout());
            }
            store->setAtomic(order, scope(store->getContext(), name));
        } else {
            throw std::invalid_argument("Atomic ordering requires a load or store");
        }
    });
}

void JNICALL setAtomicVolatile(JNIEnv *env, jclass, jlong id, jboolean enabled) {
    guarded(env, [&] {
        auto &instruction = value(id);
        if (auto *rmw = dyn_cast<AtomicRMWInst>(&instruction)) rmw->setVolatile(enabled);
        else if (auto *cmp = dyn_cast<AtomicCmpXchgInst>(&instruction)) cmp->setVolatile(enabled);
        else throw std::invalid_argument("Expected an atomic RMW or compare-and-exchange");
    });
}

jlong JNICALL phiValue(JNIEnv *env, jclass, jlong id, jlong typeId, jint reserved, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Phi);
        auto *ty = builderType(ir, typeId);
        if (!ty->isFirstClassType() || ty->isTokenTy() || ty->isLabelTy() || ty->isMetadataTy()) {
            throw std::invalid_argument("Invalid PHI type");
        }
        return rememberValue(ir.CreatePHI(ty, reserveCount(reserved), utf8(env, label)));
    });
}

void JNICALL addIncoming(JNIEnv *env, jclass, jlong id, jlongArray values, jlongArray blocks) {
    guarded(env, [&] {
        auto &phi = asValue<PHINode>(id);
        if (!phi.getParent()) throw std::logic_error("PHI must be inserted before adding predecessors");
        auto valueIds = longArray(env, values);
        auto blockIds = longArray(env, blocks);
        if (valueIds.size() != blockIds.size()) throw std::invalid_argument("Mismatched PHI operands");
        SmallVector<std::pair<Value *, BasicBlock *>, 8> additions;
        for (std::size_t i = 0; i < valueIds.size(); ++i) {
            auto &incoming = value(valueIds[i]);
            auto *block = destination(*phi.getParent(), blockIds[i]);
            requireCompatibleOperand(phi, incoming);
            if (incoming.getType() != phi.getType()) throw std::invalid_argument("PHI incoming value has the wrong type");
            int existing = phi.getBasicBlockIndex(block);
            if ((existing >= 0 && phi.getIncomingValue(existing) != &incoming) ||
                std::any_of(additions.begin(), additions.end(), [&](const auto &pair) {
                    return pair.second == block && pair.first != &incoming;
                })) {
                throw std::invalid_argument("PHI edges from the same block need the same value");
            }
            additions.emplace_back(&incoming, block);
        }
        for (const auto &pair : additions) phi.addIncoming(pair.first, pair.second);
    });
}

jlong JNICALL createSwitch(JNIEnv *env, jclass, jlong id, jlong condition, jlong otherwise, jint reserved) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Terminator);
        auto *test = operand(ir, condition);
        if (!test->getType()->isIntegerTy()) throw std::invalid_argument("Switch condition must be an integer");
        return rememberValue(ir.CreateSwitch(test, destination(*ir.GetInsertBlock(), otherwise), reserveCount(reserved)));
    });
}

void JNICALL addCase(JNIEnv *env, jclass, jlong id, jlong constant, jlong block) {
    guarded(env, [&] {
        auto &instruction = asValue<SwitchInst>(id);
        if (!instruction.getParent()) throw std::logic_error("Switch must be inserted before adding cases");
        auto &key = asValue<ConstantInt>(constant);
        auto *target = destination(*instruction.getParent(), block);
        if (key.getType() != instruction.getCondition()->getType() ||
            instruction.findCaseValue(&key) != instruction.case_default()) {
            throw std::invalid_argument("Switch case must have the condition type and a unique value");
        }
        instruction.addCase(&key, target);
    });
}

jlong JNICALL branch(JNIEnv *env, jclass, jlong id, jlong condition, jlong whenTrue, jlong whenFalse) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Terminator);
        auto *origin = ir.GetInsertBlock();
        auto *ifTrue = destination(*origin, whenTrue);
        if (!condition) return rememberValue(ir.CreateBr(ifTrue));
        auto *test = operand(ir, condition);
        if (!test->getType()->isIntegerTy(1)) throw std::invalid_argument("Branch condition must be i1");
        return rememberValue(ir.CreateCondBr(test, ifTrue, destination(*origin, whenFalse)));
    });
}

jlong JNICALL retValue(JNIEnv *env, jclass, jlong id, jlong input) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Terminator);
        auto *resultType = ir.GetInsertBlock()->getParent()->getReturnType();
        if (resultType->isVoidTy()) {
            if (input) throw std::invalid_argument("A void function cannot return a value");
            return rememberValue(ir.CreateRetVoid());
        }
        auto *returned = input ? operand(ir, input) : nullptr;
        if (!returned || resultType != returned->getType()) throw std::invalid_argument("Invalid return type");
        return rememberValue(ir.CreateRet(returned));
    });
}

jlong JNICALL unreachable(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(at(id, Position::Terminator).CreateUnreachable()); });
}

jlong JNICALL aggregateRet(JNIEnv *env, jclass, jlong id, jlongArray values) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Terminator);
        auto *result = dyn_cast<StructType>(ir.getCurrentFunctionReturnType());
        auto elements = operands(env, ir, values);
        if (!result || result->isOpaque() || result->getNumElements() != elements.size())
            throw std::invalid_argument("Aggregate return requires the function's struct result elements");
        for (unsigned i = 0; i < elements.size(); ++i)
            if (elements[i]->getType() != result->getElementType(i))
                throw std::invalid_argument("Invalid aggregate return element type");
        return rememberValue(ir.CreateAggregateRet(elements.data(), static_cast<unsigned>(elements.size())));
    });
}

jlong JNICALL globalString(JNIEnv *env, jclass, jlong id, jlong moduleId, jbyteArray text,
                          jstring label, jint addressSpace, jboolean addNull) {
    return guarded(env, [&] {
        if (!text || addressSpace < 0 || addressSpace >= (1 << 24))
            throw std::invalid_argument("Invalid LLVM global string arguments");
        auto &ir = moduleId == 0 ? builder(id) : builderState(id);
        auto *owner = moduleId == 0 ? ir.GetInsertBlock()->getModule() : &module(moduleId);
        if (!owner) throw std::logic_error("LLVM global string requires a module");
        if (&owner->getContext() != &ir.getContext())
            throw std::invalid_argument("LLVM module belongs to another context");
        std::vector<jbyte> bytes(static_cast<size_t>(env->GetArrayLength(text)));
        if (!bytes.empty()) {
            env->GetByteArrayRegion(text, 0, static_cast<jsize>(bytes.size()), bytes.data());
            if (env->ExceptionCheck()) throw std::runtime_error("Unable to read global string bytes");
        }
        StringRef contents = bytes.empty() ? StringRef() :
                             StringRef(reinterpret_cast<const char *>(bytes.data()), bytes.size());
        return rememberValue(ir.CreateGlobalString(contents, utf8(env, label),
                                                  static_cast<unsigned>(addressSpace), owner, addNull));
    });
}

jlong JNICALL intCast(JNIEnv *env, jclass, jlong id, jlong valueId, jlong typeId, jboolean isSigned,
                      jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *input = operand(ir, valueId);
        auto *target = builderType(ir, typeId);
        if (!input->getType()->isIntOrIntVectorTy() || !target->isIntOrIntVectorTy())
            throw std::invalid_argument("LLVM integer casts require integer or integer vector types");
        if (input->getType() == target) return valueId;
        auto *sourceVector = dyn_cast<VectorType>(input->getType());
        auto *targetVector = dyn_cast<VectorType>(target);
        if ((sourceVector == nullptr) != (targetVector == nullptr) ||
            (sourceVector && sourceVector->getElementCount() != targetVector->getElementCount())) {
            throw std::invalid_argument("LLVM integer cast vector lane counts differ");
        }
        auto op = CastInst::getCastOpcode(input, isSigned, target, isSigned);
        if (!CastInst::castIsValid(op, input, target))
            throw std::invalid_argument("Incompatible LLVM integer cast types");
        return rememberValue(ir.CreateIntCast(input, target, isSigned, utf8(env, label)));
    });
}

FunctionType *callSignature(IRBuilder<> &ir, jlong typeId, Value *callee, ArrayRef<Value *> args) {
    auto *signature = dyn_cast<FunctionType>(builderType(ir, typeId));
    if (!signature || !callee->getType()->isPointerTy()) throw std::invalid_argument("Expected a function type and callee pointer");
    if (auto *direct = dyn_cast<Function>(callee); direct && direct->getFunctionType() != signature) {
        throw std::invalid_argument("The call type differs from the direct callee type");
    }
    if (auto *assembly = dyn_cast<InlineAsm>(callee); assembly && assembly->getFunctionType() != signature) {
        throw std::invalid_argument("The call type differs from the inline assembly type");
    }
    auto count = signature->getNumParams();
    if (args.size() < count || (!signature->isVarArg() && args.size() != count)) {
        throw std::invalid_argument("Incorrect number of call arguments");
    }
    for (unsigned i = 0; i < count; ++i) {
        if (args[i]->getType() != signature->getParamType(i)) throw std::invalid_argument("Call argument type mismatch");
    }
    for (auto *arg : args.drop_front(count)) {
        if (!arg->getType()->isFirstClassType()) throw std::invalid_argument("Invalid variadic argument type");
    }
    return signature;
}

jlong JNICALL callValue(JNIEnv *env, jclass, jlong id, jlong typeId, jlong calleeId, jlongArray arguments, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *callee = operand(ir, calleeId);
        auto args = operands(env, ir, arguments);
        auto *signature = callSignature(ir, typeId, callee, args);
        auto name = utf8(env, label);
        if (signature->getReturnType()->isVoidTy() && !name.empty()) {
            throw std::invalid_argument("A void call cannot have a result name");
        }
        return rememberValue(ir.CreateCall(signature, callee, args, name));
    });
}

jlong JNICALL invokeValue(JNIEnv *env, jclass, jlong id, jlong typeId, jlong calleeId, jlongArray arguments,
                          jlong normalId, jlong unwindId, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Terminator);
        auto *callee = operand(ir, calleeId);
        auto args = operands(env, ir, arguments);
        auto *signature = callSignature(ir, typeId, callee, args);
        auto *normal = destination(*ir.GetInsertBlock(), normalId);
        auto *unwind = destination(*ir.GetInsertBlock(), unwindId);
        auto name = utf8(env, label);
        if (signature->getReturnType()->isVoidTy() && !name.empty()) {
            throw std::invalid_argument("A void invoke cannot have a result name");
        }
        return rememberValue(ir.CreateInvoke(signature, callee, normal, unwind, args, name));
    });
}

jlong JNICALL landingPad(JNIEnv *env, jclass, jlong id, jlong typeId, jint count, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::LandingPad);
        auto *ty = builderType(ir, typeId);
        if (!ty->isStructTy()) throw std::invalid_argument("Landing pad result must be a structure");
        return rememberValue(ir.CreateLandingPad(ty, reserveCount(count), utf8(env, label)));
    });
}

void JNICALL setLandingPadCleanup(JNIEnv *env, jclass, jlong id, jboolean enabled) {
    guarded(env, [&] { asValue<LandingPadInst>(id).setCleanup(enabled); });
}

void JNICALL addLandingPadClause(JNIEnv *env, jclass, jlong id, jlong clauseId) {
    guarded(env, [&] {
        auto &pad = asValue<LandingPadInst>(id);
        auto &clause = asValue<Constant>(clauseId);
        requireCompatibleOperand(pad, clause);
        if (!clause.getType()->isPointerTy() && !clause.getType()->isArrayTy()) {
            throw std::invalid_argument("Landing pad clause must be a pointer or array constant");
        }
        pad.addClause(&clause);
    });
}

void JNICALL setPersonalityFunction(JNIEnv *env, jclass, jlong functionId, jlong personalityId) {
    guarded(env, [&] {
        auto &function = asValue<Function>(functionId);
        auto *personality = personalityId ? &asValue<Constant>(personalityId) : nullptr;
        if (personality) {
            requireCompatibleOperand(function, *personality);
            requirePointer(*personality);
        }
        function.setPersonalityFn(personality);
    });
}

jlong JNICALL resumeValue(JNIEnv *env, jclass, jlong id, jlong valueId) {
    return guarded(env, [&] {
        auto &ir = at(id, Position::Terminator);
        auto *exception = operand(ir, valueId);
        if (!exception->getType()->isStructTy()) throw std::invalid_argument("Resume operand must be a structure");
        return rememberValue(ir.CreateResume(exception));
    });
}

jlong JNICALL elementValue(JNIEnv *env, jclass, jlong id, jlong vectorId, jlong elementId, jlong indexId, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *vector = operand(ir, vectorId);
        auto *index = operand(ir, indexId);
        auto name = utf8(env, label);
        if (elementId) {
            auto *item = operand(ir, elementId);
            if (!InsertElementInst::isValidOperands(vector, item, index)) throw std::invalid_argument("Invalid vector insertion operands");
            return rememberValue(ir.CreateInsertElement(vector, item, index, name));
        }
        if (!ExtractElementInst::isValidOperands(vector, index)) throw std::invalid_argument("Invalid vector extraction operands");
        return rememberValue(ir.CreateExtractElement(vector, index, name));
    });
}

jlong JNICALL shuffleValue(JNIEnv *env, jclass, jlong id, jlong first, jlong second, jintArray maskArray, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *lhs = operand(ir, first);
        auto *rhs = operand(ir, second);
        auto words = ints(env, maskArray);
        std::vector<int> mask(words.begin(), words.end());
        if (mask.empty() || !ShuffleVectorInst::isValidOperands(lhs, rhs, mask)) {
            throw std::invalid_argument("Invalid shuffle mask or vector types");
        }
        return rememberValue(ir.CreateShuffleVector(lhs, rhs, mask, utf8(env, label)));
    });
}

jlong JNICALL aggregateValue(JNIEnv *env, jclass, jlong id, jlong aggregateId, jlong elementId,
                             jintArray indices, jstring label) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *aggregate = operand(ir, aggregateId);
        SmallVector<unsigned, 8> paths;
        for (auto index : ints(env, indices)) {
            if (index < 0) throw std::invalid_argument("Aggregate indices must be non-negative");
            paths.push_back(static_cast<unsigned>(index));
        }
        auto *itemType = paths.empty() ? nullptr : ExtractValueInst::getIndexedType(aggregate->getType(), paths);
        if (!itemType) throw std::invalid_argument("Invalid aggregate index path");
        auto name = utf8(env, label);
        if (elementId) {
            auto *item = operand(ir, elementId);
            if (item->getType() != itemType) throw std::invalid_argument("Aggregate item type mismatch");
            return rememberValue(ir.CreateInsertValue(aggregate, item, paths, name));
        }
        return rememberValue(ir.CreateExtractValue(aggregate, paths, name));
    });
}

jlong JNICALL fence(JNIEnv *env, jclass, jlong id, jint ordinal, jstring scopeName) {
    return guarded(env, [&] {
        auto order = ordering(ordinal);
        if (order == AtomicOrdering::NotAtomic || order == AtomicOrdering::Unordered ||
            order == AtomicOrdering::Monotonic) {
            throw std::invalid_argument("Invalid fence ordering");
        }
        auto &ir = at(id);
        return rememberValue(ir.CreateFence(order, scope(ir.getContext(), utf8(env, scopeName))));
    });
}

jlong JNICALL atomicRmw(JNIEnv *env, jclass, jlong id, jint operation, jlong pointer, jlong input,
                        jint ordinal, jint alignment, jstring scopeName) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *ptr = operand(ir, pointer);
        auto *arg = operand(ir, input);
        requirePointer(*ptr);
        auto order = ordering(ordinal);
        if (order == AtomicOrdering::NotAtomic || order == AtomicOrdering::Unordered) {
            throw std::invalid_argument("Invalid atomic RMW ordering");
        }
        constexpr std::array operations{AtomicRMWInst::Xchg, AtomicRMWInst::Add, AtomicRMWInst::Sub,
            AtomicRMWInst::And, AtomicRMWInst::Nand, AtomicRMWInst::Or, AtomicRMWInst::Xor, AtomicRMWInst::Max,
            AtomicRMWInst::Min, AtomicRMWInst::UMax, AtomicRMWInst::UMin, AtomicRMWInst::FAdd, AtomicRMWInst::FSub,
            AtomicRMWInst::FMax, AtomicRMWInst::FMin, AtomicRMWInst::UIncWrap, AtomicRMWInst::UDecWrap,
            AtomicRMWInst::USubCond, AtomicRMWInst::USubSat};
        auto op = enumValue(operations, operation);
        auto *ty = arg->getType();
        bool valid = ty->isIntegerTy();
        if (op == AtomicRMWInst::Xchg) valid = valid || ty->isFloatingPointTy() || ty->isPointerTy();
        else if (AtomicRMWInst::isFPOperation(op)) valid = ty->isFPOrFPVectorTy() && !isa<ScalableVectorType>(ty);
        if (!valid) throw std::invalid_argument("Invalid atomic RMW value type");
        requireAtomicSize(ty, ir.GetInsertBlock()->getDataLayout());
        return rememberValue(ir.CreateAtomicRMW(op, ptr, arg, optionalAlignment(alignment),
                                               order, scope(ir.getContext(), utf8(env, scopeName))));
    });
}

jlong JNICALL atomicCmpXchg(JNIEnv *env, jclass, jlong id, jlong pointer, jlong expected, jlong replacement,
                            jint onSuccess, jint onFailure, jint alignment, jstring scopeName, jboolean weak) {
    return guarded(env, [&] {
        auto &ir = at(id);
        auto *ptr = operand(ir, pointer);
        auto *old = operand(ir, expected);
        auto *next = operand(ir, replacement);
        requirePointer(*ptr);
        auto *ty = old->getType();
        if (ty != next->getType() || !ty->isIntOrPtrTy()) {
            throw std::invalid_argument("Compare-and-exchange expects equal integer or pointer value types");
        }
        requireAtomicSize(ty, ir.GetInsertBlock()->getDataLayout());
        auto success = ordering(onSuccess);
        auto failure = ordering(onFailure);
        if (!AtomicCmpXchgInst::isValidSuccessOrdering(success) || !AtomicCmpXchgInst::isValidFailureOrdering(failure)) {
            throw std::invalid_argument("Invalid compare-and-exchange ordering");
        }
        auto *result = ir.CreateAtomicCmpXchg(ptr, old, next, optionalAlignment(alignment), success, failure,
                                            scope(ir.getContext(), utf8(env, scopeName)));
        result->setWeak(weak);
        return rememberValue(result);
    });
}
} // namespace

void checkBuilderInsertion(llvm::IRBuilder<> &ir, bool terminator) {
    checkPosition(ir, terminator ? Position::Terminator : Position::Normal);
}

void checkBuilderOperand(llvm::IRBuilder<> &ir, const llvm::Value &operand) {
    auto *block = ir.GetInsertBlock();
    if (!block) throw std::logic_error("LLVM builder does not have an insertion block");
    requireCompatibleOperand(*block, operand);
}

llvm::FunctionType *checkCallSignature(llvm::IRBuilder<> &ir, jlong typeId,
                                       llvm::Value *callee, llvm::ArrayRef<llvm::Value *> args) {
    return callSignature(ir, typeId, callee, args);
}

bool registerBuilder(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("create", "(J)J", create),
        IR_JNI_METHOD("dispose", "(J)V", dispose),
        IR_JNI_METHOD("setInsertPoint", "(JJZ)V", setInsertPoint),
        IR_JNI_METHOD("clearInsertionPoint", "(J)V", clearInsertionPoint),
        IR_JNI_METHOD("getInsertBlock", "(J)J", getInsertBlock),
        IR_JNI_METHOD("saveInsertionPoint", "(J)[J", saveInsertionPoint),
        IR_JNI_METHOD("position", "(JJI)V", positionBuilder),
        IR_JNI_METHOD("setFastMathFlags", "(JI)V", setFastMathFlags),
        IR_JNI_METHOD("getFastMathFlags", "(J)I", getFastMathFlags),
        IR_JNI_METHOD("getInstructionFastMathFlags", "(J)I", getInstructionFastMathFlags),
        IR_JNI_METHOD("setInstructionFastMathFlags", "(JI)V", setInstructionFastMathFlags),
        IR_JNI_METHOD("getGEPFlags", "(J)I", getGEPFlags),
        IR_JNI_METHOD("setGEPFlags", "(JI)V", setGEPFlags),
        IR_JNI_METHOD("setSameSign", "(JZ)V", setSameSign),
        IR_JNI_METHOD("setDisjoint", "(JZ)V", setDisjoint),
        IR_JNI_METHOD("setConstrainedFP", "(JZII)V", setConstrainedFP),
        IR_JNI_METHOD("setConstrainedFPFunctionAttr", "(J)V", setConstrainedFPFunctionAttr),
        IR_JNI_METHOD("insert", "(JJ)V", insert),
        IR_JNI_METHOD("binary", "(JIJJLjava/lang/String;I)J", binary),
        IR_JNI_METHOD("unary", "(JIJLjava/lang/String;I)J", unary),
        IR_JNI_METHOD("compare", "(JZIJJLjava/lang/String;Z)J", compare),
        IR_JNI_METHOD("cast", "(JIJJLjava/lang/String;I)J", castValue),
        IR_JNI_METHOD("select", "(JJJJLjava/lang/String;)J", selectValue),
        IR_JNI_METHOD("alloca", "(JJJILjava/lang/String;)J", allocaValue),
        IR_JNI_METHOD("load", "(JJJZILjava/lang/String;ILjava/lang/String;)J", loadValue),
        IR_JNI_METHOD("store", "(JJJZIILjava/lang/String;)J", storeValue),
        IR_JNI_METHOD("gep", "(JJJ[JILjava/lang/String;)J", gepValue),
        IR_JNI_METHOD("setMemoryOrdering", "(JILjava/lang/String;)V", setMemoryOrdering),
        IR_JNI_METHOD("setAtomicVolatile", "(JZ)V", setAtomicVolatile),
        IR_JNI_METHOD("phi", "(JJILjava/lang/String;)J", phiValue),
        IR_JNI_METHOD("addIncoming", "(J[J[J)V", addIncoming),
        IR_JNI_METHOD("switchInst", "(JJJI)J", createSwitch),
        IR_JNI_METHOD("addCase", "(JJJ)V", addCase),
        IR_JNI_METHOD("branch", "(JJJJ)J", branch),
        IR_JNI_METHOD("ret", "(JJ)J", retValue),
        IR_JNI_METHOD("aggregateRet", "(J[J)J", aggregateRet),
        IR_JNI_METHOD("globalString", "(JJ[BLjava/lang/String;IZ)J", globalString),
        IR_JNI_METHOD("intCast", "(JJJZLjava/lang/String;)J", intCast),
        IR_JNI_METHOD("unreachable", "(J)J", unreachable),
        IR_JNI_METHOD("call", "(JJJ[JLjava/lang/String;)J", callValue),
        IR_JNI_METHOD("invoke", "(JJJ[JJJLjava/lang/String;)J", invokeValue),
        IR_JNI_METHOD("landingPad", "(JJILjava/lang/String;)J", landingPad),
        IR_JNI_METHOD("setLandingPadCleanup", "(JZ)V", setLandingPadCleanup),
        IR_JNI_METHOD("addLandingPadClause", "(JJ)V", addLandingPadClause),
        IR_JNI_METHOD("setPersonalityFunction", "(JJ)V", setPersonalityFunction),
        IR_JNI_METHOD("resume", "(JJ)J", resumeValue),
        IR_JNI_METHOD("element", "(JJJJLjava/lang/String;)J", elementValue),
        IR_JNI_METHOD("shuffle", "(JJJ[ILjava/lang/String;)J", shuffleValue),
        IR_JNI_METHOD("aggregate", "(JJJ[ILjava/lang/String;)J", aggregateValue),
        IR_JNI_METHOD("fence", "(JILjava/lang/String;)J", fence),
        IR_JNI_METHOD("atomicRmw", "(JIJJIILjava/lang/String;)J", atomicRmw),
        IR_JNI_METHOD("atomicCmpXchg", "(JJJJIIILjava/lang/String;Z)J", atomicCmpXchg)
    };
    return registerMethods(env, "gd/script/justclang/llvm/BuilderNative", methods, std::size(methods));
}
} // namespace justclang::ir
