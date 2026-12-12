// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/SmallPtrSet.h>
#include <llvm/ADT/SmallVector.h>
#include <llvm/IR/Comdat.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/DataLayout.h>
#include <llvm/IR/DebugInfoMetadata.h>
#include <llvm/IR/GlobalAlias.h>
#include <llvm/IR/GlobalIFunc.h>
#include <llvm/IR/GlobalVariable.h>
#include <llvm/IR/Module.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/MathExtras.h>
#include <llvm/TargetParser/Triple.h>

#include <limits>
#include <optional>

namespace justclang::ir {
namespace {

using namespace llvm;

unsigned addressSpace(jint number) {
    if (number < 0 || number > 0x00ffffff)
        throw std::invalid_argument("LLVM address space must fit 24 bits");
    return static_cast<unsigned>(number);
}

GlobalValue::LinkageTypes linkage(jint kind) {
    if (kind < GlobalValue::ExternalLinkage || kind > GlobalValue::CommonLinkage)
        throw std::invalid_argument("Unknown LLVM linkage");
    return static_cast<GlobalValue::LinkageTypes>(kind);
}

void requireContext(const LLVMContext &expected, const LLVMContext &actual) {
    if (&expected != &actual)
        throw std::invalid_argument("LLVM objects belong to different contexts");
}

jlong javaUnsigned(uint64_t number) {
    if (number > static_cast<uint64_t>(std::numeric_limits<jlong>::max()))
        throw std::overflow_error("LLVM value exceeds Java long range");
    return static_cast<jlong>(number);
}

DataLayout dataLayout(StringRef text) {
    auto parsed = DataLayout::parse(text);
    if (!parsed)
        throw std::invalid_argument(toString(parsed.takeError()));
    return std::move(*parsed);
}

jstring JNICALL layoutString(JNIEnv *env, jclass, jstring description) {
    return guarded(env, [&] {
        const auto layout = dataLayout(utf8(env, description));
        return toJavaString(env, layout.getStringRepresentation());
    });
}

jlongArray JNICALL layoutTypeSize(JNIEnv *env, jclass, jstring description, jlong typeId, jint measure) {
    return guarded(env, [&] {
        const auto layout = dataLayout(utf8(env, description));
        auto &ty = type(typeId);
        if (!ty.isSized())
            throw std::invalid_argument("An LLVM layout query requires a sized type");
        TypeSize size = TypeSize::getFixed(0);
        switch (measure) {
        case 0: size = layout.getTypeSizeInBits(&ty); break;
        case 1: size = layout.getTypeStoreSize(&ty); break;
        case 2: size = layout.getTypeAllocSize(&ty); break;
        default: throw std::invalid_argument("Unknown LLVM size query");
        }
        return toJavaLongArray(env, {javaUnsigned(size.getKnownMinValue()), size.isScalable() ? 1 : 0});
    });
}

jlong JNICALL layoutTypeAlign(JNIEnv *env, jclass, jstring description, jlong typeId, jboolean preferred) {
    return guarded(env, [&] {
        const auto layout = dataLayout(utf8(env, description));
        auto &ty = type(typeId);
        if (!ty.isSized())
            throw std::invalid_argument("An LLVM alignment query requires a sized type");
        return javaUnsigned((preferred ? layout.getPrefTypeAlign(&ty) : layout.getABITypeAlign(&ty)).value());
    });
}

jint JNICALL layoutPointerWidth(JNIEnv *env, jclass, jstring description, jint space, jint kind) {
    return guarded(env, [&]() -> jint {
        const auto layout = dataLayout(utf8(env, description));
        const auto targetSpace = addressSpace(space);
        switch (kind) {
        case 0: return layout.getPointerSize(targetSpace);
        case 1: return layout.getPointerSizeInBits(targetSpace);
        case 2: return layout.getIndexSizeInBits(targetSpace);
        default: throw std::invalid_argument("Unknown LLVM pointer layout query");
        }
    });
}

jlongArray JNICALL layoutElementOffset(JNIEnv *env, jclass, jstring description, jlong typeId, jint index) {
    return guarded(env, [&] {
        const auto layout = dataLayout(utf8(env, description));
        auto &record = asType<StructType>(typeId);
        if (!record.isSized())
            throw std::invalid_argument("An LLVM structure layout requires a sized structure");
        if (index < 0 || static_cast<unsigned>(index) >= record.getNumElements())
            throw std::out_of_range("LLVM structure element index out of range");
        const auto offset = layout.getStructLayout(&record)->getElementOffset(static_cast<unsigned>(index));
        return toJavaLongArray(env, {javaUnsigned(offset.getKnownMinValue()), offset.isScalable() ? 1 : 0});
    });
}

jboolean JNICALL layoutLittleEndian(JNIEnv *env, jclass, jstring description) {
    return guarded(env, [&]() -> jboolean { return dataLayout(utf8(env, description)).isLittleEndian(); });
}

jlong JNICALL structByName(JNIEnv *env, jclass, jlong contextId, jstring name) {
    return guarded(env, [&] { return rememberType(StructType::getTypeByName(context(contextId), utf8(env, name))); });
}

jlong JNICALL targetExtType(JNIEnv *env, jclass, jlong contextId, jstring name, jlongArray types, jlongArray ints) {
    return guarded(env, [&] {
        auto &owner = context(contextId);
        const auto typeName = utf8(env, name);
        if (typeName.empty())
            throw std::invalid_argument("An LLVM target extension type requires a name");
        std::vector<Type *> typeParams;
        for (jlong entry : longArray(env, types)) {
            auto &parameter = type(entry);
            requireContext(owner, parameter.getContext());
            typeParams.push_back(&parameter);
        }
        std::vector<unsigned> intParams;
        for (jlong entry : longArray(env, ints)) {
            if (entry < 0 || static_cast<uint64_t>(entry) > std::numeric_limits<unsigned>::max())
                throw std::invalid_argument("LLVM target extension integer parameters must fit uint32");
            intParams.push_back(static_cast<unsigned>(entry));
        }
        if (intParams.size() > 0x00ffffff)
            throw std::invalid_argument("Too many LLVM target extension integer parameters");
        auto result = TargetExtType::getOrError(owner, typeName, typeParams, intParams);
        if (!result)
            throw std::invalid_argument(toString(result.takeError()));
        return rememberType(*result);
    });
}

jstring JNICALL targetExtName(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, asType<TargetExtType>(id).getName().str()); });
}

