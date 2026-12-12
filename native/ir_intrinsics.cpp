// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/ArrayRef.h>
#include <llvm/ADT/SmallVector.h>
#include <llvm/IR/Attributes.h>
#include <llvm/IR/DerivedTypes.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/Intrinsics.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/Statepoint.h>
#include <llvm/Support/MathExtras.h>

#include <limits>

namespace justclang::ir {
namespace {
using namespace llvm;
using Descriptor = Intrinsic::IITDescriptor;

Intrinsic::ID lookup(StringRef name) {
    if (!name.starts_with("llvm.")) return Intrinsic::not_intrinsic;
    return Intrinsic::lookupIntrinsicID(name);
}

Intrinsic::ID requireIntrinsic(StringRef name) {
    auto id = lookup(name);
    if (id == Intrinsic::not_intrinsic)
        throw std::invalid_argument("Unknown LLVM intrinsic: " + name.str());
    return id;
}

void require(bool condition, const char *message) {
    if (!condition) throw std::invalid_argument(message);
}

// getType decodes trusted descriptors assuming the client supplied valid
// overload operands. Check that precondition before any LLVM cast/assertion.
class IntrinsicTypes {
    LLVMContext &context;
    ArrayRef<Type *> overloads;
    ArrayRef<Descriptor> table;
    unsigned used = 0;

    Type *argument(unsigned index) {
        require(index < overloads.size(), "Missing intrinsic overload type");
        used = std::max(used, index + 1);
        return overloads[index];
    }

    static Type *narrowElement(Type *element, unsigned divisions) {
        auto &context = element->getContext();
        if (auto *integer = dyn_cast<IntegerType>(element)) {
            unsigned factor = 1u << divisions;
            require(integer->getBitWidth() % factor == 0, "Cannot narrow intrinsic integer type");
            return IntegerType::get(context, integer->getBitWidth() / factor);
        }
        if (element->isDoubleTy()) return divisions == 1 ? Type::getFloatTy(context) : Type::getHalfTy(context);
        if (element->isFloatTy() && divisions == 1) return Type::getHalfTy(context);
        throw std::invalid_argument("Cannot narrow intrinsic vector element type");
    }

