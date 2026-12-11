// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/IR/GlobalAlias.h>
#include <llvm/IR/GlobalIFunc.h>
#include <llvm/IR/InlineAsm.h>
#include <llvm/ADT/APFloat.h>
#include <llvm/ADT/APInt.h>
#include <llvm/ADT/SmallPtrSet.h>
#include <llvm/ADT/SmallString.h>
#include <llvm/ADT/SmallVector.h>
#include <llvm/IR/Argument.h>
#include <llvm/IR/BasicBlock.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/DerivedTypes.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/GlobalVariable.h>
#include <llvm/IR/Instruction.h>
#include <llvm/IR/Instructions.h>
#include <llvm/IR/LLVMContext.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/ValueHandle.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/raw_ostream.h>
#include <cstdint>
#include <limits>
#include <unordered_map>
#include <utility>

namespace justclang::ir {
namespace {

using llvm::BasicBlock;
using llvm::Function;
using llvm::Instruction;
using llvm::LLVMContext;
using llvm::Module;
using llvm::Type;
using llvm::Value;

struct ModuleEntry {
    jlong owner;
    std::unique_ptr<Module> module;
};

struct TypeEntry {
    jlong owner;
    Type *type;
};

struct ValueEntry {
    jlong owner;
    const Value *identity;
    llvm::WeakVH reference;
};

struct BuilderEntry {
    jlong owner;
    std::unique_ptr<llvm::IRBuilder<>> builder;
    llvm::WeakVH block;
    llvm::WeakVH before;
    bool atEnd = true;
};

struct DeleteValue {
    void operator()(Value *value) const { value->deleteValue(); }
};

struct DetachedEntry {
    jlong owner;
    const Module *originalModule;
    const Function *originalFunction;
    std::unique_ptr<Value, DeleteValue> value;

    void dropReferences() {
        if (auto *block = llvm::dyn_cast<BasicBlock>(value.get()))
            block->dropAllReferences();
        else
            llvm::cast<Instruction>(value.get())->dropAllReferences();
    }
};

struct Handles {
    jlong next = 1;
    std::unordered_map<jlong, std::unique_ptr<LLVMContext>> contexts;
    std::unordered_map<const LLVMContext *, jlong> contextIds;
    std::unordered_map<jlong, ModuleEntry> modules;
    std::unordered_map<jlong, BuilderEntry> builders;
    std::unordered_map<jlong, TypeEntry> types;
    std::unordered_map<const Type *, jlong> typeIds;
    std::unordered_map<jlong, ValueEntry> values;
    std::unordered_map<const Value *, jlong> valueIds;
    std::unordered_map<const Value *, DetachedEntry> detached;

    jlong allocateId() {
        if (next == std::numeric_limits<jlong>::max())
            throw std::overflow_error("LLVM handle space exhausted");
        return next++;
    }