jlongArray JNICALL targetExtTypes(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        for (auto *part : asType<TargetExtType>(id).type_params())
            ids.push_back(rememberType(part));
        return toJavaLongArray(env, ids);
    });
}

jlongArray JNICALL targetExtInts(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        const auto values = asType<TargetExtType>(id).int_params();
        return toJavaLongArray(env, std::vector<jlong>(values.begin(), values.end()));
    });
}

jint JNICALL globalAddressSpace(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jint { return asValue<GlobalValue>(id).getAddressSpace(); });
}

jint JNICALL globalKind(JNIEnv *env, jclass, jlong id, jint property) {
    return guarded(env, [&]() -> jint {
        auto &global = asValue<GlobalValue>(id);
        switch (property) {
        case 0: return global.getVisibility();
        case 1: return global.getDLLStorageClass();
        case 2: return static_cast<jint>(global.getUnnamedAddr());
        case 3: return asValue<GlobalVariable>(id).getThreadLocalMode();
        default: throw std::invalid_argument("Unknown LLVM global property");
        }
    });
}

void JNICALL setGlobalKind(JNIEnv *env, jclass, jlong id, jint property, jint setting) {
    guarded(env, [&] {
        auto &global = asValue<GlobalValue>(id);
        switch (property) {
        case 0:
            if (setting < 0 || setting > GlobalValue::ProtectedVisibility ||
                (global.hasLocalLinkage() && setting != GlobalValue::DefaultVisibility))
                throw std::invalid_argument("Invalid LLVM visibility for this linkage");
            global.setVisibility(static_cast<GlobalValue::VisibilityTypes>(setting));
            break;
        case 1:
            if (setting < 0 || setting > GlobalValue::DLLExportStorageClass ||
                (global.hasLocalLinkage() && setting != GlobalValue::DefaultStorageClass))
                throw std::invalid_argument("Invalid LLVM DLL storage class for this linkage");
            global.setDLLStorageClass(static_cast<GlobalValue::DLLStorageClassTypes>(setting));
            break;
        case 2:
            if (setting < 0 || setting > static_cast<jint>(GlobalValue::UnnamedAddr::Global))
                throw std::invalid_argument("Invalid LLVM unnamed address kind");
            global.setUnnamedAddr(static_cast<GlobalValue::UnnamedAddr>(setting));
            break;
        case 3:
            if (setting < 0 || setting > GlobalValue::LocalExecTLSModel)
                throw std::invalid_argument("Invalid LLVM TLS model");
            asValue<GlobalVariable>(id).setThreadLocalMode(static_cast<GlobalValue::ThreadLocalMode>(setting));
            break;
        default: throw std::invalid_argument("Unknown LLVM global property");
        }
    });
}