    Type *decode() {
        auto d = table.front();
        table = table.drop_front();
        switch (d.Kind) {
        case Descriptor::Void: case Descriptor::VarArg: return Type::getVoidTy(context);
        case Descriptor::MMX: return FixedVectorType::get(Type::getInt64Ty(context), 1);
        case Descriptor::AMX: return Type::getX86_AMXTy(context);
        case Descriptor::Token: return Type::getTokenTy(context);
        case Descriptor::Metadata: return Type::getMetadataTy(context);
        case Descriptor::Half: return Type::getHalfTy(context);
        case Descriptor::BFloat: return Type::getBFloatTy(context);
        case Descriptor::Float: return Type::getFloatTy(context);
        case Descriptor::Double: return Type::getDoubleTy(context);
        case Descriptor::Quad: return Type::getFP128Ty(context);
        case Descriptor::PPCQuad: return Type::getPPC_FP128Ty(context);
        case Descriptor::AArch64Svcount: return TargetExtType::get(context, "aarch64.svcount");
        case Descriptor::Integer: return IntegerType::get(context, d.Integer_Width);
        case Descriptor::Pointer: return PointerType::get(context, d.Pointer_AddressSpace);
        case Descriptor::Vector: {
            auto *element = decode();
            require(VectorType::isValidElementType(element), "Invalid intrinsic vector element type");
            return VectorType::get(element, d.Vector_Width);
        }
        case Descriptor::Struct: {
            SmallVector<Type *, 8> elements;
            for (unsigned i = 0; i < d.Struct_NumElements; ++i) {
                auto *element = decode();
                require(StructType::isValidElementType(element), "Invalid intrinsic struct element type");
                elements.push_back(element);
            }
            return StructType::get(context, elements);
        }
        case Descriptor::Argument: {
            auto *type = argument(d.getArgumentNumber());
            switch (d.getArgumentKind()) {
            case Descriptor::AK_Any: case Descriptor::AK_MatchType: return type;
            case Descriptor::AK_AnyInteger:
                require(type->isIntOrIntVectorTy(), "Intrinsic overload expects an integer or integer vector");
                return type;
            case Descriptor::AK_AnyFloat:
                require(type->isFPOrFPVectorTy(), "Intrinsic overload expects a floating-point type");
                return type;
            case Descriptor::AK_AnyVector:
                require(type->isVectorTy(), "Intrinsic overload expects a vector");
                return type;
            case Descriptor::AK_AnyPointer:
                require(type->isPointerTy(), "Intrinsic overload expects a pointer");
                return type;
            }
            break;
        }
        case Descriptor::ExtendArgument: {
            auto *type = argument(d.getArgumentNumber());
            auto *element = dyn_cast<IntegerType>(type->getScalarType());
            require(element && element->getBitWidth() <= IntegerType::MAX_INT_BITS / 2,
                    "Cannot widen intrinsic integer type");
            auto *wider = IntegerType::get(context, element->getBitWidth() * 2);
            if (auto *vector = dyn_cast<VectorType>(type))
                return VectorType::get(wider, vector->getElementCount());
            return wider;
        }
        case Descriptor::TruncArgument: {
            auto *type = argument(d.getArgumentNumber());
            if (auto *vector = dyn_cast<VectorType>(type))
                return VectorType::get(narrowElement(vector->getElementType(), 1), vector->getElementCount());
            require(type->isIntegerTy(), "Cannot narrow intrinsic type");
            return narrowElement(type, 1);
        }
        case Descriptor::OneNthEltsVecArgument: {
            auto *vector = dyn_cast<VectorType>(argument(d.getRefArgNumber()));
            auto divisor = d.getVectorDivisor();
            require(vector && vector->getElementCount().isKnownMultipleOf(divisor),
                    "Cannot divide the intrinsic vector element count");
            return VectorType::getOneNthElementsVectorType(vector, divisor);
        }
        case Descriptor::SameVecWidthArgument: {
            auto *element = decode();
            if (auto *vector = dyn_cast<VectorType>(argument(d.getArgumentNumber()))) {
                require(VectorType::isValidElementType(element), "Invalid intrinsic vector element type");
                return VectorType::get(element, vector->getElementCount());
            }
            return element;
        }
        case Descriptor::VecOfAnyPtrsToElt: {
            auto *vector = dyn_cast<VectorType>(argument(d.getOverloadArgNumber()));
            auto *reference = dyn_cast<VectorType>(argument(d.getRefArgNumber()));
            require(vector && reference && vector->getElementType()->isPointerTy() &&
                    vector->getElementCount() == reference->getElementCount(),
                    "Intrinsic requires a matching vector of pointers");
            return vector;
        }
        case Descriptor::VecElementArgument: {
            auto *vector = dyn_cast<VectorType>(argument(d.getArgumentNumber()));
            require(vector != nullptr, "Intrinsic overload expects a vector");
            return vector->getElementType();
        }
        case Descriptor::Subdivide2Argument: case Descriptor::Subdivide4Argument: {
            auto *vector = dyn_cast<VectorType>(argument(d.getArgumentNumber()));
            unsigned divisions = d.Kind == Descriptor::Subdivide2Argument ? 1 : 2;
            unsigned factor = 1u << divisions;
            require(vector && vector->getElementCount().getKnownMinValue() <=
                    std::numeric_limits<unsigned>::max() / factor, "Cannot subdivide intrinsic vector type");
            return VectorType::get(narrowElement(vector->getElementType(), divisions),
                                   vector->getElementCount() * factor);
        }
        case Descriptor::VecOfBitcastsToInt: {
            auto *vector = dyn_cast<VectorType>(argument(d.getArgumentNumber()));
            require(vector != nullptr, "Intrinsic overload expects a vector");
            auto bits = vector->getElementType()->getPrimitiveSizeInBits();
            require(!bits.isScalable() && bits.getFixedValue() > 0 &&
                    bits.getFixedValue() <= IntegerType::MAX_INT_BITS, "Cannot reinterpret intrinsic vector type");
            return VectorType::getInteger(vector);
        }
        }
        throw std::logic_error("Unrecognized LLVM intrinsic signature descriptor");
    }

public:
    IntrinsicTypes(LLVMContext &context, ArrayRef<Type *> overloads, ArrayRef<Descriptor> table)
        : context(context), overloads(overloads), table(table) {}