    ~Handles() {
        builders.clear();
        for (auto &entry : detached)
            entry.second.dropReferences();
        modules.clear();
        detached.clear();
        values.clear();
        contexts.clear();
    }
};

// All access is serialized by runIrGuarded.
Handles handles;

auto eraseValue(std::unordered_map<jlong, ValueEntry>::iterator entry) {
    auto reverse = handles.valueIds.find(entry->second.identity);
    if (reverse != handles.valueIds.end() && reverse->second == entry->first)
        handles.valueIds.erase(reverse);
    return handles.values.erase(entry);
}

template <typename Map>
auto &lookup(Map &map, jlong id, const char *name) {
    auto found = map.find(id);
    if (found == map.end())
        throw std::logic_error(std::string("Closed or invalid LLVM ") + name);
    return found->second;
}

jlong ownerOf(const LLVMContext &context) {
    auto found = handles.contextIds.find(&context);
    if (found == handles.contextIds.end())
        throw std::logic_error("LLVM object has no live context");
    return found->second;
}

template <typename Predicate>
void dropDetachedReferences(Predicate matches) {
    for (auto &entry : handles.detached) {
        if (matches(entry.second))
            entry.second.dropReferences();
    }
}

template <typename Predicate>
void eraseDetached(Predicate matches) {
    for (auto it = handles.detached.begin(); it != handles.detached.end();) {
        if (matches(it->second))
            it = handles.detached.erase(it);
        else
            ++it;
    }
}

const Function *functionOf(const Value &value) {
    if (auto *arg = llvm::dyn_cast<llvm::Argument>(&value))
        return arg->getParent();
    if (auto *block = llvm::dyn_cast<BasicBlock>(&value)) {
        if (block->getParent())
            return block->getParent();
    }
    if (auto *instruction = llvm::dyn_cast<Instruction>(&value)) {
        if (instruction->getParent() && instruction->getFunction())
            return instruction->getFunction();
    }
    auto found = handles.detached.find(&value);
    return found == handles.detached.end() ? nullptr : found->second.originalFunction;
}

const Module *moduleOf(const Value &value) {
    if (auto *global = llvm::dyn_cast<llvm::GlobalValue>(&value))
        return global->getParent();
    auto found = handles.detached.find(&value);
    if (found != handles.detached.end())
        return found->second.originalModule;
    auto *parent = functionOf(value);
    return parent ? parent->getParent() : nullptr;
}

void checkSameContext(const LLVMContext &expected, const LLVMContext &actual) {
    if (&expected != &actual)
        throw std::invalid_argument("LLVM objects belong to different contexts");
}

void checkConstantModule(const llvm::Constant &constant, const Module &target) {
    llvm::SmallVector<const llvm::Constant *, 8> work{&constant};
    llvm::SmallPtrSet<const llvm::Constant *, 8> visited;
    while (!work.empty()) {
        auto *current = work.pop_back_val();
        if (!visited.insert(current).second)
            continue;
        if (auto *global = llvm::dyn_cast<llvm::GlobalValue>(current)) {
            if (global->getParent() != &target)
                throw std::invalid_argument("LLVM constant references another module");
            continue;
        }
        if (auto *address = llvm::dyn_cast<llvm::BlockAddress>(current)) {
            if (address->getFunction()->getParent() != &target)
                throw std::invalid_argument("LLVM block address references another module");
            continue;
        }
        for (const auto &argument : current->operands())
            if (auto *child = llvm::dyn_cast<llvm::Constant>(argument.get()))
                work.push_back(child);
    }
}

void rememberDetached(Value &value, const Module *module, const Function *function) {
    const auto owner = ownerOf(value.getContext());
    handles.detached.emplace(&value, DetachedEntry{owner, module, function,
                                                  std::unique_ptr<Value, DeleteValue>(&value)});
}

void checkBlockUses(BasicBlock &block) {
    auto check = [&block](const Value &value) {
        for (const auto *user : value.users()) {
            auto *instruction = llvm::dyn_cast<Instruction>(user);
            if (!instruction || instruction->getParent() != &block)
                throw std::logic_error("LLVM basic block or one of its instructions still has external uses");
        }
    };
    check(block);
    for (const auto &instruction : block)
        check(instruction);
}

void closeContext(jlong id) {
    auto found = handles.contexts.find(id);
    if (found == handles.contexts.end())
        return;
    if (passPipelineUses(*found->second))
        throw std::logic_error("The LLVM context belongs to an active pass pipeline");
    auto belongs = [id](const auto &entry) { return entry.owner == id; };
    for (auto it = handles.builders.begin(); it != handles.builders.end();) {
        if (belongs(it->second))
            it = handles.builders.erase(it);
        else
            ++it;
    }
    dropDetachedReferences(belongs);
    for (auto it = handles.modules.begin(); it != handles.modules.end();) {
        if (belongs(it->second)) {
            eraseDebugBuilder(*it->second.module);
            it = handles.modules.erase(it);
        } else
            ++it;
    }
    eraseDetached(belongs);
    for (auto it = handles.values.begin(); it != handles.values.end();) {
        if (belongs(it->second))
            it = eraseValue(it);
        else
            ++it;
    }
    for (auto it = handles.types.begin(); it != handles.types.end();) {
        if (belongs(it->second)) {
            handles.typeIds.erase(it->second.type);
            it = handles.types.erase(it);
        } else {
            ++it;
        }
    }
    eraseMetadata(*found->second);
    handles.contextIds.erase(found->second.get());
    handles.contexts.erase(found);
}

llvm::GlobalValue::LinkageTypes linkage(jint kind) {
    if (kind < llvm::GlobalValue::ExternalLinkage || kind > llvm::GlobalValue::CommonLinkage)
        throw std::invalid_argument("Unknown LLVM linkage");
    return static_cast<llvm::GlobalValue::LinkageTypes>(kind);
}

std::vector<Type *> typesIn(JNIEnv *env, jlongArray ids, const LLVMContext &owner) {
    std::vector<Type *> result;
    for (auto id : longArray(env, ids)) {
        auto &entry = type(id);
        checkSameContext(owner, entry.getContext());
        result.push_back(&entry);
    }
    return result;
}

template <typename Range>
jlongArray valueRange(JNIEnv *env, Range &&range) {
    std::vector<jlong> ids;
    for (auto &entry : range)
        ids.push_back(rememberValue(&entry));
    return toJavaLongArray(env, ids);
}

template <typename Range>
jlongArray typeRange(JNIEnv *env, Range &&range) {
    std::vector<jlong> ids;
    for (auto *entry : range)
        ids.push_back(rememberType(entry));
    return toJavaLongArray(env, ids);
}

std::string print(const Value &value) {
    std::string text;
    llvm::raw_string_ostream stream(text);
    value.print(stream);
    return text;
}

std::string print(const Type &type) {
    std::string text;
    llvm::raw_string_ostream stream(text);
    type.print(stream);
    return text;
}

jint kindOfType(Type &type) {
    switch (type.getTypeID()) {
    case Type::VoidTyID: return 0;
    case Type::HalfTyID: return 1;
    case Type::BFloatTyID: return 2;
    case Type::FloatTyID: return 3;
    case Type::DoubleTyID: return 4;
    case Type::X86_FP80TyID: return 5;
    case Type::FP128TyID: return 6;
    case Type::PPC_FP128TyID: return 7;
    case Type::LabelTyID: return 8;
    case Type::MetadataTyID: return 9;
    case Type::TokenTyID: return 10;
    case Type::IntegerTyID: return 11;
    case Type::PointerTyID: return 12;
    case Type::FunctionTyID: return 13;
    case Type::StructTyID: return 14;
    case Type::ArrayTyID: return 15;
    case Type::FixedVectorTyID: return 16;
    case Type::ScalableVectorTyID: return 17;
    case Type::TargetExtTyID: return 19;
    default: return 18;
    }
}

jint kindOfValue(Value &value) {
    if (llvm::isa<llvm::ConstantInt>(value)) return 3;
    if (llvm::isa<llvm::ConstantFP>(value)) return 4;
    if (llvm::isa<Function>(value)) return 5;
    if (llvm::isa<llvm::GlobalVariable>(value)) return 6;
    if (llvm::isa<llvm::Argument>(value)) return 7;
    if (llvm::isa<BasicBlock>(value)) return 8;
    if (llvm::isa<llvm::AllocaInst>(value)) return 10;
    if (llvm::isa<llvm::LoadInst>(value)) return 11;
    if (llvm::isa<llvm::StoreInst>(value)) return 12;
    if (llvm::isa<llvm::PHINode>(value)) return 13;
    if (llvm::isa<llvm::CallInst>(value)) return 14;
    if (llvm::isa<llvm::ReturnInst>(value)) return 15;
    if (llvm::isa<llvm::BranchInst>(value)) return 16;
    if (llvm::isa<llvm::SwitchInst>(value)) return 17;
    if (llvm::isa<llvm::BinaryOperator>(value)) return 18;
    if (llvm::isa<llvm::GetElementPtrInst>(value)) return 19;
    if (llvm::isa<llvm::ICmpInst>(value)) return 20;
    if (llvm::isa<llvm::FCmpInst>(value)) return 21;
    if (llvm::isa<llvm::SelectInst>(value)) return 22;
    if (llvm::isa<llvm::AtomicRMWInst>(value)) return 23;
    if (llvm::isa<llvm::AtomicCmpXchgInst>(value)) return 24;
    if (llvm::isa<llvm::FenceInst>(value)) return 25;
    if (llvm::isa<llvm::InvokeInst>(value)) return 26;
    if (llvm::isa<llvm::LandingPadInst>(value)) return 27;
    if (llvm::isa<llvm::InlineAsm>(value)) return 28;
    if (llvm::isa<llvm::GlobalAlias>(value)) return 29;
    if (llvm::isa<llvm::GlobalIFunc>(value)) return 30;
    if (llvm::isa<llvm::ConstantExpr>(value)) return 31;
    if (llvm::isa<llvm::BlockAddress>(value)) return 32;
    if (llvm::isa<llvm::IndirectBrInst>(value)) return 33;
    if (llvm::isa<llvm::CallBrInst>(value)) return 34;
    if (llvm::isa<llvm::VAArgInst>(value)) return 35;
    if (llvm::isa<llvm::CatchSwitchInst>(value)) return 36;
    if (llvm::isa<llvm::CatchPadInst>(value)) return 37;
    if (llvm::isa<llvm::CleanupPadInst>(value)) return 38;
    if (llvm::isa<llvm::CatchReturnInst>(value)) return 39;
    if (llvm::isa<llvm::CleanupReturnInst>(value)) return 40;
    if (llvm::isa<llvm::MetadataAsValue>(value)) return 41;
    if (llvm::isa<Instruction>(value)) return 9;
    if (llvm::isa<llvm::Constant>(value)) return 2;
    if (llvm::isa<llvm::User>(value)) return 1;
    return 0;
}

llvm::Constant *initializer(jlong id, Type &type, const Module &module) {
    if (!id)
        return nullptr;
    auto &constant = asValue<llvm::Constant>(id);
    if (constant.getType() != &type)
        throw std::invalid_argument("LLVM global initializer has the wrong type");
    checkConstantModule(constant, module);
    return &constant;
}

jlong JNICALL contextCreate(JNIEnv *env, jclass) {
    return guarded(env, [&] {
        auto created = std::make_unique<LLVMContext>();
        auto id = handles.allocateId();
        auto *pointer = created.get();
        handles.contexts.emplace(id, std::move(created));
        try {
            handles.contextIds.emplace(pointer, id);
        } catch (...) {
            handles.contexts.erase(id);
            throw;
        }
        return id;
    });
}

void JNICALL contextDispose(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] { closeContext(id); });
}

