// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/IR/Attributes.h>
#include <llvm/IR/ConstantRange.h>
#include <llvm/IR/DebugInfoMetadata.h>
#include <llvm/IR/Metadata.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/TrackingMDRef.h>
#include <llvm/Support/MathExtras.h>
#include <llvm/Support/ModRef.h>
#include <iterator>
#include <limits>
#include <optional>
#include <unordered_map>

namespace justclang::ir {
namespace {

struct MetadataEntry {
    llvm::LLVMContext *owner;
    llvm::Metadata *original;
    llvm::TrackingMDRef reference;
};

struct AttributeEntry {
    llvm::LLVMContext *owner;
    llvm::Attribute attribute;
};

struct MetadataRegistry {
    jlong next = 1;
    std::unordered_map<jlong, MetadataEntry> metadata;
    std::unordered_map<jlong, AttributeEntry> attributes;
    std::unordered_map<llvm::Metadata *, jlong> metadataIds;
    std::unordered_map<void *, jlong> attributeIds;

    jlong newHandle() {
        if (next == std::numeric_limits<jlong>::max())
            throw std::logic_error("LLVM metadata handle space exhausted");
        return next++;
    }
};

MetadataRegistry &registry() {
    static MetadataRegistry state;
    return state;
}

jlong remember(llvm::LLVMContext &owner, llvm::Metadata *node) {
    if (!node) return 0;
    auto &state = registry();
    auto current = state.metadataIds.find(node);
    if (current != state.metadataIds.end() &&
        state.metadata.at(current->second).reference.get() == node)
        return current->second;
    jlong id = state.newHandle();
    state.metadata.emplace(id, MetadataEntry{&owner, node, llvm::TrackingMDRef(node)});
    state.metadataIds[node] = id;
    return id;
}

jlong remember(llvm::LLVMContext &owner, llvm::Attribute attribute) {
    if (!attribute.isValid()) return 0;
    auto &state = registry();
    auto current = state.attributeIds.find(attribute.getRawPointer());
    if (current != state.attributeIds.end()) return current->second;
    jlong id = state.newHandle();
    state.attributes.emplace(id, AttributeEntry{&owner, attribute});
    state.attributeIds.emplace(attribute.getRawPointer(), id);
    return id;
}

MetadataEntry &metadata(jlong id) {
    auto &entries = registry().metadata;
    auto it = entries.find(id);
    if (it == entries.end() || !it->second.reference)
        throw std::logic_error("LLVM metadata has been invalidated");
    return it->second;
}

AttributeEntry &attribute(jlong id) {
    auto &entries = registry().attributes;
    auto it = entries.find(id);
    if (it == entries.end()) throw std::logic_error("LLVM attribute has been invalidated");
    return it->second;
}

template <typename T>
T &asMetadata(const MetadataEntry &entry) {
    auto *node = llvm::dyn_cast<T>(entry.reference.get());
    if (!node) throw std::invalid_argument("Unexpected LLVM metadata kind");
    return *node;
}

void requireOwner(const llvm::LLVMContext &owner, const llvm::LLVMContext *expected) {
    if (&owner != expected) throw std::invalid_argument("LLVM objects belong to different contexts");
}

llvm::NamedMDNode &named(llvm::Module &owner, llvm::StringRef name) {
    auto *node = owner.getNamedMetadata(name);
    if (!node) throw std::logic_error("LLVM named metadata has been removed");
    return *node;
}

jint JNICALL kind(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&]() -> jint {
        auto *node = metadata(id).reference.get();
        if (llvm::isa<llvm::MDString>(node)) return 1;
        if (auto debug = debugMetadataKind(*node); debug != 0) return debug;
        if (llvm::isa<llvm::MDNode>(node)) return 2;
        if (llvm::isa<llvm::ValueAsMetadata>(node)) return 3;
        return 0;
    });
}

jlong JNICALL getString(JNIEnv *env, jclass, jlong contextId, jstring value) {
    return guarded(env, [&] {
        auto &owner = context(contextId);
        return remember(owner, llvm::MDString::get(owner, utf8(env, value)));
    });
}

jstring JNICALL stringValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        return toJavaString(env, asMetadata<llvm::MDString>(metadata(id)).getString().str());
    });
}