    FunctionType *functionType() {
        auto *result = decode();
        require(FunctionType::isValidReturnType(result), "Invalid intrinsic return type");
        SmallVector<Type *, 8> parameters;
        bool varArg = false;
        while (!table.empty()) {
            if (table.front().Kind == Descriptor::VarArg) {
                varArg = true;
                break;
            }
            auto *parameter = decode();
            require(FunctionType::isValidArgumentType(parameter), "Invalid intrinsic parameter type");
            parameters.push_back(parameter);
        }
        require(used == overloads.size(), "Unexpected intrinsic overload type count");
        return FunctionType::get(result, parameters, varArg);
    }
};

SmallVector<Type *, 4> overloadTypes(JNIEnv *env, LLVMContext &owner, jlongArray ids) {
    SmallVector<Type *, 4> types;
    for (auto id : longArray(env, ids)) {
        auto &ty = type(id);
        require(&owner == &ty.getContext(), "LLVM type belongs to another context");
        require(!ty.isVoidTy() && !ty.isLabelTy() && !ty.isTokenTy() && !ty.isMetadataTy(),
                "Invalid intrinsic overload type");
        types.push_back(&ty);
    }
    return types;
}

FunctionType *intrinsicType(LLVMContext &context, Intrinsic::ID id, ArrayRef<Type *> types) {
    SmallVector<Descriptor, 8> descriptors;
    Intrinsic::getIntrinsicInfoTableEntries(id, descriptors);
    return IntrinsicTypes(context, types, descriptors).functionType();
}

Function *declaration(Module &owner, Intrinsic::ID id, ArrayRef<Type *> types,
                      FunctionType *signature, StringRef requested = {}) {
    auto name = Intrinsic::getName(id, types, &owner, signature);
    require(requested.empty() || requested == Intrinsic::getBaseName(id) || requested == name,
            "Intrinsic name does not match its overload types");
    if (auto *symbol = owner.getNamedValue(name)) {
        auto *function = dyn_cast<Function>(symbol);
        require(function && function->getFunctionType() == signature && function->isDeclaration(),
                "A conflicting symbol already uses the intrinsic name");
    }
    return Intrinsic::getOrInsertDeclaration(&owner, id, types);
}

void preflight(IRBuilder<> &builder, Intrinsic::ID id, ArrayRef<Type *> types = {}) {
    auto &owner = *builder.GetInsertBlock()->getModule();
    declaration(owner, id, types, intrinsicType(owner.getContext(), id, types));
}

IRBuilder<> &at(jlong id, bool terminator = false) {
    auto &result = builder(id);
    checkBuilderInsertion(result, terminator);
    return result;
}

Value *operand(IRBuilder<> &ir, jlong id) {
    auto &result = value(id);
    checkBuilderOperand(ir, result);
    return &result;
}

SmallVector<Value *, 8> operands(JNIEnv *env, IRBuilder<> &ir, jlongArray ids) {
    SmallVector<Value *, 8> result;
    for (auto id : longArray(env, ids)) result.push_back(operand(ir, id));
    return result;
}

Type *builderType(IRBuilder<> &ir, jlong id) {
    auto &ty = type(id);
    require(&ty.getContext() == &ir.getContext(), "LLVM type belongs to another context");
    return &ty;
}

Value *pointer(IRBuilder<> &ir, jlong id) {
    auto *result = operand(ir, id);
    require(result->getType()->isPointerTy(), "Expected a pointer operand");
    return result;
}

Value *length(IRBuilder<> &ir, jlong id) {
    auto *result = operand(ir, id);
    require(result->getType()->isIntegerTy(), "Expected an integer length");
    return result;
}

MaybeAlign alignment(jint value) {
    require(value >= 0 && (!value || isPowerOf2_32(static_cast<unsigned>(value))),
            "Alignment must be zero or a power of two");
    return MaybeAlign(static_cast<unsigned>(value));
}

void checkAtomicMemory(Value *size, jint elementSize, MaybeAlign a) {
    require(elementSize > 0 && isPowerOf2_32(static_cast<unsigned>(elementSize)),
            "Atomic memory element size must be a positive power of two");
    require(a && a->value() >= static_cast<unsigned>(elementSize),
            "Atomic memory alignment must cover one element");
    if (auto *constant = dyn_cast<ConstantInt>(size))
        require(constant->getValue().countTrailingZeros() >= Log2_32(elementSize),
                "Atomic memory length must be a multiple of its element size");
}

jboolean JNICALL isIntrinsic(JNIEnv *env, jclass, jstring name) {
    return guarded(env, [&]() -> jboolean { return lookup(utf8(env, name)) != Intrinsic::not_intrinsic; });
}

jboolean JNICALL isOverloaded(JNIEnv *env, jclass, jstring name) {
    return guarded(env, [&]() -> jboolean { return Intrinsic::isOverloaded(requireIntrinsic(utf8(env, name))); });
}

jlong JNICALL declareIntrinsic(JNIEnv *env, jclass, jlong id, jstring name, jlongArray ids) {
    return guarded(env, [&]() -> jlong {
        auto &owner = module(id);
        auto requested = utf8(env, name);
        auto intrinsic = requireIntrinsic(requested);
        auto types = overloadTypes(env, owner.getContext(), ids);
        return rememberValue(declaration(owner, intrinsic, types,
                                         intrinsicType(owner.getContext(), intrinsic, types), requested));
    });
}

jlong JNICALL callIntrinsic(JNIEnv *env, jclass, jlong id, jstring intrinsic,
                            jlongArray types, jlongArray args, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto arguments = operands(env, ir, args);
        auto label = utf8(env, name);
        auto requested = utf8(env, intrinsic);
        auto intrinsicId = requireIntrinsic(requested);
        auto overloads = overloadTypes(env, ir.getContext(), types);
        auto *signature = intrinsicType(ir.getContext(), intrinsicId, overloads);
        auto attrs = Intrinsic::getAttributes(ir.getContext(), intrinsicId, signature);
        require(arguments.size() >= signature->getNumParams() &&
                (signature->isVarArg() || arguments.size() == signature->getNumParams()),
                "Wrong number of intrinsic arguments");
        for (unsigned i = 0; i < arguments.size(); ++i) {
            auto *argument = arguments[i];
            if (i < signature->getNumParams()) {
                require(argument->getType() == signature->getParamType(i), "Wrong intrinsic argument type");
                if (attrs.hasParamAttr(i, Attribute::ImmArg))
                    require(isa<ConstantInt>(argument) || isa<ConstantFP>(argument),
                            "The intrinsic argument must be an immediate constant");
            } else {
                require(argument->getType()->isFirstClassType(), "Invalid intrinsic variable argument");
            }
        }
        require(label.empty() || !signature->getReturnType()->isVoidTy(), "A void intrinsic call cannot have a name");
        auto *function = declaration(*ir.GetInsertBlock()->getModule(), intrinsicId, overloads, signature, requested);
        return rememberValue(ir.CreateCall(function, arguments, label));
    });
}