jlong JNICALL moduleCreate(JNIEnv *env, jclass, jlong contextId, jstring name) {
    return guarded(env, [&] {
        return rememberModule(std::make_unique<Module>(utf8(env, name), context(contextId)));
    });
}

void JNICALL moduleDispose(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] { eraseModule(id); });
}

jstring JNICALL moduleName(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, module(id).getModuleIdentifier()); });
}

jlongArray JNICALL moduleFunctions(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return valueRange(env, module(id).functions()); });
}

jlongArray JNICALL moduleGlobals(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return valueRange(env, module(id).globals()); });
}

jlong JNICALL moduleFunction(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] { return rememberValue(module(id).getFunction(utf8(env, name))); });
}

jlong JNICALL moduleGlobal(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] { return rememberValue(module(id).getGlobalVariable(utf8(env, name), true)); });
}

jint JNICALL typeKind(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return kindOfType(type(id)); });
}

jstring JNICALL typePrint(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, print(type(id))); });
}

jlong JNICALL primitiveType(JNIEnv *env, jclass, jlong id, jint kind) {
    return guarded(env, [&] {
        auto &owner = context(id);
        Type *result = nullptr;
        switch (kind) {
        case 0: result = Type::getVoidTy(owner); break;
        case 1: result = Type::getHalfTy(owner); break;
        case 2: result = Type::getBFloatTy(owner); break;
        case 3: result = Type::getFloatTy(owner); break;
        case 4: result = Type::getDoubleTy(owner); break;
        case 5: result = Type::getX86_FP80Ty(owner); break;
        case 6: result = Type::getFP128Ty(owner); break;
        case 7: result = Type::getPPC_FP128Ty(owner); break;
        case 8: result = Type::getLabelTy(owner); break;
        case 9: result = Type::getMetadataTy(owner); break;
        case 10: result = Type::getTokenTy(owner); break;
        default: throw std::invalid_argument("Expected an LLVM primitive type kind");
        }
        return rememberType(result);
    });
}

jlong JNICALL intType(JNIEnv *env, jclass, jlong id, jint width) {
    return guarded(env, [&] {
        if (width <= 0 || static_cast<unsigned>(width) > llvm::IntegerType::MAX_INT_BITS)
            throw std::invalid_argument("LLVM integer width is out of range");
        return rememberType(llvm::IntegerType::get(context(id), static_cast<unsigned>(width)));
    });
}

jlong JNICALL pointerType(JNIEnv *env, jclass, jlong id, jint addressSpace) {
    return guarded(env, [&] {
        if (addressSpace < 0 || addressSpace >= (1 << 24))
            throw std::invalid_argument("LLVM address space is out of range");
        return rememberType(llvm::PointerType::get(context(id), static_cast<unsigned>(addressSpace)));
    });
}

jlong JNICALL functionType(JNIEnv *env, jclass, jlong returnId, jlongArray params, jboolean variadic) {
    return guarded(env, [&] {
        auto &result = type(returnId);
        if (!llvm::FunctionType::isValidReturnType(&result))
            throw std::invalid_argument("Invalid LLVM function result type");
        auto arguments = typesIn(env, params, result.getContext());
        for (auto *argument : arguments)
            if (!llvm::FunctionType::isValidArgumentType(argument))
                throw std::invalid_argument("Invalid LLVM function argument type");
        return rememberType(llvm::FunctionType::get(&result, arguments, variadic));
    });
}

void checkStructElements(const std::vector<Type *> &elements) {
    for (auto *element : elements)
        if (!llvm::StructType::isValidElementType(element))
            throw std::invalid_argument("Invalid LLVM struct element type");
}

jlong JNICALL structType(JNIEnv *env, jclass, jlong id, jlongArray ids, jboolean packed) {
    return guarded(env, [&] {
        auto &owner = context(id);
        auto elements = typesIn(env, ids, owner);
        checkStructElements(elements);
        return rememberType(llvm::StructType::get(owner, elements, packed));
    });
}

jlong JNICALL namedStruct(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] { return rememberType(llvm::StructType::create(context(id), utf8(env, name))); });
}

void JNICALL setStructBody(JNIEnv *env, jclass, jlong id, jlongArray ids, jboolean packed) {
    guarded(env, [&] {
        auto &structure = asType<llvm::StructType>(id);
        if (!structure.isOpaque())
            throw std::logic_error("LLVM struct already has a body");
        auto elements = typesIn(env, ids, structure.getContext());
        checkStructElements(elements);
        if (auto error = structure.setBodyOrError(elements, packed))
            throw std::invalid_argument(llvm::toString(std::move(error)));
    });
}

jlong JNICALL arrayType(JNIEnv *env, jclass, jlong id, jlong size) {
    return guarded(env, [&] {
        auto &element = type(id);
        if (size < 0 || !llvm::ArrayType::isValidElementType(&element))
            throw std::invalid_argument("Invalid LLVM array element or size");
        return rememberType(llvm::ArrayType::get(&element, static_cast<std::uint64_t>(size)));
    });
}