jboolean JNICALL globalBoolean(JNIEnv *env, jclass, jlong id, jint property) {
    return guarded(env, [&]() -> jboolean {
        switch (property) {
        case 0: return asValue<GlobalValue>(id).isDSOLocal();
        case 1: return asValue<GlobalVariable>(id).isExternallyInitialized();
        default: throw std::invalid_argument("Unknown LLVM global flag");
        }
    });
}

void JNICALL setGlobalBoolean(JNIEnv *env, jclass, jlong id, jint property, jboolean setting) {
    guarded(env, [&] {
        switch (property) {
        case 0: {
            auto &global = asValue<GlobalValue>(id);
            if (!setting && global.isImplicitDSOLocal())
                throw std::invalid_argument("LLVM linkage or visibility requires dso_local");
            global.setDSOLocal(setting);
            break;
        }
        case 1: asValue<GlobalVariable>(id).setExternallyInitialized(setting); break;
        default: throw std::invalid_argument("Unknown LLVM global flag");
        }
    });
}

jlong JNICALL globalAlignment(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jlong {
        const auto &object = asValue<GlobalObject>(id);
        MaybeAlign align;
        if (auto *function = dyn_cast<Function>(&object))
            align = function->getAlign();
        else if (auto *variable = dyn_cast<GlobalVariable>(&object))
            align = variable->getAlign();
        return align ? javaUnsigned(align->value()) : 0;
    });
}

void JNICALL setGlobalAlignment(JNIEnv *env, jclass, jlong id, jlong alignment) {
    guarded(env, [&] {
        if (alignment < 0 || static_cast<uint64_t>(alignment) > Value::MaximumAlignment ||
            (alignment != 0 && !isPowerOf2_64(static_cast<uint64_t>(alignment))))
            throw std::invalid_argument("LLVM global alignment must be zero or a supported power of two");
        auto &object = asValue<GlobalObject>(id);
        const MaybeAlign align(static_cast<uint64_t>(alignment));
        if (auto *function = dyn_cast<Function>(&object))
            function->setAlignment(align);
        else if (auto *variable = dyn_cast<GlobalVariable>(&object))
            variable->setAlignment(align);
        else if (align)
            throw std::invalid_argument("LLVM alignment applies to functions and global variables");
    });
}

jstring JNICALL globalSection(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, asValue<GlobalObject>(id).getSection().str()); });
}

void JNICALL setGlobalSection(JNIEnv *env, jclass, jlong id, jstring section) {
    guarded(env, [&] { asValue<GlobalObject>(id).setSection(utf8(env, section)); });
}

jlong JNICALL createGlobal(JNIEnv *env, jclass, jlong moduleId, jlong typeId, jboolean constant,
                          jint link, jlong initializerId, jstring name, jint addrSpace) {
    return guarded(env, [&] {
        auto &owner = module(moduleId);
        auto &ty = type(typeId);
        requireContext(owner.getContext(), ty.getContext());
        if (!PointerType::isValidElementType(&ty) || !ty.isSized())
            throw std::invalid_argument("Invalid LLVM global variable type");
        if (ty.isScalableTy() || ty.containsNonGlobalTargetExtType())
            throw std::invalid_argument("This LLVM type cannot be a global variable");
        Constant *initializer = initializerId ? &asValue<Constant>(initializerId) : nullptr;
        if (initializer) {
            if (initializer->getType() != &ty)
                throw std::invalid_argument("LLVM global initializer has the wrong type");
            requireConstantInModule(*initializer, owner);
        }
        return rememberValue(new GlobalVariable(owner, &ty, constant, linkage(link), initializer,
                utf8(env, name), nullptr, GlobalVariable::NotThreadLocal, addressSpace(addrSpace)));
    });
}

Module &parentModule(GlobalObject &object) {
    auto *parent = object.getParent();
    if (!parent) throw std::logic_error("LLVM global object has no parent module");
    return *parent;
}