jlong JNICALL memoryTransfer(JNIEnv *env, jclass, jlong id, jint operation, jlong destinationId, jint da,
                            jlong sourceId, jint sa, jlong sizeId, jboolean isVolatile, jint elementSize) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *dst = pointer(ir, destinationId);
        auto *src = pointer(ir, sourceId);
        auto *size = length(ir, sizeId);
        auto dstAlign = alignment(da);
        auto srcAlign = alignment(sa);
        Type *types[] = {dst->getType(), src->getType(), size->getType()};
        switch (operation) {
        case 0:
            preflight(ir, Intrinsic::memcpy, types);
            return rememberValue(ir.CreateMemCpy(dst, dstAlign, src, srcAlign, size, isVolatile));
        case 1:
            preflight(ir, Intrinsic::memmove, types);
            return rememberValue(ir.CreateMemMove(dst, dstAlign, src, srcAlign, size, isVolatile));
        case 2:
            require(isa<ConstantInt>(size), "Inline memcpy length must be constant");
            preflight(ir, Intrinsic::memcpy_inline, types);
            return rememberValue(ir.CreateMemCpyInline(dst, dstAlign, src, srcAlign, size, isVolatile));
        case 3: case 4:
            checkAtomicMemory(size, elementSize, dstAlign);
            checkAtomicMemory(size, elementSize, srcAlign);
            if (operation == 3) {
                preflight(ir, Intrinsic::memcpy_element_unordered_atomic, types);
                return rememberValue(ir.CreateElementUnorderedAtomicMemCpy(dst, *dstAlign, src, *srcAlign,
                                                                          size, elementSize));
            }
            preflight(ir, Intrinsic::memmove_element_unordered_atomic, types);
            return rememberValue(ir.CreateElementUnorderedAtomicMemMove(dst, *dstAlign, src, *srcAlign,
                                                                       size, elementSize));
        default: throw std::invalid_argument("Invalid memory transfer intrinsic operation");
        }
    });
}