jlong JNICALL getNode(JNIEnv *env, jclass, jlong contextId, jlongArray ids, jboolean distinct) {
    return guarded(env, [&] {
        auto &owner = context(contextId);
        std::vector<llvm::Metadata *> operands;
        for (auto id : longArray(env, ids)) {
            if (id == 0) {
                operands.push_back(nullptr);
            } else {
                auto &entry = metadata(id);
                requireOwner(owner, entry.owner);
                operands.push_back(entry.reference.get());
            }
        }
        return remember(owner, distinct ? llvm::MDNode::getDistinct(owner, operands)
                                        : llvm::MDNode::get(owner, operands));
    });
}

jlongArray JNICALL nodeOperands(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &entry = metadata(id);
        auto &owner = *entry.owner;
        auto &node = asMetadata<llvm::MDNode>(entry);
        std::vector<jlong> result;
        for (auto &operand : node.operands())
            result.push_back(remember(owner, operand.get()));
        return toJavaLongArray(env, result);
    });
}

jlong JNICALL wrapValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &wrapped = value(id);
        if (wrapped.getType()->isVoidTy() || wrapped.getType()->isLabelTy() ||
            wrapped.getType()->isMetadataTy())
            throw std::invalid_argument("LLVM value cannot be used as metadata");
        return remember(wrapped.getContext(), llvm::ValueAsMetadata::get(&wrapped));
    });
}

jlong JNICALL unwrapValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        return rememberValue(asMetadata<llvm::ValueAsMetadata>(metadata(id)).getValue());
    });
}

jlong JNICALL metadataAsValue(JNIEnv *env, jclass, jlong contextId, jlong id) {
    return guarded(env, [&] {
        auto &owner = context(contextId);
        auto &node = metadataForContext(owner, id);
        return rememberValue(llvm::MetadataAsValue::get(owner, &node));
    });
}

jlong JNICALL unwrapMetadata(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto &wrapped = asValue<llvm::MetadataAsValue>(id);
        return rememberMetadata(wrapped.getContext(), wrapped.getMetadata());
    });
}

jlong JNICALL getAttachment(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] {
        auto &instruction = asValue<llvm::Instruction>(id);
        return remember(instruction.getContext(), instruction.getMetadata(utf8(env, name)));
    });
}

void JNICALL setAttachment(JNIEnv *env, jclass, jlong id, jstring name, jlong nodeId) {
    guarded(env, [&] {
        auto &instruction = asValue<llvm::Instruction>(id);
        auto kindName = utf8(env, name);
        llvm::MDNode *node = nullptr;
        if (nodeId != 0) {
            auto &entry = metadata(nodeId);
            requireOwner(instruction.getContext(), entry.owner);
            node = &asMetadata<llvm::MDNode>(entry);
            if (kindName == "dbg" && !llvm::isa<llvm::DILocation>(node))
                throw std::invalid_argument("LLVM dbg metadata must be a DILocation");
        }
        instruction.setMetadata(kindName, node);
    });
}

jboolean JNICALL namedLookup(JNIEnv *env, jclass, jlong id, jstring name, jboolean create) {
    return guarded(env, [&]() -> jboolean {
        auto &owner = module(id);
        auto key = utf8(env, name);
        if (key.empty()) throw std::invalid_argument("LLVM named metadata requires a name");
        return create ? owner.getOrInsertNamedMetadata(key) != nullptr
                      : owner.getNamedMetadata(key) != nullptr;
    });
}

void JNICALL namedAddOperand(JNIEnv *env, jclass, jlong id, jstring name, jlong nodeId) {
    guarded(env, [&] {
        auto &owner = module(id);
        auto &entry = metadata(nodeId);
        requireOwner(owner.getContext(), entry.owner);
        named(owner, utf8(env, name)).addOperand(&asMetadata<llvm::MDNode>(entry));
    });
}

jlongArray JNICALL namedOperands(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] {
        auto &owner = module(id);
        auto &node = named(owner, utf8(env, name));
        std::vector<jlong> result;
        for (auto *operand : node.operands())
            result.push_back(remember(owner.getContext(), operand));
        return toJavaLongArray(env, result);
    });
}

jlong JNICALL enumAttribute(JNIEnv *env, jclass, jlong id, jstring name) {
    return guarded(env, [&] {
        auto &owner = context(id);
        auto kind = llvm::Attribute::getAttrKindFromName(utf8(env, name));
        if (!llvm::Attribute::isEnumAttrKind(kind))
            throw std::invalid_argument("Expected an LLVM enum attribute");
        return remember(owner, llvm::Attribute::get(owner, kind));
    });
}

