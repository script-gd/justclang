// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/BinaryFormat/Dwarf.h>
#include <llvm/IR/DIBuilder.h>
#include <llvm/IR/DebugInfoMetadata.h>
#include <llvm/IR/Module.h>
#include <algorithm>
#include <limits>
#include <unordered_map>
#include <unordered_set>

namespace justclang::ir {

// Implemented by the shared metadata/IR builder registries.
jlong rememberMetadata(llvm::LLVMContext &, llvm::Metadata *);
llvm::Metadata &metadataForContext(llvm::LLVMContext &, jlong);
llvm::IRBuilder<> &builderState(jlong);

namespace {

struct DebugBuilderEntry {
    jlong id;
    std::unique_ptr<llvm::DIBuilder> builder;
    llvm::DICompileUnit *unit = nullptr;
    bool finalized = false;
    std::unordered_set<llvm::DISubprogram *> finalizedSubprograms;
};

struct DebugBuilders {
    jlong next = 1;
    std::unordered_map<llvm::Module *, DebugBuilderEntry> entries;
};

// Created during the first JNI call. It is destroyed before the main handle
// registry, which was initialized when the library was loaded.
DebugBuilders &debugBuilders() {
    static DebugBuilders builders;
    return builders;
}

DebugBuilderEntry &lookup(llvm::Module &m, jlong id, bool active = true) {
    auto &entries = debugBuilders().entries;
    auto found = entries.find(&m);
    if (found == entries.end() || found->second.id != id)
        throw std::logic_error("LLVM DIBuilder is closed");
    if (active && found->second.finalized)
        throw std::logic_error("LLVM DIBuilder has been finalized");
    return found->second;
}

llvm::DIBuilder &di(llvm::Module &m, jlong id) {
    return *lookup(m, id).builder;
}

bool hasCompileUnit(llvm::Module &m, const llvm::DICompileUnit *unit) {
    if (auto *units = m.getNamedMetadata("llvm.dbg.cu"))
        for (const auto *entry : units->operands())
            if (entry == unit) return true;
    return false;
}

template <typename T>
T *metadataAs(llvm::LLVMContext &ctx, jlong id, bool nullable = false) {
    if (id == 0 && nullable) return nullptr;
    auto *result = llvm::dyn_cast<T>(&metadataForContext(ctx, id));
    if (!result) throw std::invalid_argument("Unexpected LLVM debug metadata kind");
    return result;
}

unsigned number(jint value, const char *message) {
    if (value < 0) throw std::invalid_argument(message);
    return static_cast<unsigned>(value);
}

uint64_t sizeBits(jlong value) {
    if (value < 0) throw std::invalid_argument("Debug size and offset must be nonnegative");
    return static_cast<uint64_t>(value);
}

unsigned column(jint value) {
    if (value < 0 || value > 65535) throw std::invalid_argument("Invalid LLVM debug column");
    return static_cast<unsigned>(value);
}

jlong JNICALL openBuilder(JNIEnv *env, jclass, jlong moduleId, jlong unitId) {
    return guarded(env, [&]() -> jlong {
        auto &m = module(moduleId);
        auto &builders = debugBuilders();
        if (builders.entries.find(&m) != builders.entries.end())
            throw std::logic_error("The module already has an LLVM DIBuilder");
        auto *unit = metadataAs<llvm::DICompileUnit>(m.getContext(), unitId, true);
        if (unit && !hasCompileUnit(m, unit))
            throw std::invalid_argument("Compile unit does not belong to the module");
        if (builders.next == std::numeric_limits<jlong>::max())
            throw std::overflow_error("LLVM DIBuilder handle space exhausted");
        const auto id = builders.next++;
        builders.entries.emplace(&m, DebugBuilderEntry{
            id, std::make_unique<llvm::DIBuilder>(m, true, unit), unit, false, {}});
        return id;
    });
}

void finalize(DebugBuilderEntry &entry) {
    if (!entry.finalized) {
        if (entry.unit) entry.builder->finalize();
        entry.finalized = true;
    }
}

void JNICALL finalizeBuilder(JNIEnv *env, jclass, jlong moduleId, jlong id) {
    guarded(env, [&] { finalize(lookup(module(moduleId), id, false)); });
}

void JNICALL closeBuilder(JNIEnv *env, jclass, jlong id) {
    guarded(env, [&] {
        auto &entries = debugBuilders().entries;
        auto found = std::find_if(entries.begin(), entries.end(),
                                  [id](const auto &item) { return item.second.id == id; });
        if (found == entries.end()) return;
        finalize(found->second);
        entries.erase(found);
    });
}

void JNICALL finalizeSubprogram(JNIEnv *env, jclass, jlong moduleId, jlong id, jlong sp) {
    guarded(env, [&] {
        auto &m = module(moduleId);
        auto &entry = lookup(m, id);
        auto *subprogram = metadataAs<llvm::DISubprogram>(m.getContext(), sp);
        if (subprogram->getUnit() != entry.unit || !entry.unit)
            throw std::invalid_argument("Debug subprogram does not belong to the DIBuilder's compile unit");
        if (entry.finalizedSubprograms.insert(subprogram).second)
            entry.builder->finalizeSubprogram(subprogram);
    });
}

void JNICALL enableDwarf(JNIEnv *env, jclass, jlong moduleId, jlong id, jint version) {
    guarded(env, [&] {
        auto &m = module(moduleId);
        lookup(m, id);
        if (version < 2 || version > 5) throw std::invalid_argument("Expected DWARF version 2 through 5");
        m.setModuleFlag(llvm::Module::Warning, "Debug Info Version",
                        llvm::ConstantAsMetadata::get(llvm::ConstantInt::get(
                            llvm::Type::getInt32Ty(m.getContext()), llvm::DEBUG_METADATA_VERSION)));
        m.setModuleFlag(llvm::Module::Max, "Dwarf Version",
                        llvm::ConstantAsMetadata::get(llvm::ConstantInt::get(
                            llvm::Type::getInt32Ty(m.getContext()), version)));
    });
}

jlong JNICALL createFile(JNIEnv *env, jclass, jlong moduleId, jlong id,
                         jstring filename, jstring directory) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        return rememberMetadata(m.getContext(),
            di(m, id).createFile(utf8(env, filename), utf8(env, directory)));
    });
}