Comdat &findComdat(Module &owner, StringRef name) {
    auto found = owner.getComdatSymbolTable().find(name);
    if (found == owner.getComdatSymbolTable().end())
        throw std::logic_error("LLVM COMDAT has been erased");
    return found->getValue();
}

jboolean JNICALL moduleComdat(JNIEnv *env, jclass, jlong id, jstring name, jboolean create) {
    return guarded(env, [&]() -> jboolean {
        auto &owner = module(id);
        const auto key = utf8(env, name);
        if (key.empty()) throw std::invalid_argument("An LLVM COMDAT requires a name");
        if (create) return owner.getOrInsertComdat(key) != nullptr;
        return owner.getComdatSymbolTable().contains(key);
    });
}

jlong JNICALL globalModule(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return registeredModuleId(parentModule(asValue<GlobalObject>(id))); });
}

jstring JNICALL globalComdat(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jstring {
        const auto *comdat = asValue<GlobalObject>(id).getComdat();
        return comdat ? toJavaString(env, comdat->getName().str()) : nullptr;
    });
}

void JNICALL setGlobalComdat(JNIEnv *env, jclass, jlong id, jlong moduleId, jstring name) {
    guarded(env, [&] {
        auto &object = asValue<GlobalObject>(id);
        if (moduleId == 0) {
            object.setComdat(nullptr);
            return;
        }
        auto &owner = module(moduleId);
        if (&owner != &parentModule(object))
            throw std::invalid_argument("LLVM COMDAT and global object belong to different modules");
        object.setComdat(&findComdat(owner, utf8(env, name)));
    });
}

jint JNICALL comdatSelection(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&]() -> jint { return findComdat(module(id), utf8(env, name)).getSelectionKind(); });
}

void JNICALL setComdatSelection(JNIEnv *env, jclass, jlong id, jstring name, jint kind) {
    guarded(env, [&] {
        if (kind < Comdat::Any || kind > Comdat::SameSize)
            throw std::invalid_argument("Unknown LLVM COMDAT selection kind");
        findComdat(module(id), utf8(env, name)).setSelectionKind(static_cast<Comdat::SelectionKind>(kind));
    });
}

jlongArray JNICALL comdatUsers(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        for (auto *user : findComdat(module(id), utf8(env, name)).getUsers())
            ids.push_back(rememberValue(user));
        return toJavaLongArray(env, ids);
    });
}

Constant &symbolOperand(jlong id, Module &owner) {
    auto &candidate = asValue<Constant>(id);
    requireContext(owner.getContext(), candidate.getContext());
    requireConstantInModule(candidate, owner);
    if (!candidate.getType()->isPointerTy())
        throw std::invalid_argument("An LLVM alias or ifunc requires a pointer constant");
    return candidate;
}

void requireAliasee(const Constant &candidate, unsigned expectedAddressSpace) {
    if (candidate.getType()->getPointerAddressSpace() != expectedAddressSpace)
        throw std::invalid_argument("LLVM alias and aliasee address spaces must match");
    if (!isa<GlobalValue>(candidate) && !isa<ConstantExpr>(candidate))
        throw std::invalid_argument("LLVM aliasee must name a global value or constant expression");
}

void rejectAliasCycle(const GlobalAlias &alias, const Constant &candidate) {
    SmallPtrSet<const Constant *, 8> visited;
    SmallVector<const Constant *, 8> pending{&candidate};
    while (!pending.empty()) {
        const auto *constant = pending.pop_back_val();
        if (constant == &alias)
            throw std::invalid_argument("An LLVM alias cannot reference itself");
        if (!visited.insert(constant).second)
            continue;
        if (const auto *next = dyn_cast<GlobalAlias>(constant)) {
            if (const auto *aliasee = next->getAliasee()) pending.push_back(aliasee);
        } else if (const auto *expression = dyn_cast<ConstantExpr>(constant)) {
            for (const auto &operand : expression->operands())
                if (const auto *value = dyn_cast<Constant>(operand.get())) pending.push_back(value);
        }
    }
}

void requireResolver(const Constant &candidate, unsigned expectedAddressSpace) {
    const auto *function = dyn_cast<Function>(candidate.stripPointerCastsAndAliases());
    if (candidate.getType()->getPointerAddressSpace() != expectedAddressSpace || !function ||
        function->isDeclarationForLinker() || !function->getReturnType()->isPointerTy())
        throw std::invalid_argument("LLVM ifunc resolver must be a compatible function definition returning a pointer");
}

