// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/IR/Constants.h>
#include <llvm/IR/DerivedTypes.h>

#include <limits>
#include <string>
#include <vector>

namespace justclang::ir {
namespace {

std::vector<llvm::Constant *> constants(JNIEnv *env, jlongArray inputs) {
    auto ids = longArray(env, inputs);
    std::vector<llvm::Constant *> result;
    result.reserve(ids.size());
    for (auto id : ids)
        result.push_back(&asValue<llvm::Constant>(id));
    return result;
}

jlong JNICALL constantArray(JNIEnv *env, jclass, jlong typeId, jlongArray inputs) {
    return guarded(env, [&] {
        auto &arrayType = asType<llvm::ArrayType>(typeId);
        auto elements = constants(env, inputs);
        if (elements.size() != arrayType.getNumElements())
            throw std::invalid_argument("Constant count must match the LLVM array type");
        for (auto *element : elements)
            if (element->getType() != arrayType.getElementType())
                throw std::invalid_argument("Constant type must match the LLVM array element type");
        return rememberValue(llvm::ConstantArray::get(&arrayType, elements));
    });
}

jlong JNICALL constantStructure(JNIEnv *env, jclass, jlong typeId, jlongArray inputs) {
    return guarded(env, [&] {
        auto &structType = asType<llvm::StructType>(typeId);
        auto elements = constants(env, inputs);
        if (structType.isOpaque() || elements.size() != structType.getNumElements())
            throw std::invalid_argument("Constant count must match a defined LLVM structure");
        for (unsigned i = 0; i < elements.size(); ++i)
            if (elements[i]->getType() != structType.getElementType(i))
                throw std::invalid_argument("Constant type must match the LLVM structure field type");
        return rememberValue(llvm::ConstantStruct::get(&structType, elements));
    });
}

jlong JNICALL constantVector(JNIEnv *env, jclass, jlongArray inputs) {
    return guarded(env, [&] {
        auto elements = constants(env, inputs);
        if (elements.empty())
            throw std::invalid_argument("A constant vector needs at least one element");
        auto *elementType = elements.front()->getType();
        if (!llvm::VectorType::isValidElementType(elementType))
            throw std::invalid_argument("Invalid LLVM vector element type");
        for (auto *element : elements)
            if (element->getType() != elementType)
                throw std::invalid_argument("All LLVM vector elements must share a type");
        return rememberValue(llvm::ConstantVector::get(elements));
    });
}

jlong JNICALL constantSplat(JNIEnv *env, jclass, jint count, jboolean scalable, jlong valueId) {
    return guarded(env, [&] {
        auto &element = asValue<llvm::Constant>(valueId);
        if (count <= 0 || !llvm::VectorType::isValidElementType(element.getType()))
            throw std::invalid_argument("Invalid LLVM vector splat");
        auto shape = llvm::ElementCount::get(static_cast<unsigned>(count), scalable == JNI_TRUE);
        return rememberValue(llvm::ConstantVector::getSplat(shape, &element));
    });
}

jlong JNICALL constantString(JNIEnv *env, jclass, jlong contextId, jbyteArray input, jboolean addTerminator) {
    return guarded(env, [&] {
        if (!input)
            throw std::invalid_argument("LLVM string bytes are required");
        auto count = env->GetArrayLength(input);
        std::string bytes(static_cast<std::size_t>(count), '\0');
        if (count)
            env->GetByteArrayRegion(input, 0, count, reinterpret_cast<jbyte *>(bytes.data()));
        if (env->ExceptionCheck())
            return jlong{0};
        return rememberValue(llvm::ConstantDataArray::getString(context(contextId), bytes, addTerminator == JNI_TRUE));
    });
}

jlong JNICALL aggregateElement(JNIEnv *env, jclass, jlong id, jint index) {
    return guarded(env, [&] {
        if (index < 0)
            throw std::out_of_range("Negative LLVM aggregate element index");
        auto &constant = asValue<llvm::Constant>(id);
        auto *type = constant.getType();
        if (!type->isAggregateType() && !type->isVectorTy())
            throw std::invalid_argument("Expected an LLVM aggregate or vector constant");
        return rememberValue(constant.getAggregateElement(static_cast<unsigned>(index)));
    });
}

jbyteArray JNICALL stringBytes(JNIEnv *env, jclass, jlong id) {
    auto bytes = guarded(env, [&] {
        auto &constant = asValue<llvm::Constant>(id);
        auto *arrayType = llvm::dyn_cast<llvm::ArrayType>(constant.getType());
        if (!arrayType || !arrayType->getElementType()->isIntegerTy(8))
            throw std::invalid_argument("Expected an LLVM i8 array constant");
        auto size = arrayType->getNumElements();
        if (size > static_cast<unsigned long long>(std::numeric_limits<jsize>::max()))
            throw std::invalid_argument("LLVM string constant is too large for a Java byte array");
        std::vector<jbyte> result(static_cast<std::size_t>(size));
        for (unsigned i = 0; i < size; ++i) {
            auto *element = llvm::dyn_cast_or_null<llvm::ConstantInt>(constant.getAggregateElement(i));
            if (!element)
                throw std::invalid_argument("LLVM string array contains a non-concrete byte");
            result[i] = static_cast<jbyte>(element->getSExtValue());
        }
        return result;
    });
    if (env->ExceptionCheck())
        return nullptr;
    auto size = static_cast<jsize>(bytes.size());
    auto output = env->NewByteArray(size);
    if (output && size)
        env->SetByteArrayRegion(output, 0, size, bytes.data());
    return output;
}

} // namespace

bool registerConstants(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("array", "(J[J)J", constantArray),
        IR_JNI_METHOD("structure", "(J[J)J", constantStructure),
        IR_JNI_METHOD("vector", "([J)J", constantVector),
        IR_JNI_METHOD("splat", "(IZJ)J", constantSplat),
        IR_JNI_METHOD("string", "(J[BZ)J", constantString),
        IR_JNI_METHOD("aggregateElement", "(JI)J", aggregateElement),
        IR_JNI_METHOD("stringBytes", "(J)[B", stringBytes),
    };
    return registerMethods(env, "gd/script/justclang/llvm/ConstantNative", methods, sizeof(methods) / sizeof(*methods));
}

} // namespace justclang::ir
