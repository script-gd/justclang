// SPDX-License-Identifier: LGPL-3.0-only
#pragma once

#include <jni.h>
#include <llvm/IR/IRBuilder.h>
#include <llvm/Support/Casting.h>
#include <cstddef>
#include <functional>
#include <ios>
#include <iterator>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <type_traits>
#include <vector>

namespace llvm {
template <typename IRUnitT, typename... ExtraArgTs>
class AnalysisManager;
}

namespace justclang::ir {

// A pipeline keeps exclusive access across both native stages and Java calls.
// Only the native stages and individual IR operations install fatal recovery.
void runIrGuarded(const std::function<void()> &operation);
void runIrPipeline(const std::function<void()> &operation);
void runIrPassCallback(const std::function<void()> &callback);
bool passPipelineUses(const llvm::Module &) noexcept;
bool passPipelineUses(const llvm::LLVMContext &) noexcept;
void initializeTargetsOnce();
bool readJavaUtf8(JNIEnv *, jstring, std::string &);
jstring newJavaUtf8(JNIEnv *, const std::string &);

bool registerCore(JNIEnv *);
bool registerBuilder(JNIEnv *);
bool registerPasses(JNIEnv *);
// Keep the LLVM analysis lifetime tied to the synchronous Java callback.
void withFunctionAnalyses(llvm::Function &, llvm::AnalysisManager<llvm::Function> &,
                          const std::function<void(jlong)> &);
void withFunctionAnalyses(llvm::Module &, llvm::AnalysisManager<llvm::Function> &,
                          const std::function<void(jlong)> &);
void eraseMetadata(llvm::LLVMContext &);
void eraseDebugBuilder(llvm::Module &) noexcept;
jint debugMetadataKind(const llvm::Metadata &);
jlong rememberMetadata(llvm::LLVMContext &, llvm::Metadata *);
llvm::Metadata &metadataForContext(llvm::LLVMContext &, jlong);
bool registerMethods(JNIEnv *, const char *, const JNINativeMethod *, std::size_t);
void throwJava(JNIEnv *, const char *className, const char *message) noexcept;

template <typename Operation>
auto guarded(JNIEnv *env, Operation &&operation,
             void (*run)(const std::function<void()> &) = runIrGuarded)
    -> std::invoke_result_t<Operation> {
    using Result = std::invoke_result_t<Operation>;
    try {
        if constexpr (std::is_void_v<Result>) {
            run(operation);
            return;
        } else {
            Result result{};
            run([&] { result = operation(); });
            return result;
        }
    } catch (const std::bad_alloc &error) {
        throwJava(env, "java/lang/OutOfMemoryError", error.what());
    } catch (const std::ios_base::failure &error) {
        throwJava(env, "java/io/IOException", error.what());
    } catch (const std::invalid_argument &error) {
        throwJava(env, "java/lang/IllegalArgumentException", error.what());
    } catch (const std::out_of_range &error) {
        throwJava(env, "java/lang/IndexOutOfBoundsException", error.what());
    } catch (const std::logic_error &error) {
        throwJava(env, "java/lang/IllegalStateException", error.what());
    } catch (const std::exception &error) {
        throwJava(env, "java/lang/RuntimeException", error.what());
    } catch (...) {
        throwJava(env, "java/lang/RuntimeException", "Unknown native LLVM error");
    }
    if constexpr (!std::is_void_v<Result>)
        return Result{};
}

std::string utf8(JNIEnv *, jstring);
jstring toJavaString(JNIEnv *, std::string_view);
std::vector<jlong> longArray(JNIEnv *, jlongArray);
jlongArray toJavaLongArray(JNIEnv *, const std::vector<jlong> &);

llvm::LLVMContext &context(jlong);
llvm::Module &module(jlong);
jlong registeredModuleId(const llvm::Module &);
llvm::Type &type(jlong);
llvm::Value &value(jlong);
jlong rememberModule(std::unique_ptr<llvm::Module>);
void eraseModule(jlong);
jlong rememberType(llvm::Type *);
jlong rememberValue(llvm::Value *);
void pruneErasedValues(const llvm::LLVMContext &);

template <typename ValueType>
ValueType &asValue(jlong id) {
    auto *result = llvm::dyn_cast<ValueType>(&value(id));
    if (!result)
        throw std::invalid_argument("Unexpected LLVM value kind");
    return *result;
}

template <typename TypeKind>
TypeKind &asType(jlong id) {
    auto *result = llvm::dyn_cast<TypeKind>(&type(id));
    if (!result)
        throw std::invalid_argument("Unexpected LLVM type kind");
    return *result;
}

void requireCompatibleOperand(const llvm::Value &consumer, const llvm::Value &operand);
void requireConstantInModule(const llvm::Constant &, const llvm::Module &);
llvm::IRBuilder<> &builder(jlong);
llvm::IRBuilder<> &builderState(jlong);
void checkBuilderInsertion(llvm::IRBuilder<> &, bool terminator = false);
void checkBuilderOperand(llvm::IRBuilder<> &, const llvm::Value &);
llvm::FunctionType *checkCallSignature(llvm::IRBuilder<> &, jlong, llvm::Value *, llvm::ArrayRef<llvm::Value *>);
std::vector<llvm::OperandBundleDef> decodeOperandBundles(JNIEnv *, llvm::IRBuilder<> &, jobjectArray, jobjectArray);
llvm::LLVMContext &builderContext(jlong);
llvm::BasicBlock *builderInsertBlock(jlong);
jlong rememberBuilder(std::unique_ptr<llvm::IRBuilder<>>);
void eraseBuilder(jlong);
void setBuilderInsertPoint(jlong, llvm::BasicBlock *);
void setBuilderInsertPoint(jlong, llvm::Instruction *);
void clearBuilderInsertPoint(jlong);
void insertBuilderInstruction(jlong builderId, jlong instructionId);

} // namespace justclang::ir

// JNINativeMethod predates const-correct JNI declarations. The JVM treats its
// name and descriptor fields as input.
#define IR_JNI_METHOD(name, descriptor, function) \
    {const_cast<char *>(name), const_cast<char *>(descriptor), reinterpret_cast<void *>(function)}