jlong JNICALL createCompileUnit(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                jint language, jlong file, jstring producer,
                                jboolean optimized, jstring flags, jint runtime,
                                jint emission) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &entry = lookup(m, id);
        auto &ctx = m.getContext();
        if (entry.unit) throw std::logic_error("An LLVM DIBuilder already has a compile unit");
        const auto languageCode = number(language, "Invalid DWARF language code");
        if (!((languageCode >= llvm::dwarf::DW_LANG_C89 && languageCode <= llvm::dwarf::DW_LANG_Metal) ||
              (languageCode >= llvm::dwarf::DW_LANG_lo_user && languageCode <= llvm::dwarf::DW_LANG_hi_user)))
            throw std::invalid_argument("Invalid DWARF language code");
        const auto emissionKind = number(emission, "Invalid LLVM debug emission kind");
        if (emissionKind > llvm::DICompileUnit::LastEmissionKind)
            throw std::invalid_argument("Invalid LLVM debug emission kind");
        entry.unit = entry.builder->createCompileUnit(
            languageCode, metadataAs<llvm::DIFile>(ctx, file),
            utf8(env, producer), optimized != JNI_FALSE, utf8(env, flags),
            number(runtime, "Invalid debug runtime version"), {},
            static_cast<llvm::DICompileUnit::DebugEmissionKind>(emissionKind));
        return rememberMetadata(ctx, entry.unit);
    });
}

jlong JNICALL createBasicType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                              jstring name, jlong size, jint encoding, jint flags) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        if (encoding < 0 || encoding > 255)
            throw std::invalid_argument("Invalid DWARF type encoding");
        const auto typeName = utf8(env, name);
        if (typeName.empty()) throw std::invalid_argument("An LLVM debug basic type requires a name");
        return rememberMetadata(m.getContext(), di(m, id).createBasicType(
            typeName, sizeBits(size), static_cast<unsigned>(encoding),
            static_cast<llvm::DINode::DIFlags>(flags)));
    });
}