jlong JNICALL memorySet(JNIEnv *env, jclass, jlong id, jint operation, jlong destinationId, jint a,
                       jlong valueId, jlong sizeId, jboolean isVolatile, jint elementSize) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *dst = pointer(ir, destinationId);
        auto *byte = operand(ir, valueId);
        require(byte->getType()->isIntegerTy(8), "Memset requires an i8 byte value");
        auto *size = length(ir, sizeId);
        auto align = alignment(a);
        Type *types[] = {dst->getType(), size->getType()};
        switch (operation) {
        case 0:
            preflight(ir, Intrinsic::memset, types);
            return rememberValue(ir.CreateMemSet(dst, byte, size, align, isVolatile));
        case 1:
            require(isa<ConstantInt>(size), "Inline memset length must be constant");
            preflight(ir, Intrinsic::memset_inline, types);
            return rememberValue(ir.CreateMemSetInline(dst, align, byte, size, isVolatile));
        case 2:
            checkAtomicMemory(size, elementSize, align);
            preflight(ir, Intrinsic::memset_element_unordered_atomic, types);
            return rememberValue(ir.CreateElementUnorderedAtomicMemSet(dst, byte, size, *align, elementSize));
        default: throw std::invalid_argument("Invalid memory set intrinsic operation");
        }
    });
}

jlong JNICALL lifetime(JNIEnv *env, jclass, jlong id, jint operation, jlong pointerId, jlong sizeId) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *ptr = pointer(ir, pointerId);
        ConstantInt *size = nullptr;
        if (sizeId) {
            size = dyn_cast<ConstantInt>(operand(ir, sizeId));
            require(size && size->getType()->isIntegerTy(64), "Expected an i64 size constant");
        }
        switch (operation) {
        case 0:
        case 1: {
            // Match LLVM's upgrade of old lifetime markers. The intrinsic now
            // operates on the allocation rather than carrying a separate size.
            auto *allocation = ptr->stripPointerCasts();
            require(isa<AllocaInst, PoisonValue>(allocation), "LLVM lifetime markers expect an alloca or poison");
            bool start = operation == 0;
            preflight(ir, start ? Intrinsic::lifetime_start : Intrinsic::lifetime_end, {allocation->getType()});
            return rememberValue(start ? ir.CreateLifetimeStart(allocation) : ir.CreateLifetimeEnd(allocation));
        }
        case 2:
            preflight(ir, Intrinsic::invariant_start, {ptr->getType()});
            return rememberValue(ir.CreateInvariantStart(ptr, size));
        default: throw std::invalid_argument("Invalid LLVM lifetime intrinsic operation");
        }
    });
}