jlong JNICALL stringAttribute(JNIEnv *env, jclass, jlong id, jstring name, jstring value) {
    return guarded(env, [&] {
        auto &owner = context(id);
        auto key = utf8(env, name);
        if (key.empty()) throw std::invalid_argument("LLVM attribute requires a name");
        return remember(owner, llvm::Attribute::get(owner, key, utf8(env, value)));
    });
}

jlong JNICALL typeAttribute(JNIEnv *env, jclass, jlong id, jstring name, jlong typeId) {
    return guarded(env, [&] {
        auto &owner = context(id);
        auto &attributeType = type(typeId);
        requireOwner(attributeType.getContext(), &owner);
        auto kind = llvm::Attribute::getAttrKindFromName(utf8(env, name));
        if (!llvm::Attribute::isTypeAttrKind(kind))
            throw std::invalid_argument("Expected an LLVM type attribute");
        return remember(owner, llvm::Attribute::get(owner, kind, &attributeType));
    });
}

jlong JNICALL intAttribute(JNIEnv *env, jclass, jlong id, jstring name, jlong value) {
    return guarded(env, [&] {
        auto &owner = context(id);
        auto kind = llvm::Attribute::getAttrKindFromName(utf8(env, name));
        if (value < 0) throw std::invalid_argument("LLVM integer attribute must be non-negative");
        auto integer = static_cast<uint64_t>(value);
        switch (kind) {
        case llvm::Attribute::Alignment:
        case llvm::Attribute::StackAlignment:
            if (!llvm::isPowerOf2_64(integer) || integer > llvm::Value::MaximumAlignment)
                throw std::invalid_argument("LLVM alignment must be a supported power of two");
            break;
        case llvm::Attribute::Dereferenceable:
        case llvm::Attribute::DereferenceableOrNull:
            if (integer == 0) throw std::invalid_argument("LLVM dereferenceable attribute requires a positive size");
            break;
        case llvm::Attribute::NoFPClass:
            if (integer == 0 || integer > 0x3ff)
                throw std::invalid_argument("Unknown LLVM floating-point class flags");
            break;
        case llvm::Attribute::UWTable:
            if (integer < 1 || integer > 2)
                throw std::invalid_argument("LLVM unwind table kind must be 1 (sync) or 2 (async)");
            break;
        default:
            throw std::invalid_argument("Use a typed factory for this LLVM attribute");
        }
        return remember(owner, llvm::Attribute::get(owner, kind, integer));
    });
}

jlong JNICALL memoryAttribute(JNIEnv *env, jclass, jlong id, jint arguments, jint inaccessible, jint other) {
    return guarded(env, [&] {
        auto &owner = context(id);
        auto access = [](jint value) {
            if (value < 0 || value > 3) throw std::invalid_argument("Unknown LLVM memory effect");
            return static_cast<llvm::ModRefInfo>(value);
        };
        auto effects = llvm::MemoryEffects::none()
                           .getWithModRef(llvm::IRMemLocation::ArgMem, access(arguments))
                           .getWithModRef(llvm::IRMemLocation::InaccessibleMem, access(inaccessible))
                           .getWithModRef(llvm::IRMemLocation::Other, access(other));
        return remember(owner, llvm::Attribute::getWithMemoryEffects(owner, effects));
    });
}

jlong JNICALL rangeAttribute(JNIEnv *env, jclass, jlong lowerId, jlong upperId) {
    return guarded(env, [&] {
        auto &lower = asValue<llvm::ConstantInt>(lowerId);
        auto &upper = asValue<llvm::ConstantInt>(upperId);
        if (lower.getType() != upper.getType() || lower.getValue() == upper.getValue())
            throw std::invalid_argument("LLVM range requires distinct bounds of the same integer type");
        auto &owner = lower.getContext();
        return remember(owner, llvm::Attribute::get(owner, llvm::Attribute::Range,
                                                     llvm::ConstantRange(lower.getValue(), upper.getValue())));
    });
}

jlong JNICALL allocSizeAttribute(JNIEnv *env, jclass, jlong id, jint elementSize, jint elementCount) {
    return guarded(env, [&] {
        auto &owner = context(id);
        if (elementSize < 0 || elementCount < -1 || (elementSize == 0 && elementCount == 0))
            throw std::invalid_argument("Invalid LLVM allocsize parameter indices");
        std::optional<unsigned> count;
        if (elementCount >= 0) count = static_cast<unsigned>(elementCount);
        return remember(owner, llvm::Attribute::getWithAllocSizeArgs(owner, static_cast<unsigned>(elementSize), count));
    });
}