jlong JNICALL createAlias(JNIEnv *env, jclass, jlong moduleId, jlong typeId, jint space,
                          jint kind, jstring name, jlong aliaseeId) {
    return guarded(env, [&] {
        auto &owner = module(moduleId);
        auto &ty = type(typeId);
        requireContext(owner.getContext(), ty.getContext());
        if (!PointerType::isValidElementType(&ty))
            throw std::invalid_argument("Invalid LLVM alias element type");
        const auto link = linkage(kind);
        if (!GlobalAlias::isValidLinkage(link))
            throw std::invalid_argument("Invalid LLVM alias linkage");
        auto &aliasee = symbolOperand(aliaseeId, owner);
        const auto targetSpace = addressSpace(space);
        requireAliasee(aliasee, targetSpace);
        return rememberValue(GlobalAlias::create(&ty, targetSpace, link, utf8(env, name), &aliasee, &owner));
    });
}

jlong JNICALL createIFunc(JNIEnv *env, jclass, jlong moduleId, jlong typeId, jint space,
                          jint kind, jstring name, jlong resolverId) {
    return guarded(env, [&] {
        auto &owner = module(moduleId);
        auto &ty = asType<FunctionType>(typeId);
        requireContext(owner.getContext(), ty.getContext());
        const auto link = linkage(kind);
        if (!GlobalIFunc::isValidLinkage(link))
            throw std::invalid_argument("Invalid LLVM ifunc linkage");
        auto &resolver = symbolOperand(resolverId, owner);
        const auto targetSpace = addressSpace(space);
        requireResolver(resolver, targetSpace);
        return rememberValue(GlobalIFunc::create(&ty, targetSpace, link, utf8(env, name), &resolver, &owner));
    });
}

jlong JNICALL aliasee(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<GlobalAlias>(id).getAliasee()); });
}

void JNICALL setAliasee(JNIEnv *env, jclass, jlong id, jlong candidateId) {
    guarded(env, [&] {
        auto &alias = asValue<GlobalAlias>(id);
        auto &candidate = symbolOperand(candidateId, *alias.getParent());
        requireAliasee(candidate, alias.getAddressSpace());
        rejectAliasCycle(alias, candidate);
        alias.setAliasee(&candidate);
    });
}

jlong JNICALL ifuncResolver(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return rememberValue(asValue<GlobalIFunc>(id).getResolver()); });
}

void JNICALL setIFuncResolver(JNIEnv *env, jclass, jlong id, jlong candidateId) {
    guarded(env, [&] {
        auto &symbol = asValue<GlobalIFunc>(id);
        auto &candidate = symbolOperand(candidateId, parentModule(symbol));
        requireResolver(candidate, symbol.getAddressSpace());
        symbol.setResolver(&candidate);
    });
}

jlong JNICALL namedValue(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] { return rememberValue(module(id).getNamedValue(utf8(env, name))); });
}

jlong JNICALL getOrInsertFunction(JNIEnv *env, jclass, jlong id, jstring name, jlong typeId) {
    return guarded(env, [&] {
        auto &owner = module(id);
        auto &signature = asType<FunctionType>(typeId);
        requireContext(owner.getContext(), signature.getContext());
        const auto symbol = utf8(env, name);
        if (symbol.empty())
            throw std::invalid_argument("An LLVM function declaration requires a name");
        if (auto *previous = owner.getNamedValue(symbol); previous && previous->getValueType() != &signature)
            throw std::invalid_argument("An LLVM symbol with a different type already uses this name");
        return rememberValue(owner.getOrInsertFunction(symbol, &signature).getCallee());
    });
}

jlongArray JNICALL moduleSymbols(JNIEnv *env, jclass, jlong id, jboolean ifuncs) {
    return guarded(env, [&] {
        std::vector<jlong> ids;
        auto &owner = module(id);
        if (ifuncs) {
            for (auto &symbol : owner.ifuncs()) ids.push_back(rememberValue(&symbol));
        } else {
            for (auto &symbol : owner.aliases()) ids.push_back(rememberValue(&symbol));
        }
        return toJavaLongArray(env, ids);
    });
}

jstring JNICALL moduleText(JNIEnv *env, jclass, jlong id, jint field) {
    return guarded(env, [&] {
        auto &owner = module(id);
        switch (field) {
        case 0: return toJavaString(env, owner.getSourceFileName());
        case 1: return toJavaString(env, owner.getModuleInlineAsm());
        default: throw std::invalid_argument("Unknown LLVM module text field");
        }
    });
}