jlong JNICALL createPointerType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                jlong pointee, jlong size, jint align, jint addressSpace,
                                jstring name) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        if (addressSpace < -1) throw std::invalid_argument("Invalid DWARF address space");
        std::optional<unsigned> dwarfAddressSpace;
        if (addressSpace >= 0) dwarfAddressSpace = static_cast<unsigned>(addressSpace);
        return rememberMetadata(ctx, di(m, id).createPointerType(
            metadataAs<llvm::DIType>(ctx, pointee, true), sizeBits(size),
            number(align, "Invalid debug type alignment"), dwarfAddressSpace, utf8(env, name)));
    });
}

jlong JNICALL createQualifiedType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                  jint tag, jlong base) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        switch (tag) {
        case llvm::dwarf::DW_TAG_const_type:
        case llvm::dwarf::DW_TAG_volatile_type:
        case llvm::dwarf::DW_TAG_restrict_type:
        case llvm::dwarf::DW_TAG_atomic_type:
            break;
        default:
            throw std::invalid_argument("Unknown DWARF type qualifier");
        }
        return rememberMetadata(ctx, di(m, id).createQualifiedType(
            static_cast<unsigned>(tag), metadataAs<llvm::DIType>(ctx, base, true)));
    });
}

jlong JNICALL createSubroutineType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                   jlongArray types, jint flags, jint callingConvention) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        std::vector<llvm::Metadata *> parameters;
        for (auto typeId : longArray(env, types)) {
            parameters.push_back(metadataAs<llvm::DIType>(ctx, typeId, true));
        }
        if (parameters.empty()) throw std::invalid_argument("Debug subroutine type needs a return type slot");
        auto &builder = di(m, id);
        return rememberMetadata(ctx, builder.createSubroutineType(
            builder.getOrCreateTypeArray(parameters), static_cast<llvm::DINode::DIFlags>(flags),
            number(callingConvention, "Invalid DWARF calling convention")));
    });
}

jlong JNICALL createMemberType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                               jlong scope, jstring name, jlong file, jint line,
                               jlong size, jint align, jlong offset, jint flags, jlong type) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        return rememberMetadata(ctx, di(m, id).createMemberType(
            metadataAs<llvm::DIScope>(ctx, scope), utf8(env, name),
            metadataAs<llvm::DIFile>(ctx, file, true), number(line, "Invalid debug member line"),
            sizeBits(size), number(align, "Invalid debug member alignment"), sizeBits(offset),
            static_cast<llvm::DINode::DIFlags>(flags), metadataAs<llvm::DIType>(ctx, type)));
    });
}

jlong JNICALL createStructType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                               jlong scope, jstring name, jlong file, jint line,
                               jlong size, jint align, jint flags, jlong derivedFrom,
                               jlongArray members, jstring identifier) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        std::vector<llvm::Metadata *> elements;
        for (auto member : longArray(env, members)) {
            elements.push_back(metadataAs<llvm::DINode>(ctx, member));
        }
        auto &builder = di(m, id);
        return rememberMetadata(ctx, builder.createStructType(
            metadataAs<llvm::DIScope>(ctx, scope), utf8(env, name),
            metadataAs<llvm::DIFile>(ctx, file, true), number(line, "Invalid debug struct line"),
            sizeBits(size), number(align, "Invalid debug struct alignment"),
            static_cast<llvm::DINode::DIFlags>(flags), metadataAs<llvm::DIType>(ctx, derivedFrom, true),
            builder.getOrCreateArray(elements), 0, nullptr, utf8(env, identifier)));
    });
}

jlong JNICALL createArrayType(JNIEnv *env, jclass, jlong moduleId, jlong id,
                              jlong size, jint align, jlong element, jlongArray dimensions,
                              jboolean vector) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        auto &builder = di(m, id);
        std::vector<llvm::Metadata *> ranges;
        for (auto length : longArray(env, dimensions)) {
            if (length < 0) throw std::invalid_argument("Debug array dimension must be nonnegative");
            ranges.push_back(builder.getOrCreateSubrange(0, static_cast<int64_t>(length)));
        }
        if (ranges.empty()) throw std::invalid_argument("Debug array needs at least one dimension");
        auto *type = metadataAs<llvm::DIType>(ctx, element);
        auto subscripts = builder.getOrCreateArray(ranges);
        const auto sizeInBits = sizeBits(size);
        const auto alignment = number(align, "Invalid debug array alignment");
        return rememberMetadata(ctx, vector ? builder.createVectorType(sizeInBits, alignment, type, subscripts)
                                            : builder.createArrayType(sizeInBits, alignment, type, subscripts));
    });
}