jlong JNICALL vectorType(JNIEnv *env, jclass, jlong id, jint size, jboolean scalable) {
    return guarded(env, [&] {
        auto &element = type(id);
        if (size <= 0 || !llvm::VectorType::isValidElementType(&element))
            throw std::invalid_argument("Invalid LLVM vector element or size");
        return rememberType(llvm::VectorType::get(&element, static_cast<unsigned>(size), scalable));
    });
}

jlong JNICALL typeSize(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jlong {
        auto &entry = type(id);
        if (auto *integer = llvm::dyn_cast<llvm::IntegerType>(&entry))
            return integer->getBitWidth();
        if (auto *pointer = llvm::dyn_cast<llvm::PointerType>(&entry))
            return pointer->getAddressSpace();
        if (auto *array = llvm::dyn_cast<llvm::ArrayType>(&entry)) {
            if (array->getNumElements() > static_cast<std::uint64_t>(std::numeric_limits<jlong>::max()))
                throw std::out_of_range("LLVM array size does not fit a Java long");
            return static_cast<jlong>(array->getNumElements());
        }
        if (auto *vector = llvm::dyn_cast<llvm::VectorType>(&entry))
            return vector->getElementCount().getKnownMinValue();
        throw std::invalid_argument("LLVM type has no integer size property");
    });
}

jlong JNICALL typeElement(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = type(id);
        if (auto *array = llvm::dyn_cast<llvm::ArrayType>(&entry))
            return rememberType(array->getElementType());
        if (auto *vector = llvm::dyn_cast<llvm::VectorType>(&entry))
            return rememberType(vector->getElementType());
        throw std::invalid_argument("LLVM type has no element type");
    });
}

jlongArray JNICALL typeParts(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = type(id);
        if (auto *function = llvm::dyn_cast<llvm::FunctionType>(&entry)) {
            std::vector<jlong> parts{rememberType(function->getReturnType())};
            for (auto *param : function->params())
                parts.push_back(rememberType(param));
            return toJavaLongArray(env, parts);
        }
        if (auto *structure = llvm::dyn_cast<llvm::StructType>(&entry))
            return typeRange(env, structure->elements());
        throw std::invalid_argument("LLVM type has no function or struct parts");
    });
}

jboolean JNICALL typeFlag(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean {
        auto &entry = type(id);
        if (auto *function = llvm::dyn_cast<llvm::FunctionType>(&entry))
            return function->isVarArg();
        if (auto *structure = llvm::dyn_cast<llvm::StructType>(&entry))
            return structure->isPacked();
        if (auto *vector = llvm::dyn_cast<llvm::VectorType>(&entry))
            return vector->getElementCount().isScalable();
        throw std::invalid_argument("LLVM type has no boolean type property");
    });
}

jstring JNICALL structName(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jstring {
        auto &entry = asType<llvm::StructType>(id);
        return entry.hasName() ? toJavaString(env, entry.getName().str()) : nullptr;
    });
}

jboolean JNICALL structOpaque(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asType<llvm::StructType>(id).isOpaque(); });
}

jint JNICALL valueKind(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return kindOfValue(value(id)); });
}

jlong JNICALL valueType(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberType(value(id).getType()); });
}

jstring JNICALL valueName(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, value(id).getName().str()); });
}

void JNICALL setValueName(JNIEnv *env, jclass, jlong id, jstring name) {
    guarded(env, [&] {
        auto &entry = value(id);
        auto converted = utf8(env, name);
        if ((entry.getType()->isVoidTy() || (llvm::isa<llvm::Constant>(entry) &&
             !llvm::isa<llvm::GlobalValue>(entry))) && !converted.empty())
            throw std::invalid_argument("This LLVM value cannot be named");
        entry.setName(converted);
    });
}

jstring JNICALL valuePrint(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, print(value(id))); });
}

jlongArray JNICALL valueUsers(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        for (auto *user : value(id).users())
            ids.push_back(rememberValue(user));
        return toJavaLongArray(env, ids);
    });
}

void JNICALL replaceAllUsesWith(JNIEnv *env, jclass, jlong oldId, jlong newId) {
    guarded(env, [&] {
        auto &oldValue = value(oldId);
        auto &newValue = value(newId);
        if (&oldValue == &newValue)
            return;
        if (oldValue.getType() != newValue.getType())
            throw std::invalid_argument("LLVM replacement value has the wrong type");
        if (llvm::isa<BasicBlock>(oldValue) && !llvm::isa<BasicBlock>(newValue))
            throw std::invalid_argument("An LLVM basic block can only be replaced by a basic block");
        requireCompatibleOperand(oldValue, newValue);
        for (auto *user : oldValue.users()) {
            if (user == &newValue)
                throw std::invalid_argument("LLVM replacement would use itself");
            if (llvm::isa<llvm::Constant>(user) && !llvm::isa<llvm::Constant>(newValue))
                throw std::invalid_argument("LLVM constant users require a constant replacement");
            requireCompatibleOperand(*user, newValue);
        }
        oldValue.replaceAllUsesWith(&newValue);
    });
}

jlongArray JNICALL userOperands(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        for (const auto &entry : asValue<llvm::User>(id).operands())
            ids.push_back(rememberValue(entry.get()));
        return toJavaLongArray(env, ids);
    });
}

jint JNICALL userNumOperands(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jint {
        auto count = asValue<llvm::User>(id).getNumOperands();
        if (count > static_cast<unsigned>(std::numeric_limits<jint>::max()))
            throw std::out_of_range("LLVM operand count does not fit a Java int");
        return static_cast<jint>(count);
    });
}

jlong JNICALL userOperand(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &user = asValue<llvm::User>(id);
        if (index < 0 || static_cast<unsigned>(index) >= user.getNumOperands())
            throw std::out_of_range("LLVM operand index is out of range");
        return rememberValue(user.getOperand(static_cast<unsigned>(index)));
    });
}

void JNICALL setOperand(JNIEnv *env, jclass, jlong ownerId, jint index, jlong valueId) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(ownerId);
        if (index < 0 || static_cast<unsigned>(index) >= instruction.getNumOperands())
            throw std::out_of_range("LLVM operand index is out of range");
        auto &replacement = value(valueId);
        auto *previous = instruction.getOperand(index);
        if (!previous || previous->getType() != replacement.getType())
            throw std::invalid_argument("LLVM operand has the wrong type");
        if (llvm::isa<BasicBlock>(previous) && !llvm::isa<BasicBlock>(replacement))
            throw std::invalid_argument("An LLVM basic block operand requires a basic block");
        if (&instruction == &replacement && !llvm::isa<llvm::PHINode>(instruction))
            throw std::invalid_argument("LLVM instruction cannot use itself");
        requireCompatibleOperand(instruction, replacement);
        instruction.setOperand(static_cast<unsigned>(index), &replacement);
    });
}