void JNICALL setModuleText(JNIEnv *env, jclass, jlong id, jint field, jstring text) {
    guarded(env, [&] {
        auto &owner = module(id);
        if ((field == 4 || field == 5) && passPipelineUses(owner))
            throw std::logic_error("The target of an active LLVM pass pipeline cannot change");
        const auto content = utf8(env, text);
        switch (field) {
        case 0: owner.setSourceFileName(content); break;
        case 1: owner.setModuleInlineAsm(content); break;
        case 2: owner.appendModuleInlineAsm(content); break;
        case 3: owner.setModuleIdentifier(content); break;
        case 4: owner.setTargetTriple(Triple(content)); break;
        case 5: owner.setDataLayout(dataLayout(content)); break;
        default: throw std::invalid_argument("Unknown LLVM module text field");
        }
    });
}

void validateFlagBehavior(Module::ModFlagBehavior behavior, Metadata &value) {
    switch (behavior) {
    case Module::Require: {
        auto *pair = dyn_cast<MDNode>(&value);
        if (!pair || pair->getNumOperands() != 2 || !isa_and_nonnull<MDString>(pair->getOperand(0).get()) ||
            !pair->getOperand(1))
            throw std::invalid_argument("LLVM Require flags expect a named metadata pair");
        break;
    }
    case Module::Append:
    case Module::AppendUnique:
        if (!isa<MDNode>(value))
            throw std::invalid_argument("LLVM Append flags expect a metadata node");
        break;
    case Module::Max:
    case Module::Min: {
        const auto *constant = dyn_cast<ConstantAsMetadata>(&value);
        if (!constant || !isa<ConstantInt>(constant->getValue()))
            throw std::invalid_argument("LLVM Min and Max flags expect an integer");
        break;
    }
    default: break;
    }
}

std::optional<Module::ModFlagBehavior> existingFlagBehavior(const Module &owner, StringRef key) {
    auto *flags = owner.getModuleFlagsMetadata();
    if (!flags) return std::nullopt;
    std::optional<Module::ModFlagBehavior> result;
    for (auto *entry : flags->operands()) {
        Module::ModFlagBehavior behavior;
        if (!entry || entry->getNumOperands() != 3 || !entry->getOperand(2) ||
            !isa_and_nonnull<MDString>(entry->getOperand(1).get()) ||
            !entry->getOperand(0) ||
            !Module::isValidModFlagBehavior(entry->getOperand(0).get(), behavior))
            throw std::logic_error("Invalid LLVM module flags metadata");
        if (!result && cast<MDString>(entry->getOperand(1).get())->getString() == key)
            result = behavior;
    }
    return result;
}

void JNICALL setModuleFlag(JNIEnv *env, jclass, jlong id, jint behavior, jstring name,
                           jlong valueId, jint integer, jboolean replace) {
    guarded(env, [&] {
        auto &owner = module(id);
        if (behavior < Module::Error || behavior > Module::Min)
            throw std::invalid_argument("Unknown LLVM module flag behavior");
        const auto key = utf8(env, name);
        if (key.empty()) throw std::invalid_argument("An LLVM module flag requires a name");
        Metadata &value = valueId ? metadataForContext(owner.getContext(), valueId)
            : *ConstantAsMetadata::get(ConstantInt::get(Type::getInt32Ty(owner.getContext()),
                                                         static_cast<uint32_t>(integer)));
        auto mode = static_cast<Module::ModFlagBehavior>(behavior);
        if (replace)
            mode = existingFlagBehavior(owner, key).value_or(mode);
        validateFlagBehavior(mode, value);
        if (replace) owner.setModuleFlag(mode, key, &value);
        else owner.addModuleFlag(mode, key, &value);
    });
}

jlong JNICALL moduleFlag(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] {
        auto &owner = module(id);
        const auto key = utf8(env, name);
        existingFlagBehavior(owner, key);
        return rememberMetadata(owner.getContext(), owner.getModuleFlag(key));
    });
}

jlong JNICALL globalMetadata(JNIEnv *env, jclass, jlong id, jstring kind) {
    return guarded(env, [&] {
        auto &owner = asValue<GlobalObject>(id);
        return rememberMetadata(owner.getContext(), owner.getMetadata(utf8(env, kind)));
    });
}