jlong JNICALL vscaleRangeAttribute(JNIEnv *env, jclass, jlong id, jint minimum, jint maximum) {
    return guarded(env, [&] {
        auto &owner = context(id);
        if (minimum <= 0 || maximum < 0 || (maximum != 0 && maximum < minimum))
            throw std::invalid_argument("Invalid LLVM vscale range");
        return remember(owner, llvm::Attribute::getWithVScaleRangeArgs(
                                  owner, static_cast<unsigned>(minimum), static_cast<unsigned>(maximum)));
    });
}

jstring JNICALL attributeName(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto attr = attribute(id).attribute;
        auto name = attr.isStringAttribute() ? attr.getKindAsString()
                                            : llvm::Attribute::getNameFromAttrKind(attr.getKindAsEnum());
        return toJavaString(env, name.str());
    });
}

jstring JNICALL attributePrint(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, attribute(id).attribute.getAsString()); });
}

jlong JNICALL attributeIntValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto attr = attribute(id).attribute;
        if (!attr.isIntAttribute()) throw std::invalid_argument("Expected an LLVM integer attribute");
        return static_cast<jlong>(attr.getValueAsInt());
    });
}

jstring JNICALL attributeStringValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto attr = attribute(id).attribute;
        if (!attr.isStringAttribute()) throw std::invalid_argument("Expected an LLVM string attribute");
        return toJavaString(env, attr.getValueAsString().str());
    });
}

jlong JNICALL attributeTypeValue(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        auto attr = attribute(id).attribute;
        if (!attr.isTypeAttribute()) throw std::invalid_argument("Expected an LLVM type attribute");
        return rememberType(attr.getValueAsType());
    });
}

unsigned attributeIndex(std::size_t parameterCount, jint index) {
    if (index < -1 || (index > 0 && static_cast<unsigned>(index) > parameterCount))
        throw std::out_of_range("Invalid LLVM attribute index");
    return static_cast<unsigned>(index);
}

template <typename Action>
decltype(auto) onAttributeTarget(jlong id, Action &&action) {
    auto &target = value(id);
    if (auto *function = llvm::dyn_cast<llvm::Function>(&target)) return action(*function);
    if (auto *call = llvm::dyn_cast<llvm::CallBase>(&target)) return action(*call);
    throw std::invalid_argument("Expected an LLVM function or call site");
}

void JNICALL addAttribute(JNIEnv *env, jclass, jlong id, jint index, jlong attributeId) {
    guarded(env, [&] {
        auto &entry = attribute(attributeId);
        auto attr = entry.attribute;
        if (!attr.isStringAttribute()) {
            auto kind = attr.getKindAsEnum();
            bool applicable = index < 0 ? llvm::Attribute::canUseAsFnAttr(kind) :
                              index == 0 ? llvm::Attribute::canUseAsRetAttr(kind) :
                                           llvm::Attribute::canUseAsParamAttr(kind);
            if (!applicable) throw std::invalid_argument("LLVM attribute is invalid for the selected slot");
        }
        onAttributeTarget(id, [&](auto &target) {
            requireOwner(target.getContext(), entry.owner);
            target.addAttributeAtIndex(attributeIndex(target.arg_size(), index), attr);
        });
    });
}

jlong JNICALL getAttribute(JNIEnv *env, jclass, jlong id, jint index, jstring name) {
    return guarded(env, [&] {
        auto key = utf8(env, name);
        auto kind = llvm::Attribute::getAttrKindFromName(key);
        return onAttributeTarget(id, [&](auto &target) {
            const unsigned slot = attributeIndex(target.arg_size(), index);
            auto attr = kind == llvm::Attribute::None ? llvm::Attribute() :
                                                       target.getAttributeAtIndex(slot, kind);
            if (!attr.isValid()) attr = target.getAttributeAtIndex(slot, key);
            return remember(target.getContext(), attr);
        });
    });
}

void JNICALL removeAttribute(JNIEnv *env, jclass, jlong id, jint index, jstring name) {
    guarded(env, [&] {
        auto key = utf8(env, name);
        auto kind = llvm::Attribute::getAttrKindFromName(key);
        onAttributeTarget(id, [&](auto &target) {
            const unsigned slot = attributeIndex(target.arg_size(), index);
            if (kind != llvm::Attribute::None) target.removeAttributeAtIndex(slot, kind);
            target.removeAttributeAtIndex(slot, key);
        });
    });
}

} // namespace