jlong JNICALL functionCreate(JNIEnv *env, jclass, jlong moduleId, jlong typeId, jint link, jstring name) {
    return guarded(env, [&] {
        auto &owner = module(moduleId);
        auto &signature = asType<llvm::FunctionType>(typeId);
        checkSameContext(owner.getContext(), signature.getContext());
        return rememberValue(Function::Create(&signature, linkage(link), utf8(env, name), owner));
    });
}

jlong JNICALL functionTypeOf(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberType(asValue<Function>(id).getFunctionType()); });
}

jlongArray JNICALL functionArguments(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return valueRange(env, asValue<Function>(id).args()); });
}

jlong JNICALL functionArgument(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        auto &function = asValue<Function>(id);
        if (index < 0 || static_cast<unsigned>(index) >= function.arg_size())
            throw std::out_of_range("LLVM function argument index is out of range");
        return rememberValue(function.getArg(static_cast<unsigned>(index)));
    });
}

jlongArray JNICALL functionBlocks(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return valueRange(env, asValue<Function>(id)); });
}

jboolean JNICALL functionDeclaration(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<Function>(id).isDeclaration(); });
}

jint JNICALL valueLinkage(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jint { return asValue<llvm::GlobalValue>(id).getLinkage(); });
}

void JNICALL setLinkage(JNIEnv *env, jclass, jlong id, jint kind) {
    guarded(env, [&] { asValue<llvm::GlobalValue>(id).setLinkage(linkage(kind)); });
}

jlong JNICALL blockCreate(JNIEnv *env, jclass, jlong contextId, jstring name, jlong parentId, jlong beforeId) {
    return guarded(env, [&] {
        auto &owner = context(contextId);
        auto *parent = parentId ? &asValue<Function>(parentId) : nullptr;
        auto *before = beforeId ? &asValue<BasicBlock>(beforeId) : nullptr;
        if (parent)
            checkSameContext(owner, parent->getContext());
        if (before && (!parent || before->getParent() != parent))
            throw std::invalid_argument("LLVM insertion block must have the specified parent function");
        auto *created = BasicBlock::Create(owner, utf8(env, name), parent, before);
        if (!parent)
            rememberDetached(*created, nullptr, nullptr);
        return rememberValue(created);
    });
}

jlong JNICALL blockParent(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<BasicBlock>(id).getParent()); });
}

void JNICALL blockInsertInto(JNIEnv *env, jclass, jlong id, jlong parentId, jlong beforeId) {
    guarded(env, [&] {
        auto &block = asValue<BasicBlock>(id);
        auto &parent = asValue<Function>(parentId);
        checkSameContext(block.getContext(), parent.getContext());
        if (block.getParent())
            throw std::logic_error("LLVM basic block is already attached");
        auto *before = beforeId ? &asValue<BasicBlock>(beforeId) : nullptr;
        if (before && before->getParent() != &parent)
            throw std::invalid_argument("LLVM insertion block must have the specified parent function");
        auto found = handles.detached.find(&block);
        if (found == handles.detached.end())
            throw std::logic_error("LLVM block is detached with no owner");
        block.insertInto(&parent, before);
        found->second.value.release();
        handles.detached.erase(found);
    });
}

jlongArray JNICALL blockInstructions(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return valueRange(env, asValue<BasicBlock>(id)); });
}

jlong JNICALL blockTerminator(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<BasicBlock>(id).getTerminator()); });
}

void JNICALL blockErase(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] {
        auto &block = asValue<BasicBlock>(id);
        checkBlockUses(block);
        if (block.getParent()) {
            block.eraseFromParent();
        } else {
            if (!handles.detached.count(&block))
                throw std::logic_error("LLVM block is detached with no owner");
            handles.detached.erase(&block);
        }
    });
}

jlong JNICALL instructionParent(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<Instruction>(id).getParent()); });
}

jstring JNICALL instructionOpcode(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, asValue<Instruction>(id).getOpcodeName()); });
}

void JNICALL instructionErase(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        if (!instruction.use_empty())
            throw std::logic_error("LLVM instruction still has uses");
        if (instruction.getParent()) {
            instruction.eraseFromParent();
        } else {
            if (!handles.detached.count(&instruction))
                throw std::logic_error("LLVM instruction is detached with no owner");
            handles.detached.erase(&instruction);
        }
    });
}

void JNICALL instructionRemove(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] {
        auto &instruction = asValue<Instruction>(id);
        if (!instruction.getParent())
            throw std::logic_error("LLVM instruction is already detached");
        auto *originalFunction = functionOf(instruction);
        auto *originalModule = moduleOf(instruction);
        auto owner = ownerOf(instruction.getContext());
        auto inserted = handles.detached.try_emplace(&instruction, DetachedEntry{
            owner, originalModule, originalFunction, nullptr});
        if (!inserted.second)
            throw std::logic_error("LLVM instruction ownership is inconsistent");
        instruction.removeFromParent();
        inserted.first->second.value.reset(&instruction);
    });
}

jlong JNICALL constantInt(JNIEnv *env, jclass, jlong id, jstring decimal) {
    return guarded(env, [&] {
        auto &entry = asType<llvm::IntegerType>(id);
        auto converted = utf8(env, decimal);
        llvm::StringRef string(converted);
        bool negative = string.consume_front("-");
        llvm::APInt magnitude;
        if (string.empty() || string.getAsInteger(10, magnitude))
            throw std::invalid_argument("Invalid LLVM integer literal");
        magnitude = magnitude.zextOrTrunc(entry.getBitWidth());
        if (negative)
            magnitude.negate();
        return rememberValue(llvm::ConstantInt::get(entry.getContext(), magnitude));
    });
}

jlong JNICALL constantFP(JNIEnv *env, jclass, jlong id, jstring decimal) {
    return guarded(env, [&] {
        auto &entry = type(id);
        if (!entry.isFloatingPointTy())
            throw std::invalid_argument("LLVM float constant requires a scalar floating-point type");
        llvm::APFloat floating(entry.getFltSemantics());
        auto parsed = floating.convertFromString(utf8(env, decimal), llvm::APFloat::rmNearestTiesToEven);
        if (!parsed)
            throw std::invalid_argument(llvm::toString(parsed.takeError()));
        return rememberValue(llvm::ConstantFP::get(entry.getContext(), floating));
    });
}