void JNICALL setGlobalMetadata(JNIEnv *env, jclass, jlong id, jstring kind, jlong nodeId) {
    guarded(env, [&] {
        auto &owner = asValue<GlobalObject>(id);
        const auto name = utf8(env, kind);
        auto *node = nodeId ? dyn_cast<MDNode>(&metadataForContext(owner.getContext(), nodeId)) : nullptr;
        if (nodeId && !node)
            throw std::invalid_argument("LLVM global metadata attachments require a metadata node");
        const auto debugId = owner.getContext().getMDKindID(name);
        if (node && debugId == LLVMContext::MD_dbg) {
            const bool valid = (isa<Function>(owner) && isa<DISubprogram>(node)) ||
                               (isa<GlobalVariable>(owner) && isa<DIGlobalVariableExpression>(node));
            if (!valid)
                throw std::invalid_argument("Invalid LLVM debug attachment for this global object");
        }
        owner.setMetadata(debugId, node);
    });
}

jlong JNICALL constantCast(JNIEnv *env, jclass, jlong id, jlong typeId, jint operation) {
    return guarded(env, [&] {
        auto &input = asValue<Constant>(id);
        auto &destination = type(typeId);
        requireContext(input.getContext(), destination.getContext());
        Instruction::CastOps opcode;
        switch (operation) {
        case 0: opcode = Instruction::BitCast; break;
        case 1: opcode = Instruction::PtrToInt; break;
        case 2: opcode = Instruction::IntToPtr; break;
        case 3: opcode = Instruction::AddrSpaceCast; break;
        case 4: opcode = Instruction::Trunc; break;
        default: throw std::invalid_argument("Unknown LLVM constant cast");
        }
        if (!CastInst::castIsValid(opcode, input.getType(), &destination))
            throw std::invalid_argument("Invalid LLVM constant cast types");
        return rememberValue(ConstantExpr::getCast(opcode, &input, &destination));
    });
}

jlong JNICALL constantGep(JNIEnv *env, jclass, jlong typeId, jlong baseId, jlongArray indices, jint bits) {
    return guarded(env, [&] {
        auto &element = type(typeId);
        auto &base = asValue<Constant>(baseId);
        requireContext(element.getContext(), base.getContext());
        if (!element.isSized() || !base.getType()->isPtrOrPtrVectorTy())
            throw std::invalid_argument("An LLVM constant GEP requires a sized source element and a pointer");
        if (bits < 0 || bits > 7)
            throw std::invalid_argument("Unknown LLVM GEP flags");
        std::optional<ElementCount> lanes;
        auto checkLanes = [&](Type *part) {
            if (auto *vector = dyn_cast<VectorType>(part)) {
                const auto count = vector->getElementCount();
                if (lanes && *lanes != count) throw std::invalid_argument("Incompatible GEP vector lane counts");
                lanes = count;
            }
        };
        checkLanes(base.getType());
        std::vector<Constant *> values;
        for (auto id : longArray(env, indices)) {
            auto &index = asValue<Constant>(id);
            requireContext(element.getContext(), index.getContext());
            if (!index.getType()->isIntOrIntVectorTy())
                throw std::invalid_argument("LLVM constant GEP indices must be integers");
            checkLanes(index.getType());
            values.push_back(&index);
        }
        if (!GetElementPtrInst::getIndexedType(&element, values))
            throw std::invalid_argument("Invalid LLVM constant GEP indices");
        auto flags = GEPNoWrapFlags::none();
        if (bits & 1) flags |= GEPNoWrapFlags::inBounds();
        if (bits & 2) flags |= GEPNoWrapFlags::noUnsignedSignedWrap();
        if (bits & 4) flags |= GEPNoWrapFlags::noUnsignedWrap();
        return rememberValue(ConstantExpr::getGetElementPtr(&element, &base, values, flags));
    });
}
} // namespace