jlong JNICALL createFunction(JNIEnv *env, jclass, jlong moduleId, jlong id,
                             jlong scope, jstring name, jstring linkageName, jlong file,
                             jint line, jlong type, jint scopeLine, jint flags, jint spFlags) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        auto &entry = lookup(m, id);
        if ((spFlags & llvm::DISubprogram::SPFlagDefinition) && !entry.unit)
            throw std::logic_error("A debug function definition requires a compile unit");
        return rememberMetadata(ctx, entry.builder->createFunction(
            metadataAs<llvm::DIScope>(ctx, scope), utf8(env, name), utf8(env, linkageName),
            metadataAs<llvm::DIFile>(ctx, file, true), number(line, "Invalid debug function line"),
            metadataAs<llvm::DISubroutineType>(ctx, type), number(scopeLine, "Invalid debug scope line"),
            static_cast<llvm::DINode::DIFlags>(flags), static_cast<llvm::DISubprogram::DISPFlags>(spFlags)));
    });
}

jlong JNICALL createLexicalBlock(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                 jlong scope, jlong file, jint line, jint col) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        return rememberMetadata(ctx, di(m, id).createLexicalBlock(
            metadataAs<llvm::DILocalScope>(ctx, scope), metadataAs<llvm::DIFile>(ctx, file, true),
            number(line, "Invalid debug lexical block line"), column(col)));
    });
}

jlong JNICALL createLocalVariable(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                   jlong scope, jstring name, jint arg, jlong file,
                                   jint line, jlong type, jboolean preserve, jint flags,
                                   jint align) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        auto *localScope = metadataAs<llvm::DILocalScope>(ctx, scope);
        auto *fileNode = metadataAs<llvm::DIFile>(ctx, file, true);
        auto *typeNode = metadataAs<llvm::DIType>(ctx, type);
        auto &entry = lookup(m, id);
        auto *subprogram = localScope->getSubprogram();
        if (!entry.unit || !subprogram || subprogram->getUnit() != entry.unit)
            throw std::invalid_argument("Debug variable does not belong to the DIBuilder's compile unit");
        if (entry.finalizedSubprograms.count(subprogram))
            throw std::logic_error("LLVM debug subprogram has been finalized");
        const auto nameText = utf8(env, name);
        const auto lineNumber = number(line, "Invalid debug variable line");
        const auto nodeFlags = static_cast<llvm::DINode::DIFlags>(flags);
        if (arg < 0 || arg > 65535) throw std::invalid_argument("Invalid debug parameter index");
        return rememberMetadata(ctx, arg ? entry.builder->createParameterVariable(
            localScope, nameText, static_cast<unsigned>(arg), fileNode, lineNumber, typeNode, preserve, nodeFlags)
            : entry.builder->createAutoVariable(localScope, nameText, fileNode, lineNumber, typeNode,
                preserve, nodeFlags, number(align, "Invalid debug variable alignment")));
    });
}

jlong JNICALL createExpression(JNIEnv *env, jclass, jlong moduleId, jlong id, jlongArray operations) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        std::vector<uint64_t> codes;
        for (auto word : longArray(env, operations)) codes.push_back(static_cast<uint64_t>(word));
        auto *expression = di(m, id).createExpression(codes);
        if (!expression->isValid()) throw std::invalid_argument("Invalid LLVM debug expression");
        return rememberMetadata(m.getContext(), expression);
    });
}