void requireConstantType(Type &entry) {
    if (!entry.isFirstClassType() || entry.isMetadataTy() || entry.isTokenTy() || entry.isLabelTy())
        throw std::invalid_argument("LLVM constant requires a first-class value type");
    if (!entry.isSized())
        throw std::invalid_argument("LLVM constant requires a sized type");
}

jlong JNICALL constantNull(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = type(id);
        requireConstantType(entry);
        return rememberValue(llvm::Constant::getNullValue(&entry));
    });
}

jlong JNICALL undefValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = type(id);
        requireConstantType(entry);
        return rememberValue(llvm::UndefValue::get(&entry));
    });
}

jlong JNICALL poisonValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = type(id);
        requireConstantType(entry);
        return rememberValue(llvm::PoisonValue::get(&entry));
    });
}

jstring JNICALL constantIntValue(JNIEnv *env, jclass, jlong id, jboolean signedValue) {
    return guarded(env, [&] {
        llvm::SmallString<48> text;
        asValue<llvm::ConstantInt>(id).getValue().toString(text, 10, signedValue);
        return toJavaString(env, text.str().str());
    });
}

jlong JNICALL globalCreate(JNIEnv *env, jclass, jlong moduleId, jlong typeId,
                           jboolean isConstant, jint link, jlong initializerId, jstring name) {
    return guarded(env, [&] {
        auto &owner = module(moduleId);
        auto &entry = type(typeId);
        checkSameContext(owner.getContext(), entry.getContext());
        if (!llvm::PointerType::isValidElementType(&entry) || !entry.isSized())
            throw std::invalid_argument("Invalid LLVM global variable type");
        auto *initial = initializer(initializerId, entry, owner);
        return rememberValue(new llvm::GlobalVariable(owner, &entry, isConstant, linkage(link),
                                                      initial, utf8(env, name)));
    });
}

jlong JNICALL globalValueType(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberType(asValue<llvm::GlobalValue>(id).getValueType()); });
}

jlong JNICALL globalInitializer(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = asValue<llvm::GlobalVariable>(id);
        return rememberValue(entry.hasInitializer() ? entry.getInitializer() : nullptr);
    });
}

void JNICALL setGlobalInitializer(JNIEnv *env, jclass, jlong id, jlong initializerId) {
    guarded(env, [&] {
        auto &entry = asValue<llvm::GlobalVariable>(id);
        entry.setInitializer(initializer(initializerId, *entry.getValueType(), *entry.getParent()));
    });
}

jboolean JNICALL globalIsConstant(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jboolean { return asValue<llvm::GlobalVariable>(id).isConstant(); });
}

void JNICALL setGlobalConstant(JNIEnv *env, jclass, jlong id, jboolean constant) {
    guarded(env, [&] { asValue<llvm::GlobalVariable>(id).setConstant(constant); });
}

} // namespace

bool registerMethods(JNIEnv *env, const char *className, const JNINativeMethod *methods, std::size_t count) {
    jclass type = env->FindClass(className);
    if (!type)
        return false;
    bool registered = env->RegisterNatives(type, methods, static_cast<jint>(count)) == JNI_OK;
    env->DeleteLocalRef(type);
    return registered;
}

void throwJava(JNIEnv *env, const char *className, const char *message) noexcept {
    if (env->ExceptionCheck())
        return;
    jclass type = env->FindClass(className);
    if (!type)
        return;
    try {
        if (auto constructor = env->GetMethodID(type, "<init>", "(Ljava/lang/String;)V")) {
            auto text = newJavaUtf8(env, message);
            if (text) {
                auto exception = static_cast<jthrowable>(env->NewObject(type, constructor, text));
                if (exception) {
                    env->Throw(exception);
                    env->DeleteLocalRef(exception);
                }
                env->DeleteLocalRef(text);
            }
        }
    } catch (...) {
        // Failed to allocate the diagnostic while already handling an error.
    }
    if (!env->ExceptionCheck()) {
        env->ThrowNew(type, "Native LLVM operation failed");
    }
    env->DeleteLocalRef(type);
}

std::string utf8(JNIEnv *env, jstring text) {
    std::string result;
    if (!text || !readJavaUtf8(env, text, result))
        throw std::invalid_argument("Expected an LLVM string without NUL or unpaired surrogates");
    return result;
}

jstring toJavaString(JNIEnv *env, std::string_view text) {
    return newJavaUtf8(env, std::string(text));
}

std::vector<jlong> longArray(JNIEnv *env, jlongArray ids) {
    if (!ids)
        throw std::invalid_argument("Expected an LLVM handle array");
    std::vector<jlong> result(static_cast<std::size_t>(env->GetArrayLength(ids)));
    if (!result.empty())
        env->GetLongArrayRegion(ids, 0, static_cast<jsize>(result.size()), result.data());
    if (env->ExceptionCheck())
        throw std::logic_error("Unable to read LLVM handle array");
    return result;
}

jlongArray toJavaLongArray(JNIEnv *env, const std::vector<jlong> &ids) {
    if (ids.size() > static_cast<std::size_t>(std::numeric_limits<jsize>::max()))
        throw std::out_of_range("LLVM handle array exceeds Java array size");
    auto result = env->NewLongArray(static_cast<jsize>(ids.size()));
    if (result && !ids.empty())
        env->SetLongArrayRegion(result, 0, static_cast<jsize>(ids.size()), ids.data());
    return result;
}

LLVMContext &context(jlong id) { return *lookup(handles.contexts, id, "context"); }
Module &module(jlong id) { return *lookup(handles.modules, id, "module").module; }
jlong registeredModuleId(const Module &target) {
    for (const auto &[id, entry] : handles.modules)
        if (entry.module.get() == &target) return id;
    throw std::logic_error("LLVM module is not registered");
}
Type &type(jlong id) { return *lookup(handles.types, id, "type").type; }

Value &value(jlong id) {
    auto *reference = static_cast<Value *>(lookup(handles.values, id, "value").reference);
    if (!reference)
        throw std::logic_error("LLVM value has been erased");
    return *reference;
}

jlong rememberModule(std::unique_ptr<Module> module) {
    if (!module)
        throw std::invalid_argument("Expected an LLVM module");
    auto id = handles.allocateId();
    auto owner = ownerOf(module->getContext());
    handles.modules.emplace(id, ModuleEntry{owner, std::move(module)});
    return id;
}