jlong JNICALL stackSave(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto label = utf8(env, name);
        preflight(ir, Intrinsic::stacksave, {ir.GetInsertBlock()->getDataLayout().getAllocaPtrType(ir.getContext())});
        return rememberValue(ir.CreateStackSave(label));
    });
}

jlong JNICALL stackRestore(JNIEnv *env, jclass, jlong id, jlong pointerId) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *ptr = pointer(ir, pointerId);
        preflight(ir, Intrinsic::stackrestore, {ptr->getType()});
        return rememberValue(ir.CreateStackRestore(ptr));
    });
}

jlong JNICALL maskedMemory(JNIEnv *env, jclass, jlong id, jint operation, jlong typeId, jlong dataId,
                          jlong pointerId, jint a, jlong maskId, jlong passThroughId, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        bool load = operation == 0 || operation == 2 || operation == 4;
        bool scatterGather = operation == 2 || operation == 3;
        auto *data = dataId ? operand(ir, dataId) : nullptr;
        require(load || data, "Masked store requires a vector value");
        auto *dataType = load ? builderType(ir, typeId) : data->getType();
        auto *vectorType = dyn_cast<VectorType>(dataType);
        require(vectorType != nullptr, "Masked memory operation requires a vector type");
        auto *ptr = operand(ir, pointerId);
        auto *ptrType = ptr->getType();
        if (scatterGather) {
            auto *pointerVector = dyn_cast<VectorType>(ptrType);
            require(pointerVector && pointerVector->getElementType()->isPointerTy() &&
                    pointerVector->getElementCount() == vectorType->getElementCount(),
                    "Expected a matching vector of pointers");
        } else {
            require(ptrType->isPointerTy(), "Expected a pointer operand");
            if (operation >= 4)
                require(ptrType->getPointerAddressSpace() == 0,
                        "Masked expand load and compress store require a default-address-space pointer");
        }
        auto *maskType = VectorType::get(ir.getInt1Ty(), vectorType->getElementCount());
        auto *mask = maskId ? operand(ir, maskId) : Constant::getAllOnesValue(maskType);
        require(mask->getType() == maskType, "Expected an i1 vector mask with matching lanes");
        auto *passThrough = passThroughId ? operand(ir, passThroughId) : nullptr;
        require(!passThrough || passThrough->getType() == vectorType, "Incompatible masked load passthrough type");
        auto align = alignment(a);
        require(operation >= 4 || align, "Masked load/store or gather/scatter requires explicit alignment");
        auto label = utf8(env, name);
        switch (operation) {
        case 0:
            preflight(ir, Intrinsic::masked_load, {vectorType, ptrType});
            return rememberValue(ir.CreateMaskedLoad(vectorType, ptr, *align, mask, passThrough, label));
        case 1:
            preflight(ir, Intrinsic::masked_store, {vectorType, ptrType});
            return rememberValue(ir.CreateMaskedStore(data, ptr, *align, mask));
        case 2:
            preflight(ir, Intrinsic::masked_gather, {vectorType, ptrType});
            return rememberValue(ir.CreateMaskedGather(vectorType, ptr, *align, mask, passThrough, label));
        case 3:
            preflight(ir, Intrinsic::masked_scatter, {vectorType, ptrType});
            return rememberValue(ir.CreateMaskedScatter(data, ptr, *align, mask));
        case 4:
            preflight(ir, Intrinsic::masked_expandload, {vectorType});
            return rememberValue(ir.CreateMaskedExpandLoad(vectorType, ptr, align, mask, passThrough, label));
        case 5:
            preflight(ir, Intrinsic::masked_compressstore, {vectorType});
            return rememberValue(ir.CreateMaskedCompressStore(data, ptr, align, mask));
        default: throw std::invalid_argument("Invalid LLVM masked memory intrinsic operation");
        }
    });
}