jlong JNICALL createGlobalVariableExpression(JNIEnv *env, jclass, jlong moduleId, jlong id,
                                             jlong scope, jstring name, jstring linkageName,
                                             jlong file, jint line, jlong type, jboolean local,
                                             jboolean definition, jlong expression, jint align) {
    return guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        auto &entry = lookup(m, id);
        if (!entry.unit) throw std::logic_error("Debug global variable requires a compile unit");
        auto *globalScope = metadataAs<llvm::DIScope>(ctx, scope);
        if (auto *composite = llvm::dyn_cast<llvm::DICompositeType>(globalScope);
            composite && !composite->getIdentifier().empty())
            throw std::invalid_argument("Debug global variable scope cannot be an identified composite type");
        return rememberMetadata(ctx, entry.builder->createGlobalVariableExpression(
            globalScope, utf8(env, name), utf8(env, linkageName),
            metadataAs<llvm::DIFile>(ctx, file, true), number(line, "Invalid debug global variable line"),
            metadataAs<llvm::DIType>(ctx, type), local, definition,
            metadataAs<llvm::DIExpression>(ctx, expression, true), nullptr, nullptr,
            number(align, "Invalid debug global variable alignment")));
    });
}

void JNICALL addGlobalDebugInfo(JNIEnv *env, jclass, jlong moduleId, jlong builderId,
                               jlong valueId, jlong metadataId) {
    guarded(env, [&] {
        auto &m = module(moduleId);
        lookup(m, builderId, false);
        auto &global = asValue<llvm::GlobalVariable>(valueId);
        if (global.getParent() != &m)
            throw std::invalid_argument("Debug global variable does not belong to the DIBuilder module");
        global.addDebugInfo(metadataAs<llvm::DIGlobalVariableExpression>(global.getContext(), metadataId));
    });
}

jlong JNICALL createLocation(JNIEnv *env, jclass, jlong contextId, jint line, jint col,
                              jlong scope, jlong inlinedAt, jboolean implicitCode) {
    return guarded(env, [&] {
        auto &ctx = context(contextId);
        return rememberMetadata(ctx, llvm::DILocation::get(
            ctx, number(line, "Invalid debug line"), column(col),
            metadataAs<llvm::DILocalScope>(ctx, scope), metadataAs<llvm::DILocation>(ctx, inlinedAt, true),
            implicitCode != JNI_FALSE));
    });
}

jint JNICALL locationLine(JNIEnv *env, jclass, jlong contextId, jlong id) {
    return guarded(env, [&]() -> jint {
        auto line = metadataAs<llvm::DILocation>(context(contextId), id)->getLine();
        if (line > static_cast<unsigned>(std::numeric_limits<jint>::max()))
            throw std::out_of_range("LLVM debug line exceeds the Java int range");
        return static_cast<jint>(line);
    });
}

jint JNICALL locationColumn(JNIEnv *env, jclass, jlong contextId, jlong id) {
    return guarded(env, [&]() -> jint {
        return static_cast<jint>(metadataAs<llvm::DILocation>(context(contextId), id)->getColumn());
    });
}

jlong JNICALL locationScope(JNIEnv *env, jclass, jlong contextId, jlong id) {
    return guarded(env, [&] {
        auto &ctx = context(contextId);
        return rememberMetadata(ctx, metadataAs<llvm::DILocation>(ctx, id)->getScope());
    });
}

jlong JNICALL locationInlinedAt(JNIEnv *env, jclass, jlong contextId, jlong id) {
    return guarded(env, [&] {
        auto &ctx = context(contextId);
        return rememberMetadata(ctx, metadataAs<llvm::DILocation>(ctx, id)->getInlinedAt());
    });
}

jboolean JNICALL locationImplicit(JNIEnv *env, jclass, jlong contextId, jlong id) {
    return guarded(env, [&]() -> jboolean {
        return metadataAs<llvm::DILocation>(context(contextId), id)->isImplicitCode() ? JNI_TRUE : JNI_FALSE;
    });
}

jstring JNICALL filePath(JNIEnv *env, jclass, jlong contextId, jlong id, jboolean directory) {
    return guarded(env, [&] {
        auto *file = metadataAs<llvm::DIFile>(context(contextId), id);
        return toJavaString(env, (directory ? file->getDirectory() : file->getFilename()).str());
    });
}

jlong JNICALL getSubprogram(JNIEnv *env, jclass, jlong functionId) {
    return guarded(env, [&] {
        auto &function = asValue<llvm::Function>(functionId);
        return rememberMetadata(function.getContext(), function.getSubprogram());
    });
}