void eraseModule(jlong id) {
    auto found = handles.modules.find(id);
    if (found == handles.modules.end())
        return;
    auto *target = found->second.module.get();
    if (passPipelineUses(*target))
        throw std::logic_error("The LLVM module belongs to an active pass pipeline");
    auto &owner = target->getContext();
    eraseDebugBuilder(*target);
    auto belongs = [target](const DetachedEntry &entry) { return entry.originalModule == target; };
    dropDetachedReferences(belongs);
    handles.modules.erase(found);
    eraseDetached(belongs);
    pruneErasedValues(owner);
}

jlong rememberType(Type *type) {
    if (!type)
        return 0;
    auto existing = handles.typeIds.find(type);
    if (existing != handles.typeIds.end())
        return existing->second;
    auto id = handles.allocateId();
    handles.types.emplace(id, TypeEntry{ownerOf(type->getContext()), type});
    try {
        handles.typeIds.emplace(type, id);
    } catch (...) {
        handles.types.erase(id);
        throw;
    }
    return id;
}

jlong rememberValue(Value *value) {
    if (!value)
        return 0;
    auto existing = handles.valueIds.find(value);
    if (existing != handles.valueIds.end()) {
        auto &previous = lookup(handles.values, existing->second, "value");
        if (static_cast<Value *>(previous.reference) == value)
            return existing->second;
        handles.valueIds.erase(existing);
    }
    auto id = handles.allocateId();
    handles.values.emplace(id, ValueEntry{ownerOf(value->getContext()), value, llvm::WeakVH(value)});
    try {
        handles.valueIds.emplace(value, id);
    } catch (...) {
        handles.values.erase(id);
        throw;
    }
    return id;
}

void pruneErasedValues(const LLVMContext &context) {
    auto owner = ownerOf(context);
    for (auto it = handles.values.begin(); it != handles.values.end();) {
        if (it->second.owner == owner && !static_cast<Value *>(it->second.reference))
            it = eraseValue(it);
        else
            ++it;
    }
}

void requireCompatibleOperand(const Value &consumer, const Value &operand) {
    checkSameContext(consumer.getContext(), operand.getContext());
    auto *consumerModule = moduleOf(consumer);
    auto *operandModule = moduleOf(operand);
    if (consumerModule && operandModule && consumerModule != operandModule)
        throw std::invalid_argument("LLVM operands belong to different modules");
    auto *consumerFunction = functionOf(consumer);
    auto *operandFunction = functionOf(operand);
    if (consumerFunction && operandFunction && consumerFunction != operandFunction)
        throw std::invalid_argument("LLVM operands belong to different functions");
    if (consumerModule)
        if (auto *constant = llvm::dyn_cast<llvm::Constant>(&operand))
            checkConstantModule(*constant, *consumerModule);
}

void requireConstantInModule(const llvm::Constant &constant, const Module &target) {
    checkSameContext(target.getContext(), constant.getContext());
    checkConstantModule(constant, target);
}

llvm::IRBuilder<> &builderState(jlong id) {
    return *lookup(handles.builders, id, "builder").builder;
}

llvm::IRBuilder<> &builder(jlong id) {
    auto &entry = lookup(handles.builders, id, "builder");
    auto *block = llvm::dyn_cast_or_null<BasicBlock>(static_cast<Value *>(entry.block));
    if (!block || !block->getParent())
        throw std::logic_error("LLVM builder requires a live insertion point in a function");
    if (entry.atEnd) {
        entry.builder->SetInsertPoint(block);
    } else {
        auto *before = llvm::dyn_cast_or_null<Instruction>(static_cast<Value *>(entry.before));
        if (!before || before->getParent() != block)
            throw std::logic_error("LLVM builder insertion instruction has been detached or erased");
        auto debug = entry.builder->getCurrentDebugLocation();
        entry.builder->SetInsertPoint(before);
        entry.builder->SetCurrentDebugLocation(debug);
    }
    return *entry.builder;
}

LLVMContext &builderContext(jlong id) {
    return lookup(handles.builders, id, "builder").builder->getContext();
}

BasicBlock *builderInsertBlock(jlong id) {
    auto &entry = lookup(handles.builders, id, "builder");
    auto *block = llvm::dyn_cast_or_null<BasicBlock>(static_cast<Value *>(entry.block));
    if (!block || !block->getParent())
        return nullptr;
    if (!entry.atEnd) {
        auto *before = llvm::dyn_cast_or_null<Instruction>(static_cast<Value *>(entry.before));
        if (!before || before->getParent() != block)
            return nullptr;
    }
    return block;
}

jlong rememberBuilder(std::unique_ptr<llvm::IRBuilder<>> builder) {
    auto id = handles.allocateId();
    auto owner = ownerOf(builder->getContext());
    handles.builders.emplace(id, BuilderEntry{owner, std::move(builder), {}, {}, true});
    return id;
}

void eraseBuilder(jlong id) { handles.builders.erase(id); }

void setBuilderInsertPoint(jlong id, BasicBlock *block) {
    auto &entry = lookup(handles.builders, id, "builder");
    if (!block || !block->getParent())
        throw std::invalid_argument("Expected an attached LLVM insertion block");
    checkSameContext(entry.builder->getContext(), block->getContext());
    entry.block = block;
    entry.before = nullptr;
    entry.atEnd = true;
    entry.builder->SetInsertPoint(block);
}

void setBuilderInsertPoint(jlong id, Instruction *instruction) {
    auto &entry = lookup(handles.builders, id, "builder");
    if (!instruction || !instruction->getParent() || !instruction->getParent()->getParent())
        throw std::invalid_argument("Expected an attached LLVM insertion instruction");
    checkSameContext(entry.builder->getContext(), instruction->getContext());
    entry.block = instruction->getParent();
    entry.before = instruction;
    entry.atEnd = false;
    entry.builder->SetInsertPoint(instruction);
}

void clearBuilderInsertPoint(jlong id) {
    auto &entry = lookup(handles.builders, id, "builder");
    entry.builder->ClearInsertionPoint();
    entry.block = nullptr;
    entry.before = nullptr;
    entry.atEnd = true;
}