jlong JNICALL vectorSplat(JNIEnv *env, jclass, jlong id, jint elements, jboolean scalable, jlong valueId, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *value = operand(ir, valueId);
        require(elements > 0 && VectorType::isValidElementType(value->getType()), "Invalid vector splat type");
        return rememberValue(ir.CreateVectorSplat(ElementCount::get(elements, scalable), value, utf8(env, name)));
    });
}

jlong JNICALL vectorSplice(JNIEnv *env, jclass, jlong id, jlong leftId, jlong rightId, jlong offset, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *left = operand(ir, leftId);
        auto *right = operand(ir, rightId);
        auto *vector = dyn_cast<VectorType>(left->getType());
        require(vector && vector == right->getType(), "Vector splice requires matching vector types");
        auto count = static_cast<int64_t>(vector->getElementCount().getKnownMinValue());
        require(offset >= -count && offset < count, "Splice offset is outside the vector");
        auto label = utf8(env, name);
        if (isa<ScalableVectorType>(vector)) {
            preflight(ir, offset >= 0 ? Intrinsic::vector_splice_left : Intrinsic::vector_splice_right, {vector});
        }
        return rememberValue(ir.CreateVectorSplice(left, right, offset, label));
    });
}

jlong JNICALL noAliasScopeDeclaration(JNIEnv *env, jclass, jlong id, jlong metadataId) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *node = dyn_cast<MDNode>(&metadataForContext(ir.getContext(), metadataId));
        require(node != nullptr, "A noalias scope declaration requires a metadata node");
        preflight(ir, Intrinsic::experimental_noalias_scope_decl);
        return rememberValue(ir.CreateNoAliasScopeDeclaration(node));
    });
}

jlong JNICALL gcStatepoint(JNIEnv *env, jclass, jlong id, jlong statepointId, jint patchBytes,
                          jlong typeId, jlong calleeId, jlongArray args, jlongArray deopt,
                          jlongArray live, jlong normalId, jlong unwindId, jstring name) {
    return guarded(env, [&]() -> jlong {
        bool invoke = normalId || unwindId;
        auto &ir = at(id, invoke);
        require(patchBytes >= 0, "Statepoint patch size must be nonnegative");
        auto *callee = pointer(ir, calleeId);
        auto arguments = operands(env, ir, args);
        auto *signature = checkCallSignature(ir, typeId, callee, arguments);
        auto deoptValues = operands(env, ir, deopt);
        auto liveValues = operands(env, ir, live);
        for (auto *val : liveValues)
            require(val->getType()->isPtrOrPtrVectorTy(), "Statepoint GC-live operands must be pointers");
        auto label = utf8(env, name);
        std::optional<ArrayRef<Value *>> deoptArgs;
        if (!deoptValues.empty()) deoptArgs = deoptValues;
        auto target = FunctionCallee(signature, callee);
        if (!invoke) {
            preflight(ir, Intrinsic::experimental_gc_statepoint, {callee->getType()});
            return rememberValue(ir.CreateGCStatepointCall(statepointId, patchBytes, target, arguments,
                                                           deoptArgs, liveValues, label));
        }
        auto &normal = asValue<BasicBlock>(normalId);
        auto &unwind = asValue<BasicBlock>(unwindId);
        auto *parent = ir.GetInsertBlock()->getParent();
        require(normal.getParent() == parent && unwind.getParent() == parent,
                "A statepoint destination belongs to another function");
        preflight(ir, Intrinsic::experimental_gc_statepoint, {callee->getType()});
        return rememberValue(ir.CreateGCStatepointInvoke(statepointId, patchBytes, target, &normal, &unwind,
                                                         arguments, deoptArgs, liveValues, label));
    });
}

jlong JNICALL gcResult(JNIEnv *env, jclass, jlong id, jlong statepointId, jlong typeId, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *statepoint = dyn_cast<GCStatepointInst>(operand(ir, statepointId));
        auto *result = builderType(ir, typeId);
        auto *signature = statepoint && statepoint->arg_size() > GCStatepointInst::CalledFunctionPos
            ? dyn_cast_or_null<FunctionType>(statepoint->getParamElementType(GCStatepointInst::CalledFunctionPos))
            : nullptr;
        require(signature && !result->isVoidTy() && signature->getReturnType() == result,
                "Statepoint result type must match the callee return type");
        auto label = utf8(env, name);
        preflight(ir, Intrinsic::experimental_gc_result, {result});
        return rememberValue(ir.CreateGCResult(statepoint, result, label));
    });
}