jlong rememberMetadata(llvm::LLVMContext &owner, llvm::Metadata *node) {
    if (auto *md = llvm::dyn_cast_or_null<llvm::MDNode>(node)) requireOwner(owner, &md->getContext());
    if (auto *md = llvm::dyn_cast_or_null<llvm::ValueAsMetadata>(node)) requireOwner(owner, &md->getContext());
    return remember(owner, node);
}

llvm::Metadata &metadataForContext(llvm::LLVMContext &owner, jlong id) {
    auto &entry = metadata(id);
    requireOwner(owner, entry.owner);
    return *entry.reference;
}

void eraseMetadata(llvm::LLVMContext &owner) {
    auto &state = registry();
    for (auto it = state.metadata.begin(); it != state.metadata.end();) {
        if (it->second.owner != &owner) {
            ++it;
            continue;
        }
        auto reverse = state.metadataIds.find(it->second.original);
        if (reverse != state.metadataIds.end() && reverse->second == it->first)
            state.metadataIds.erase(reverse);
        it = state.metadata.erase(it);
    }
    for (auto it = state.attributes.begin(); it != state.attributes.end();) {
        if (it->second.owner != &owner) {
            ++it;
            continue;
        }
        state.attributeIds.erase(it->second.attribute.getRawPointer());
        it = state.attributes.erase(it);
    }
}

bool registerMetadata(JNIEnv *env) {
    static const JNINativeMethod methods[] = {
        IR_JNI_METHOD("kind", "(J)I", kind),
        IR_JNI_METHOD("getString", "(JLjava/lang/String;)J", getString),
        IR_JNI_METHOD("stringValue", "(J)Ljava/lang/String;", stringValue),
        IR_JNI_METHOD("getNode", "(J[JZ)J", getNode),
        IR_JNI_METHOD("nodeOperands", "(J)[J", nodeOperands),
        IR_JNI_METHOD("wrapValue", "(J)J", wrapValue),
        IR_JNI_METHOD("unwrapValue", "(J)J", unwrapValue),
        IR_JNI_METHOD("metadataAsValue", "(JJ)J", metadataAsValue),
        IR_JNI_METHOD("unwrapMetadata", "(J)J", unwrapMetadata),
        IR_JNI_METHOD("getAttachment", "(JLjava/lang/String;)J", getAttachment),
        IR_JNI_METHOD("setAttachment", "(JLjava/lang/String;J)V", setAttachment),
        IR_JNI_METHOD("namedLookup", "(JLjava/lang/String;Z)Z", namedLookup),
        IR_JNI_METHOD("namedAddOperand", "(JLjava/lang/String;J)V", namedAddOperand),
        IR_JNI_METHOD("namedOperands", "(JLjava/lang/String;)[J", namedOperands),
        IR_JNI_METHOD("enumAttribute", "(JLjava/lang/String;)J", enumAttribute),
        IR_JNI_METHOD("stringAttribute", "(JLjava/lang/String;Ljava/lang/String;)J", stringAttribute),
        IR_JNI_METHOD("typeAttribute", "(JLjava/lang/String;J)J", typeAttribute),
        IR_JNI_METHOD("intAttribute", "(JLjava/lang/String;J)J", intAttribute),
        IR_JNI_METHOD("memoryAttribute", "(JIII)J", memoryAttribute),
        IR_JNI_METHOD("rangeAttribute", "(JJ)J", rangeAttribute),
        IR_JNI_METHOD("allocSizeAttribute", "(JII)J", allocSizeAttribute),
        IR_JNI_METHOD("vscaleRangeAttribute", "(JII)J", vscaleRangeAttribute),
        IR_JNI_METHOD("attributeName", "(J)Ljava/lang/String;", attributeName),
        IR_JNI_METHOD("attributePrint", "(J)Ljava/lang/String;", attributePrint),
        IR_JNI_METHOD("attributeIntValue", "(J)J", attributeIntValue),
        IR_JNI_METHOD("attributeStringValue", "(J)Ljava/lang/String;", attributeStringValue),
        IR_JNI_METHOD("attributeTypeValue", "(J)J", attributeTypeValue),
        IR_JNI_METHOD("addAttribute", "(JIJ)V", addAttribute),
        IR_JNI_METHOD("getAttribute", "(JILjava/lang/String;)J", getAttribute),
        IR_JNI_METHOD("removeAttribute", "(JILjava/lang/String;)V", removeAttribute),
    };
    return registerMethods(env, "gd/script/justclang/llvm/MetaNative", methods, std::size(methods));
}
} // namespace justclang::ir