void insertBuilderInstruction(jlong builderId, jlong instructionId) {
    auto &destination = builder(builderId);
    auto &instruction = asValue<Instruction>(instructionId);
    if (instruction.getParent())
        throw std::invalid_argument("Expected a detached LLVM instruction");
    auto found = handles.detached.find(&instruction);
    if (found == handles.detached.end())
        throw std::logic_error("LLVM instruction is detached with no owner");
    auto &block = *destination.GetInsertBlock();
    requireCompatibleOperand(block, instruction);
    for (const auto &operand : instruction.operands())
        if (operand.get())
            requireCompatibleOperand(block, *operand.get());
    destination.Insert(&instruction);
    found->second.value.release();
    handles.detached.erase(found);
}

bool registerCore(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("contextCreate", "()J", contextCreate),
        IR_JNI_METHOD("contextDispose", "(J)V", contextDispose),
        IR_JNI_METHOD("moduleCreate", "(JLjava/lang/String;)J", moduleCreate),
        IR_JNI_METHOD("moduleDispose", "(J)V", moduleDispose),
        IR_JNI_METHOD("moduleName", "(J)Ljava/lang/String;", moduleName),
        IR_JNI_METHOD("moduleFunctions", "(J)[J", moduleFunctions),
        IR_JNI_METHOD("moduleGlobals", "(J)[J", moduleGlobals),
        IR_JNI_METHOD("moduleFunction", "(JLjava/lang/String;)J", moduleFunction),
        IR_JNI_METHOD("moduleGlobal", "(JLjava/lang/String;)J", moduleGlobal),
        IR_JNI_METHOD("typeKind", "(J)I", typeKind),
        IR_JNI_METHOD("typePrint", "(J)Ljava/lang/String;", typePrint),
        IR_JNI_METHOD("primitiveType", "(JI)J", primitiveType),
        IR_JNI_METHOD("intType", "(JI)J", intType),
        IR_JNI_METHOD("pointerType", "(JI)J", pointerType),
        IR_JNI_METHOD("functionType", "(J[JZ)J", functionType),
        IR_JNI_METHOD("structType", "(J[JZ)J", structType),
        IR_JNI_METHOD("namedStruct", "(JLjava/lang/String;)J", namedStruct),
        IR_JNI_METHOD("setStructBody", "(J[JZ)V", setStructBody),
        IR_JNI_METHOD("arrayType", "(JJ)J", arrayType),
        IR_JNI_METHOD("vectorType", "(JIZ)J", vectorType),
        IR_JNI_METHOD("typeSize", "(J)J", typeSize),
        IR_JNI_METHOD("typeElement", "(J)J", typeElement),
        IR_JNI_METHOD("typeParts", "(J)[J", typeParts),
        IR_JNI_METHOD("typeFlag", "(J)Z", typeFlag),
        IR_JNI_METHOD("structName", "(J)Ljava/lang/String;", structName),
        IR_JNI_METHOD("structOpaque", "(J)Z", structOpaque),
        IR_JNI_METHOD("valueKind", "(J)I", valueKind),
        IR_JNI_METHOD("valueType", "(J)J", valueType),
        IR_JNI_METHOD("valueName", "(J)Ljava/lang/String;", valueName),
        IR_JNI_METHOD("setValueName", "(JLjava/lang/String;)V", setValueName),
        IR_JNI_METHOD("valuePrint", "(J)Ljava/lang/String;", valuePrint),
        IR_JNI_METHOD("valueUsers", "(J)[J", valueUsers),
        IR_JNI_METHOD("replaceAllUsesWith", "(JJ)V", replaceAllUsesWith),
        IR_JNI_METHOD("userOperands", "(J)[J", userOperands),
        IR_JNI_METHOD("userNumOperands", "(J)I", userNumOperands),
        IR_JNI_METHOD("userOperand", "(JI)J", userOperand),
        IR_JNI_METHOD("setOperand", "(JIJ)V", setOperand),
        IR_JNI_METHOD("functionCreate", "(JJILjava/lang/String;)J", functionCreate),
        IR_JNI_METHOD("functionTypeOf", "(J)J", functionTypeOf),
        IR_JNI_METHOD("functionArguments", "(J)[J", functionArguments),
        IR_JNI_METHOD("functionArgument", "(JI)J", functionArgument),
        IR_JNI_METHOD("functionBlocks", "(J)[J", functionBlocks),
        IR_JNI_METHOD("functionDeclaration", "(J)Z", functionDeclaration),
        IR_JNI_METHOD("valueLinkage", "(J)I", valueLinkage),
        IR_JNI_METHOD("setLinkage", "(JI)V", setLinkage),
        IR_JNI_METHOD("blockCreate", "(JLjava/lang/String;JJ)J", blockCreate),
        IR_JNI_METHOD("blockParent", "(J)J", blockParent),
        IR_JNI_METHOD("blockInsertInto", "(JJJ)V", blockInsertInto),
        IR_JNI_METHOD("blockInstructions", "(J)[J", blockInstructions),
        IR_JNI_METHOD("blockTerminator", "(J)J", blockTerminator),
        IR_JNI_METHOD("blockErase", "(J)V", blockErase),
        IR_JNI_METHOD("instructionParent", "(J)J", instructionParent),
        IR_JNI_METHOD("instructionOpcode", "(J)Ljava/lang/String;", instructionOpcode),
        IR_JNI_METHOD("instructionErase", "(J)V", instructionErase),
        IR_JNI_METHOD("instructionRemove", "(J)V", instructionRemove),
        IR_JNI_METHOD("constantInt", "(JLjava/lang/String;)J", constantInt),
        IR_JNI_METHOD("constantFP", "(JLjava/lang/String;)J", constantFP),
        IR_JNI_METHOD("constantNull", "(J)J", constantNull),
        IR_JNI_METHOD("undefValue", "(J)J", undefValue),
        IR_JNI_METHOD("poisonValue", "(J)J", poisonValue),
        IR_JNI_METHOD("constantIntValue", "(JZ)Ljava/lang/String;", constantIntValue),
        IR_JNI_METHOD("globalCreate", "(JJZIJLjava/lang/String;)J", globalCreate),
        IR_JNI_METHOD("globalValueType", "(J)J", globalValueType),
        IR_JNI_METHOD("globalInitializer", "(J)J", globalInitializer),
        IR_JNI_METHOD("setGlobalInitializer", "(JJ)V", setGlobalInitializer),
        IR_JNI_METHOD("globalIsConstant", "(J)Z", globalIsConstant),
        IR_JNI_METHOD("setGlobalConstant", "(JZ)V", setGlobalConstant),
    };
    return registerMethods(env, "gd/script/justclang/llvm/CoreNative", methods, std::size(methods));
}

} // namespace justclang::ir