jlong JNICALL gcRelocate(JNIEnv *env, jclass, jlong id, jlong statepointId, jint base, jint derived,
                        jlong typeId, jstring name) {
    return guarded(env, [&]() -> jlong {
        auto &ir = at(id);
        auto *statepoint = dyn_cast<GCStatepointInst>(operand(ir, statepointId));
        auto *result = builderType(ir, typeId);
        require(statepoint && result->isPtrOrPtrVectorTy(), "Expected a statepoint and pointer result type");
        auto count = std::distance(statepoint->gc_live_begin(), statepoint->gc_live_end());
        require(base >= 0 && derived >= 0 && base < count && derived < count,
                "Statepoint GC relocation indices are outside the GC-live list");
        require(result == std::next(statepoint->gc_live_begin(), derived)->get()->getType(),
                "Statepoint relocation result type must match the derived pointer type");
        auto label = utf8(env, name);
        preflight(ir, Intrinsic::experimental_gc_relocate, {result});
        return rememberValue(ir.CreateGCRelocate(statepoint, base, derived, result, label));
    });
}

void JNICALL setGC(JNIEnv *env, jclass, jlong id, jstring name) {
    guarded(env, [&] {
        auto &function = asValue<Function>(id);
        if (name) function.setGC(utf8(env, name)); else function.clearGC();
    });
}

jstring JNICALL getGC(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jstring {
        auto &function = asValue<Function>(id);
        return function.hasGC() ? toJavaString(env, function.getGC()) : nullptr;
    });
}

} // namespace

bool registerIntrinsics(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("isIntrinsic", "(Ljava/lang/String;)Z", isIntrinsic),
        IR_JNI_METHOD("isOverloaded", "(Ljava/lang/String;)Z", isOverloaded),
        IR_JNI_METHOD("declare", "(JLjava/lang/String;[J)J", declareIntrinsic),
        IR_JNI_METHOD("call", "(JLjava/lang/String;[J[JLjava/lang/String;)J", callIntrinsic),
        IR_JNI_METHOD("memoryTransfer", "(JIJIJIJZI)J", memoryTransfer),
        IR_JNI_METHOD("memorySet", "(JIJIJJZI)J", memorySet),
        IR_JNI_METHOD("lifetime", "(JIJJ)J", lifetime),
        IR_JNI_METHOD("stackSave", "(JLjava/lang/String;)J", stackSave),
        IR_JNI_METHOD("stackRestore", "(JJ)J", stackRestore),
        IR_JNI_METHOD("maskedMemory", "(JIJJJIJJLjava/lang/String;)J", maskedMemory),
        IR_JNI_METHOD("vectorSplat", "(JIZJLjava/lang/String;)J", vectorSplat),
        IR_JNI_METHOD("vectorSplice", "(JJJJLjava/lang/String;)J", vectorSplice),
        IR_JNI_METHOD("noAliasScopeDeclaration", "(JJ)J", noAliasScopeDeclaration),
        IR_JNI_METHOD("gcStatepoint", "(JJIJJ[J[J[JJJLjava/lang/String;)J", gcStatepoint),
        IR_JNI_METHOD("gcResult", "(JJJLjava/lang/String;)J", gcResult),
        IR_JNI_METHOD("gcRelocate", "(JJIIJLjava/lang/String;)J", gcRelocate),
        IR_JNI_METHOD("setGC", "(JLjava/lang/String;)V", setGC),
        IR_JNI_METHOD("getGC", "(J)Ljava/lang/String;", getGC),
    };
    return registerMethods(env, "gd/script/justclang/llvm/IntrinsicNative", methods, std::size(methods));
}
} // namespace justclang::ir