void JNICALL setSubprogram(JNIEnv *env, jclass, jlong functionId, jlong subprogramId) {
    guarded(env, [&] {
        auto &function = asValue<llvm::Function>(functionId);
        auto *subprogram = metadataAs<llvm::DISubprogram>(function.getContext(), subprogramId, true);
        if (subprogram && subprogram->isDefinition()
            && (!function.getParent() || !hasCompileUnit(*function.getParent(), subprogram->getUnit())))
            throw std::invalid_argument("Debug subprogram does not belong to the function module");
        function.setSubprogram(subprogram);
    });
}

void JNICALL setCurrentDebugLocation(JNIEnv *env, jclass, jlong builderId, jlong locationId) {
    guarded(env, [&] {
        auto &builder = builderState(builderId);
        builder.SetCurrentDebugLocation(metadataAs<llvm::DILocation>(builder.getContext(), locationId, true));
    });
}

jlong JNICALL getCurrentDebugLocation(JNIEnv *env, jclass, jlong builderId) {
    return guarded(env, [&] {
        auto &builder = builderState(builderId);
        return rememberMetadata(builder.getContext(), builder.getCurrentDebugLocation().get());
    });
}

void JNICALL insertVariableRecord(JNIEnv *env, jclass, jlong moduleId, jlong id, jlong valueId,
                                  jlong variableId, jlong expressionId, jlong locationId,
                                  jlong positionId, jboolean declare) {
    guarded(env, [&] {
        auto &m = module(moduleId);
        auto &ctx = m.getContext();
        auto &builder = di(m, id);
        auto &position = value(positionId);
        auto *block = llvm::dyn_cast<llvm::BasicBlock>(&position);
        auto *instruction = llvm::dyn_cast<llvm::Instruction>(&position);
        if (instruction) block = instruction->getParent();
        if (!block || !block->getParent() || block->getParent()->getParent() != &m)
            throw std::invalid_argument("Debug record insertion point does not belong to the module");
        if (instruction && llvm::isa<llvm::PHINode>(instruction))
            throw std::invalid_argument("A debug record cannot be inserted before a PHI");
        auto &input = value(valueId);
        requireCompatibleOperand(*block, input);
        if ((declare && !input.getType()->isPointerTy()) || input.getType()->isVoidTy() ||
            input.getType()->isLabelTy() || input.getType()->isMetadataTy() || input.getType()->isTokenTy())
            throw std::invalid_argument("Invalid value for LLVM debug variable record");
        auto *variable = metadataAs<llvm::DILocalVariable>(ctx, variableId);
        auto *expression = metadataAs<llvm::DIExpression>(ctx, expressionId);
        auto *location = metadataAs<llvm::DILocation>(ctx, locationId);
        if (!variable->isValidLocationForIntrinsic(location))
            throw std::invalid_argument("Debug variable and location have incompatible scopes");
        auto *outerLocation = location;
        while (outerLocation->getInlinedAt()) outerLocation = outerLocation->getInlinedAt();
        if (outerLocation->getScope()->getSubprogram() != block->getParent()->getSubprogram())
            throw std::invalid_argument("Debug location does not describe the insertion function");
        auto at = instruction ? instruction->getIterator() : block->end();
        if (!instruction) {
            if (auto *terminator = block->getTerminator()) at = terminator->getIterator();
        }
        if (declare)
            builder.insertDeclare(&input, variable, expression, location, at);
        else
            builder.insertDbgValueIntrinsic(&input, variable, expression, location, at);
    });
}

} // namespace

void eraseDebugBuilder(llvm::Module &module) noexcept {
    debugBuilders().entries.erase(&module);
}

jint debugMetadataKind(const llvm::Metadata &metadata) {
    if (llvm::isa<llvm::DIFile>(metadata)) return 4;
    if (llvm::isa<llvm::DICompileUnit>(metadata)) return 5;
    if (llvm::isa<llvm::DISubprogram>(metadata)) return 6;
    if (llvm::isa<llvm::DILexicalBlock>(metadata)) return 7;
    if (llvm::isa<llvm::DIBasicType>(metadata)) return 8;
    if (llvm::isa<llvm::DIDerivedType>(metadata)) return 9;
    if (llvm::isa<llvm::DICompositeType>(metadata)) return 10;
    if (llvm::isa<llvm::DISubroutineType>(metadata)) return 11;
    if (llvm::isa<llvm::DILocalVariable>(metadata)) return 12;
    if (llvm::isa<llvm::DIExpression>(metadata)) return 13;
    if (llvm::isa<llvm::DILocation>(metadata)) return 14;
    if (llvm::isa<llvm::DILocalScope>(metadata)) return 17;
    if (llvm::isa<llvm::DIType>(metadata)) return 18;
    if (llvm::isa<llvm::DIScope>(metadata)) return 16;
    if (llvm::isa<llvm::DINode>(metadata)) return 15;
    if (llvm::isa<llvm::DIGlobalVariableExpression>(metadata)) return 19;
    return 0;
}

