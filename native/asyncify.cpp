// SPDX-License-Identifier: LGPL-3.0-only
#include <jni.h>
#include <limits>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>
#include "pass.h"
#include "wasm-binary.h"

namespace justclang::ir {
bool readJavaUtf8(JNIEnv *, jstring, std::string &);
jstring newJavaUtf8(JNIEnv *, const std::string &);
}

namespace justclang {
namespace {
// Binaryen has shared registries. No LLVM recovery context or Java callbacks
// are active during this transformation.
std::mutex gate;
thread_local std::ostringstream warnings;

std::vector<char> transform(const std::vector<char> &input,
                            const std::vector<std::string> &options) {
    using namespace wasm;
    std::lock_guard<std::mutex> lock(gate);
    Module module;
    auto features = FeatureSet::MutableGlobals | FeatureSet::TruncSat | FeatureSet::BulkMemory |
                    FeatureSet::BulkMemoryOpt | FeatureSet::SignExt | FeatureSet::ReferenceTypes |
                    FeatureSet::Multivalue;
    WasmBinaryReader reader(module, features, input);
    reader.read();
    module.typeIndices.clear();
    if (module.memories.size() > 1 || (!module.memories.empty() && module.memories[0]->is64()))
        throw std::invalid_argument("Asyncify expects a single wasm32 memory");
    if (module.getExportOrNull("asyncify_start_unwind"))
        throw std::invalid_argument("Module already exports asyncify_start_unwind");

    PassRunner runner(&module);
    // Higher levels enable Asyncify's quadratic coalesce-locals pass.
    runner.options.optimizeLevel = runner.options.shrinkLevel = 0;
    for (size_t i = 0; i < options.size(); i += 2) {
        const auto &key = options[i];
        if (key != "asyncify-ignore-imports" && key != "asyncify-ignore-indirect" &&
            key != "asyncify-propagate-addlist" && key != "asyncify-imports" &&
            key != "asyncify-addlist" && key != "asyncify-removelist" && key != "asyncify-onlylist")
            throw std::invalid_argument("Unsupported Asyncify option");
        runner.options.arguments[key] = options[i + 1];
    }
    runner.add("asyncify");
    // Fold temporary locals after instrumentation, then drop the unused slots.
    runner.add("simplify-locals-nostructure");
    runner.add("vacuum");
    runner.add("reorder-locals");
    runner.add("strip-debug");
    runner.add("strip-producers");
    runner.run();

    BufferWithRandomAccess buffer;
    WasmBinaryWriter writer(&module, buffer, runner.options);
    writer.setNamesSection(false);
    writer.write();
    if (buffer.size() > size_t(std::numeric_limits<jsize>::max()))
        throw std::length_error("Asyncify output is too large for a Java array");
    return {buffer.data(), buffer.data() + buffer.size()};
}

jbyteArray JNICALL asyncify(JNIEnv *env, jclass, jbyteArray bytes, jobjectArray args,
                            jobjectArray diagnostic) noexcept {
    try {
        warnings.str({});
        warnings.clear();
        const jsize count = env->GetArrayLength(args);
        std::vector<std::string> options;
        std::vector<char> output;
        try {
            if (count % 2) throw std::invalid_argument("Incomplete Asyncify option");
            for (jsize i = 0; i < count; ++i) {
                auto item = static_cast<jstring>(env->GetObjectArrayElement(args, i));
                if (env->ExceptionCheck()) return nullptr;
                std::string option;
                bool valid = ir::readJavaUtf8(env, item, option);
                env->DeleteLocalRef(item);
                if (env->ExceptionCheck()) return nullptr;
                if (!valid) throw std::invalid_argument("Invalid Asyncify option encoding");
                options.emplace_back(std::move(option));
            }
            const auto size = env->GetArrayLength(bytes);
            std::vector<char> input(size);
            if (size) env->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte *>(input.data()));
            if (env->ExceptionCheck()) return nullptr;
            output = transform(input, options);
        } catch (const wasm::ParseException &error) {
            warnings << "Invalid WebAssembly";
            if (error.col != size_t(-1)) warnings << " at byte " << error.col;
            warnings << ": " << error.text;
        } catch (const std::bad_alloc &) {
            throw;
        } catch (const std::exception &error) {
            warnings << "Asyncify: " << error.what();
        }
        auto message = ir::newJavaUtf8(env, warnings.str());
        if (!message) return nullptr;
        env->SetObjectArrayElement(diagnostic, 0, message);
        if (env->ExceptionCheck() || output.empty()) return nullptr;
        auto result = env->NewByteArray(static_cast<jsize>(output.size()));
        if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.size()),
                                           reinterpret_cast<const jbyte *>(output.data()));
        return result;
    } catch (const std::bad_alloc &) {
        if (auto cls = env->FindClass("java/lang/OutOfMemoryError"))
            env->ThrowNew(cls, "Binaryen allocation failed");
    } catch (...) {
        if (auto cls = env->FindClass("java/lang/IllegalStateException"))
            env->ThrowNew(cls, "Unexpected Binaryen failure");
    }
    return nullptr;
}
} // namespace

std::ostream &binaryenDiagnostics() { return warnings; }

bool registerAsyncify(JNIEnv *env) {
    auto cls = env->FindClass("gd/script/justclang/NativeBridge");
    if (!cls) return false;
    JNINativeMethod method{const_cast<char *>("asyncify"),
                           const_cast<char *>("([B[Ljava/lang/String;[Ljava/lang/String;)[B"),
                           reinterpret_cast<void *>(asyncify)};
    return env->RegisterNatives(cls, &method, 1) == JNI_OK;
}
} // namespace justclang