bool registerSymbols(JNIEnv *env) {
    static const JNINativeMethod methods[] = {
        IR_JNI_METHOD("layoutString", "(Ljava/lang/String;)Ljava/lang/String;", layoutString),
        IR_JNI_METHOD("layoutTypeSize", "(Ljava/lang/String;JI)[J", layoutTypeSize),
        IR_JNI_METHOD("layoutTypeAlign", "(Ljava/lang/String;JZ)J", layoutTypeAlign),
        IR_JNI_METHOD("layoutPointerWidth", "(Ljava/lang/String;II)I", layoutPointerWidth),
        IR_JNI_METHOD("layoutElementOffset", "(Ljava/lang/String;JI)[J", layoutElementOffset),
        IR_JNI_METHOD("layoutLittleEndian", "(Ljava/lang/String;)Z", layoutLittleEndian),
        IR_JNI_METHOD("structByName", "(JLjava/lang/String;)J", structByName),
        IR_JNI_METHOD("targetExtType", "(JLjava/lang/String;[J[J)J", targetExtType),
        IR_JNI_METHOD("targetExtName", "(J)Ljava/lang/String;", targetExtName),
        IR_JNI_METHOD("targetExtTypes", "(J)[J", targetExtTypes),
        IR_JNI_METHOD("targetExtInts", "(J)[J", targetExtInts),
        IR_JNI_METHOD("globalAddressSpace", "(J)I", globalAddressSpace),
        IR_JNI_METHOD("globalKind", "(JI)I", globalKind),
        IR_JNI_METHOD("setGlobalKind", "(JII)V", setGlobalKind),
        IR_JNI_METHOD("globalBoolean", "(JI)Z", globalBoolean),
        IR_JNI_METHOD("setGlobalBoolean", "(JIZ)V", setGlobalBoolean),
        IR_JNI_METHOD("globalAlignment", "(J)J", globalAlignment),
        IR_JNI_METHOD("setGlobalAlignment", "(JJ)V", setGlobalAlignment),
        IR_JNI_METHOD("globalSection", "(J)Ljava/lang/String;", globalSection),
        IR_JNI_METHOD("setGlobalSection", "(JLjava/lang/String;)V", setGlobalSection),
        IR_JNI_METHOD("createGlobal", "(JJZIJLjava/lang/String;I)J", createGlobal),
        IR_JNI_METHOD("moduleComdat", "(JLjava/lang/String;Z)Z", moduleComdat),
        IR_JNI_METHOD("globalModule", "(J)J", globalModule),
        IR_JNI_METHOD("globalComdat", "(J)Ljava/lang/String;", globalComdat),
        IR_JNI_METHOD("setGlobalComdat", "(JJLjava/lang/String;)V", setGlobalComdat),
        IR_JNI_METHOD("comdatSelection", "(JLjava/lang/String;)I", comdatSelection),
        IR_JNI_METHOD("setComdatSelection", "(JLjava/lang/String;I)V", setComdatSelection),
        IR_JNI_METHOD("comdatUsers", "(JLjava/lang/String;)[J", comdatUsers),
        IR_JNI_METHOD("createAlias", "(JJIILjava/lang/String;J)J", createAlias),
        IR_JNI_METHOD("createIFunc", "(JJIILjava/lang/String;J)J", createIFunc),
        IR_JNI_METHOD("aliasee", "(J)J", aliasee),
        IR_JNI_METHOD("setAliasee", "(JJ)V", setAliasee),
        IR_JNI_METHOD("ifuncResolver", "(J)J", ifuncResolver),
        IR_JNI_METHOD("setIFuncResolver", "(JJ)V", setIFuncResolver),
        IR_JNI_METHOD("namedValue", "(JLjava/lang/String;)J", namedValue),
        IR_JNI_METHOD("getOrInsertFunction", "(JLjava/lang/String;J)J", getOrInsertFunction),
        IR_JNI_METHOD("moduleSymbols", "(JZ)[J", moduleSymbols),
        IR_JNI_METHOD("moduleText", "(JI)Ljava/lang/String;", moduleText),
        IR_JNI_METHOD("setModuleText", "(JILjava/lang/String;)V", setModuleText),
        IR_JNI_METHOD("setModuleFlag", "(JILjava/lang/String;JIZ)V", setModuleFlag),
        IR_JNI_METHOD("moduleFlag", "(JLjava/lang/String;)J", moduleFlag),
        IR_JNI_METHOD("globalMetadata", "(JLjava/lang/String;)J", globalMetadata),
        IR_JNI_METHOD("setGlobalMetadata", "(JLjava/lang/String;J)V", setGlobalMetadata),
        IR_JNI_METHOD("constantCast", "(JJI)J", constantCast),
        IR_JNI_METHOD("constantGep", "(JJ[JI)J", constantGep),
    };
    return registerMethods(env, "gd/script/justclang/llvm/SymbolsNative", methods, std::size(methods));
}
} // namespace justclang::ir