bool registerDebug(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("openBuilder", "(JJ)J", openBuilder),
        IR_JNI_METHOD("finalizeBuilder", "(JJ)V", finalizeBuilder),
        IR_JNI_METHOD("closeBuilder", "(J)V", closeBuilder),
        IR_JNI_METHOD("finalizeSubprogram", "(JJJ)V", finalizeSubprogram),
        IR_JNI_METHOD("enableDwarf", "(JJI)V", enableDwarf),
        IR_JNI_METHOD("createFile", "(JJLjava/lang/String;Ljava/lang/String;)J", createFile),
        IR_JNI_METHOD("createCompileUnit", "(JJIJLjava/lang/String;ZLjava/lang/String;II)J", createCompileUnit),
        IR_JNI_METHOD("createBasicType", "(JJLjava/lang/String;JII)J", createBasicType),
        IR_JNI_METHOD("createPointerType", "(JJJJIILjava/lang/String;)J", createPointerType),
        IR_JNI_METHOD("createQualifiedType", "(JJIJ)J", createQualifiedType),
        IR_JNI_METHOD("createSubroutineType", "(JJ[JII)J", createSubroutineType),
        IR_JNI_METHOD("createMemberType", "(JJJLjava/lang/String;JIJIJIJ)J", createMemberType),
        IR_JNI_METHOD("createStructType", "(JJJLjava/lang/String;JIJIIJ[JLjava/lang/String;)J", createStructType),
        IR_JNI_METHOD("createArrayType", "(JJJIJ[JZ)J", createArrayType),
        IR_JNI_METHOD("createFunction", "(JJJLjava/lang/String;Ljava/lang/String;JIJIII)J", createFunction),
        IR_JNI_METHOD("createLexicalBlock", "(JJJJII)J", createLexicalBlock),
        IR_JNI_METHOD("createLocalVariable", "(JJJLjava/lang/String;IJIJZII)J", createLocalVariable),
        IR_JNI_METHOD("createExpression", "(JJ[J)J", createExpression),
        IR_JNI_METHOD("createGlobalVariableExpression", "(JJJLjava/lang/String;Ljava/lang/String;JIJZZJI)J", createGlobalVariableExpression),
        IR_JNI_METHOD("addGlobalDebugInfo", "(JJJJ)V", addGlobalDebugInfo),
        IR_JNI_METHOD("createLocation", "(JIIJJZ)J", createLocation),
        IR_JNI_METHOD("locationLine", "(JJ)I", locationLine),
        IR_JNI_METHOD("locationColumn", "(JJ)I", locationColumn),
        IR_JNI_METHOD("locationScope", "(JJ)J", locationScope),
        IR_JNI_METHOD("locationInlinedAt", "(JJ)J", locationInlinedAt),
        IR_JNI_METHOD("locationImplicit", "(JJ)Z", locationImplicit),
        IR_JNI_METHOD("filePath", "(JJZ)Ljava/lang/String;", filePath),
        IR_JNI_METHOD("getSubprogram", "(J)J", getSubprogram),
        IR_JNI_METHOD("setSubprogram", "(JJ)V", setSubprogram),
        IR_JNI_METHOD("setCurrentDebugLocation", "(JJ)V", setCurrentDebugLocation),
        IR_JNI_METHOD("getCurrentDebugLocation", "(J)J", getCurrentDebugLocation),
        IR_JNI_METHOD("insertVariableRecord", "(JJJJJJJZ)V", insertVariableRecord),
    };
    return registerMethods(env, "gd/script/justclang/llvm/DebugNative", methods, std::size(methods));
}

} // namespace justclang::ir
