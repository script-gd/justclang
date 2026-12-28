// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/SmallVector.h>
#include <llvm/Analysis/AssumptionCache.h>
#include <llvm/Bitcode/BitcodeReader.h>
#include <llvm/Bitcode/BitcodeWriter.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/DiagnosticInfo.h>
#include <llvm/IR/DiagnosticPrinter.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/Metadata.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/ModuleSummaryIndex.h>
#include <llvm/IR/Verifier.h>
#include <llvm/IRReader/IRReader.h>
#include <llvm/Linker/Linker.h>
#include <llvm/MC/TargetRegistry.h>
#include <llvm/Passes/OptimizationLevel.h>
#include <llvm/Passes/PassBuilder.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/Format.h>
#include <llvm/Support/MemoryBuffer.h>
#include <llvm/Support/SaveAndRestore.h>
#include <llvm/Support/SourceMgr.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/Target/TargetMachine.h>
#include <llvm/TargetParser/Triple.h>
#include <llvm/Transforms/IPO/EmbedBitcodePass.h>
#include <llvm/Transforms/IPO/ThinLTOBitcodeWriter.h>
#include <llvm/Transforms/Utils/Cloning.h>
#include <cstdint>
#include <ios>
#include <iterator>
#include <limits>
#include <optional>
#include <utility>
#include <variant>

namespace justclang::ir {
namespace {

thread_local const llvm::Module *activePipelineModule = nullptr;

class DiagnosticCapture final : public llvm::DiagnosticHandler {
public:
    bool handleDiagnostics(const llvm::DiagnosticInfo &diagnostic) override {
        if (diagnostic.getSeverity() == llvm::DS_Error) {
            if (!errors.empty()) errors.push_back('\n');
            llvm::raw_string_ostream out(errors);
            llvm::DiagnosticPrinterRawOStream printer(out);
            diagnostic.print(printer);
        }
        return true;
    }

    std::string errors;
};

class ScopedDiagnostics {
    llvm::LLVMContext &context;
    std::unique_ptr<llvm::DiagnosticHandler> previous;
    DiagnosticCapture *capture;
public:
    explicit ScopedDiagnostics(llvm::LLVMContext &ctx) : context(ctx) {
        auto handler = std::make_unique<DiagnosticCapture>();
        capture = handler.get();
        previous = context.getDiagnosticHandler();
        context.setDiagnosticHandler(std::move(handler), true);
    }

    ~ScopedDiagnostics() { context.setDiagnosticHandler(std::move(previous)); }

    void check(llvm::StringRef fallback, bool failed = false) const {
        if (failed || capture->HasErrors) {
            throw std::logic_error(capture->errors.empty() ? fallback.str() : capture->errors);
        }
    }
};

std::unique_ptr<llvm::TargetMachine> createTargetMachine(
        const llvm::Triple &triple, std::optional<llvm::Reloc::Model> relocation = std::nullopt) {
    if (triple.empty()) return {};
    const bool wasm = triple.getArch() == llvm::Triple::wasm32 && triple.isOSBinFormatWasm();
    const bool desktop = (triple.getArch() == llvm::Triple::x86_64 ||
                          triple.getArch() == llvm::Triple::aarch64) &&
                         (triple.isOSLinux() || triple.isMacOSX() || triple.isOSWindows());
    if (!desktop && !wasm) {
        throw std::invalid_argument("Unsupported LLVM module target: " + triple.str());
    }
    initializeTargetsOnce();
    std::string diagnostics;
    const auto *target = llvm::TargetRegistry::lookupTarget(triple, diagnostics);
    if (!target) throw std::invalid_argument(diagnostics);
    std::unique_ptr<llvm::TargetMachine> machine(
        target->createTargetMachine(triple, "", "", llvm::TargetOptions{}, relocation));
    if (!machine) throw std::logic_error("Could not create LLVM target machine for " + triple.str());
    return machine;
}

std::unique_ptr<llvm::TargetMachine> createTargetMachine(const llvm::Module &m) {
    // CPUs and feature sets can differ per definition. LLVM reads them from
    // function attributes. The relocation model is shared by the module.
    auto *flag = m.getModuleFlag("PIC Level");
    if (!flag) return createTargetMachine(m.getTargetTriple());
    auto *level = llvm::mdconst::dyn_extract<llvm::ConstantInt>(flag);
    if (!level || level->getValue().ugt(2))
        throw std::invalid_argument("Invalid PIC Level module flag");
    return createTargetMachine(m.getTargetTriple(), level->isZero() ? llvm::Reloc::Static : llvm::Reloc::PIC_);
}

std::string moduleDiagnostics(llvm::Module &m) {
    std::string diagnostics;
    llvm::raw_string_ostream out(diagnostics);
    if (!llvm::verifyModule(m, &out)) return {};
    return diagnostics.empty() ? "LLVM module verification failed" : diagnostics;
}

void requireValidModule(llvm::Module &m) {
    if (std::string diagnostics = moduleDiagnostics(m); !diagnostics.empty()) {
        throw std::logic_error(diagnostics);
    }
}

void requireValidFunction(llvm::Function &f) {
    if (f.isDeclaration()) throw std::invalid_argument("A function definition is required");
    std::string diagnostics;
    llvm::raw_string_ostream out(diagnostics);
    if (llvm::verifyFunction(f, &out)) {
        throw std::logic_error(diagnostics.empty() ? "LLVM function verification failed" : diagnostics);
    }
}

llvm::Function &asFunction(jlong id) {
    auto *f = llvm::dyn_cast<llvm::Function>(&value(id));
    if (!f) throw std::invalid_argument("An LLVM function is required");
    return *f;
}

struct Analyses {
    llvm::LoopAnalysisManager loops;
    llvm::FunctionAnalysisManager functions;
    llvm::CGSCCAnalysisManager callGraph;
    llvm::ModuleAnalysisManager modules;

    explicit Analyses(llvm::PassBuilder &passBuilder) {
        passBuilder.registerLoopAnalyses(loops);
        passBuilder.registerFunctionAnalyses(functions);
        passBuilder.registerCGSCCAnalyses(callGraph);
        passBuilder.registerModuleAnalyses(modules);
        passBuilder.crossRegisterProxies(loops, functions, callGraph, modules);
    }
};

llvm::OptimizationLevel optimizationLevel(jint level) {
    switch (level) {
    case 0: return llvm::OptimizationLevel::O0;
    case 1: return llvm::OptimizationLevel::O1;
    case 2: return llvm::OptimizationLevel::O2;
    case 3: return llvm::OptimizationLevel::O3;
    case 4: return llvm::OptimizationLevel::Os;
    case 5: return llvm::OptimizationLevel::Oz;
    default: throw std::invalid_argument("Invalid LLVM optimization level");
    }
}

struct DeleteGlobalRef {
    JNIEnv *env;
    void operator()(jobject object) const { env->DeleteGlobalRef(object); }
};

using Callback = std::unique_ptr<_jobject, DeleteGlobalRef>;
using FunctionPipeline = std::vector<std::variant<llvm::FunctionPassManager, Callback>>;
using ModulePipeline = std::vector<std::variant<llvm::ModulePassManager, Callback, FunctionPipeline>>;

// LLVM 22 reports unsupported bitcode embedding as a fatal usage error. Inspect
// the expanded pipeline (including fatlto-pre-link) before any step mutates IR.
void validateBitcodeEmbedding(const llvm::Module &m, ModulePipeline &plan) {
    const auto format = m.getTargetTriple().getObjectFormat();
    const bool supported = format == llvm::Triple::ELF || format == llvm::Triple::COFF;
    if (supported && !m.getGlobalVariable("llvm.embedded.module", true)) return;

    llvm::raw_null_ostream sink;
    for (auto &step : plan) {
        auto *passes = std::get_if<llvm::ModulePassManager>(&step);
        if (!passes) continue;
        bool embeds = false;
        passes->printPipeline(sink, [&](llvm::StringRef name) {
            if (name == llvm::EmbedBitcodePass::name()) embeds = true;
            return name;
        });
        if (!embeds) continue;
        if (!supported) {
            throw std::invalid_argument("embed-bitcode requires an ELF or COFF target, got " +
                                        m.getTargetTriple().str());
        }
        throw std::invalid_argument("embed-bitcode cannot embed a module with llvm.embedded.module");
    }
}

template<class Manager, class Plan>
void flushNativePasses(Manager &passes, Plan &plan) {
    if (!passes.isEmpty()) {
        plan.emplace_back(std::move(passes));
        passes = Manager();
    }
}

llvm::PreservedAnalyses preservedAnalyses(jint code) {
    if (code == 0) return llvm::PreservedAnalyses::none();
    if (code == 1) return llvm::PreservedAnalyses::all();
    if (code == 2) {
        auto preserved = llvm::PreservedAnalyses::none();
        preserved.preserveSet<llvm::CFGAnalyses>();
        return preserved;
    }
    throw std::invalid_argument("Unknown LLVM analysis preservation result");
}

class PipelineBindings {
    JNIEnv *env;
    jclass pipelineClass;
    jclass callbackClass;
    jclass levelClass;
    jclass stringClass;
    jfieldID levelCode;
    jfieldID stepsField;
    jmethodID invokeMethod;

    void checkException() const {
        if (env->ExceptionCheck()) throw std::logic_error("Java LLVM pass pipeline failed");
    }

    jclass findClass(const char *name) const {
        auto cls = env->FindClass(name);
        checkException();
        return cls;
    }

    jfieldID field(jclass cls, const char *name, const char *type) const {
        auto id = env->GetFieldID(cls, name, type);
        checkException();
        return id;
    }

    template<class AddStep>
    void readSteps(jobject pipeline, AddStep addStep) const {
        if (!pipeline || !env->IsInstanceOf(pipeline, pipelineClass)) {
            throw std::invalid_argument("An LLVM pass pipeline is required");
        }
        if (env->EnsureLocalCapacity(1) != JNI_OK) throw std::bad_alloc();
        auto steps = static_cast<jobjectArray>(env->GetObjectField(pipeline, stepsField));
        checkException();
        if (!steps) throw std::invalid_argument("Missing LLVM pass pipeline steps");
        const auto count = env->GetArrayLength(steps);
        for (jsize i = 0; i < count; ++i) {
            if (env->EnsureLocalCapacity(1) != JNI_OK) throw std::bad_alloc();
            auto step = env->GetObjectArrayElement(steps, i);
            checkException();
            if (!step) throw std::invalid_argument("Missing LLVM pass pipeline step");
            addStep(step);
            env->DeleteLocalRef(step);
        }
        env->DeleteLocalRef(steps);
    }

    Callback retain(jobject callback) const {
        auto ref = env->NewGlobalRef(callback);
        if (!ref) throw std::bad_alloc();
        return Callback(ref, DeleteGlobalRef{env});
    }

    // LLVM's textual aliases can change the builder's vectorization options.
    // Parse on a copy so later typed pipelines keep their original tuning.
    template<class Manager>
    void appendNative(llvm::PassBuilder builder, Manager &manager, jobject step) const {
        if (auto error = builder.parsePassPipeline(manager, utf8(env, static_cast<jstring>(step)))) {
            throw std::invalid_argument(llvm::toString(std::move(error)));
        }
    }

public:
    explicit PipelineBindings(JNIEnv *environment) : env(environment),
        pipelineClass(findClass("gd/script/justclang/llvm/PassNative$Pipeline")),
        callbackClass(findClass("gd/script/justclang/llvm/PassNative$Callback")),
        levelClass(findClass("gd/script/justclang/llvm/OptimizationLevel")),
        stringClass(findClass("java/lang/String")),
        levelCode(field(levelClass, "nativeCode", "I")),
        stepsField(field(pipelineClass, "steps", "[Ljava/lang/Object;")),
        invokeMethod(env->GetMethodID(callbackClass, "invoke", "(JJ)I")) {
        checkException();
    }

    FunctionPipeline readFunction(llvm::PassBuilder &builder, jobject pipeline) const {
        FunctionPipeline plan;
        llvm::FunctionPassManager passes;
        readSteps(pipeline, [&](jobject step) {
            if (env->IsInstanceOf(step, levelClass)) {
                auto opt = optimizationLevel(env->GetIntField(step, levelCode));
                if (opt == llvm::OptimizationLevel::O0) {
                    throw std::invalid_argument("The LLVM function simplification pipeline requires optimization");
                }
                passes.addPass(builder.buildFunctionSimplificationPipeline(opt, llvm::ThinOrFullLTOPhase::None));
            } else if (env->IsInstanceOf(step, stringClass)) {
                appendNative(builder, passes, step);
            } else if (env->IsInstanceOf(step, callbackClass)) {
                flushNativePasses(passes, plan);
                plan.emplace_back(retain(step));
            } else {
                throw std::invalid_argument("Unexpected LLVM function pipeline step");
            }
        });
        flushNativePasses(passes, plan);
        return plan;
    }

    ModulePipeline readModule(llvm::PassBuilder &builder, jobject pipeline) const {
        ModulePipeline plan;
        llvm::ModulePassManager passes;
        readSteps(pipeline, [&](jobject step) {
            if (env->IsInstanceOf(step, levelClass)) {
                auto opt = optimizationLevel(env->GetIntField(step, levelCode));
                passes.addPass(opt == llvm::OptimizationLevel::O0
                    ? builder.buildO0DefaultPipeline(opt)
                    : builder.buildPerModuleDefaultPipeline(opt));
            } else if (env->IsInstanceOf(step, stringClass)) {
                appendNative(builder, passes, step);
            } else if (env->IsInstanceOf(step, callbackClass)) {
                flushNativePasses(passes, plan);
                plan.emplace_back(retain(step));
            } else if (env->IsInstanceOf(step, pipelineClass)) {
                auto functionPlan = readFunction(builder, step);
                if (functionPlan.empty()) return;
                if (functionPlan.size() == 1) {
                    if (auto *native = std::get_if<llvm::FunctionPassManager>(&functionPlan.front())) {
                        passes.addPass(llvm::createModuleToFunctionPassAdaptor(std::move(*native)));
                        return;
                    }
                }
                flushNativePasses(passes, plan);
                plan.emplace_back(std::move(functionPlan));
            } else {
                throw std::invalid_argument("Unexpected LLVM module pipeline step");
            }
        });
        flushNativePasses(passes, plan);
        return plan;
    }

    llvm::PreservedAnalyses invoke(jobject callback, jlong unit, jlong scope) const {
        jint code;
        runIrPassCallback([&] { code = env->CallIntMethod(callback, invokeMethod, unit, scope); });
        checkException();
        return preservedAnalyses(code);
    }
};

llvm::PreservedAnalyses runFunctionStages(const PipelineBindings &bindings, FunctionPipeline &plan,
                                         jlong id, llvm::Function &function,
                                         llvm::FunctionAnalysisManager &analyses,
                                         const ScopedDiagnostics &diagnostics) {
    auto preserved = llvm::PreservedAnalyses::all();
    auto *parent = function.getParent();
    for (auto &step : plan) {
        if (auto *passes = std::get_if<llvm::FunctionPassManager>(&step)) {
            runIrGuarded([&] {
                preserved.intersect(passes->run(function, analyses));
                diagnostics.check("LLVM function pass failed");
            });
        } else {
            auto passPreserved = llvm::PreservedAnalyses::none();
            withFunctionAnalyses(function, analyses, [&](jlong scope) {
                passPreserved = bindings.invoke(std::get<Callback>(step).get(), id, scope);
            });
            runIrGuarded([&] {
                auto &result = asFunction(id);
                if (result.getParent() != parent) {
                    throw std::logic_error("The Java LLVM function pass detached its function");
                }
                requireValidFunction(result);
                diagnostics.check("Java LLVM function pass failed");
                if (!passPreserved.areAllPreserved()) {
                    // LLVM keeps this analysis live across invalidation because native
                    // transforms update it explicitly when they mutate llvm.assume calls.
                    if (auto *cache = analyses.getCachedResult<llvm::AssumptionAnalysis>(result)) cache->clear();
                }
                analyses.invalidate(result, passPreserved);
                preserved.intersect(std::move(passPreserved));
            });
        }
    }
    return preserved;
}

void runFunctionAdaptor(const PipelineBindings &bindings, FunctionPipeline &plan, llvm::Module &m,
                        Analyses &analyses, const ScopedDiagnostics &diagnostics) {
    std::vector<jlong> definitions;
    runIrGuarded([&] {
        analyses.modules.getResult<llvm::FunctionAnalysisManagerModuleProxy>(m);
        for (auto &function : m) {
            if (!function.isDeclaration()) definitions.push_back(rememberValue(&function));
        }
    });
    auto preserved = llvm::PreservedAnalyses::all();
    for (auto id : definitions) {
        llvm::Function *function;
        runIrGuarded([&] { function = &asFunction(id); });
        preserved.intersect(runFunctionStages(bindings, plan, id, *function, analyses.functions, diagnostics));
    }
    runIrGuarded([&] {
        // Match LLVM's adaptor: invalidate the changed function analyses locally,
        // then keep the proxy and the individual cached results that survived.
        preserved.preserveSet<llvm::AllAnalysesOn<llvm::Function>>();
        preserved.preserve<llvm::FunctionAnalysisManagerModuleProxy>();
        analyses.modules.invalidate(m, preserved);
    });
}

jlong JNICALL parseModule(JNIEnv *env, jclass, jlong ctx, jstring fileName) {
    return guarded(env, [&]() -> jlong {
        llvm::SMDiagnostic error;
        auto &llvmContext = context(ctx);
        ScopedDiagnostics diagnostics(llvmContext);
        auto m = llvm::parseIRFile(utf8(env, fileName), error, llvmContext);
        if (!m) {
            std::string message;
            llvm::raw_string_ostream out(message);
            error.print("JustClang", out);
            throw std::ios_base::failure(message);
        }
        diagnostics.check("Could not parse LLVM module");
        return rememberModule(std::move(m));
    });
}

void writeIr(const llvm::Module &m, llvm::raw_ostream &out, bool bitcode) {
    if (bitcode) {
        llvm::WriteBitcodeToFile(m, out);
    } else {
        m.print(out, nullptr);
    }
}

template<class Emit>
void writeFile(const std::string &path, Emit emit) {
    if (auto error = llvm::writeToOutput(path, [&](llvm::raw_ostream &out) -> llvm::Error {
            emit(out);
            if (path == "-" || path == "/dev/null") return llvm::Error::success();
            // LLVM's file sink uses a raw_fd_ostream on a sibling temporary file.
            auto &file = static_cast<llvm::raw_fd_ostream &>(out);
            file.flush();
            auto ioError = file.error();
            file.clear_error();
            return llvm::errorCodeToError(ioError);
        })) {
        throw std::ios_base::failure(path + ": " + llvm::toString(std::move(error)));
    }
}

template<class Emit>
jbyteArray serializeBytes(JNIEnv *env, Emit emit) {
    llvm::SmallVector<char, 0> bytes;
    guarded(env, [&] {
        llvm::raw_svector_ostream out(bytes);
        emit(out);
        if (bytes.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
            throw std::logic_error("LLVM IR exceeds the JVM byte array limit");
        }
    });
    if (env->ExceptionCheck()) return nullptr;
    const auto size = static_cast<jsize>(bytes.size());
    auto result = env->NewByteArray(size);
    if (result && size != 0) {
        env->SetByteArrayRegion(result, 0, size, reinterpret_cast<const jbyte *>(bytes.data()));
        if (env->ExceptionCheck()) return nullptr;
    }
    return result;
}

void JNICALL writeModule(JNIEnv *env, jclass, jlong id, jstring fileName, jboolean bitcode) {
    guarded(env, [&] {
        auto &m = module(id);
        if (bitcode) requireValidModule(m);
        writeFile(utf8(env, fileName), [&](llvm::raw_ostream &out) { writeIr(m, out, bitcode); });
    });
}

jbyteArray JNICALL serializeModule(JNIEnv *env, jclass, jlong id, jboolean bitcode) {
    return serializeBytes(env, [&](llvm::raw_ostream &out) {
        auto &m = module(id);
        if (bitcode) requireValidModule(m);
        writeIr(m, out, bitcode);
    });
}

void checkLtoFlag(const llvm::Module &m, llvm::StringRef name, bool expected) {
    auto *flag = m.getModuleFlag(name);
    if (!flag) return;
    auto *value = llvm::mdconst::dyn_extract<llvm::ConstantInt>(flag);
    if (!value || !(expected ? value->isOne() : value->isZero()))
        throw std::invalid_argument("Incompatible ThinLTO module flag: " + name.str());
}

void emitThinLto(llvm::Module &m, llvm::raw_ostream &out) {
    if (activePipelineModule)
        throw std::logic_error("Cannot run the ThinLTO writer from an LLVM pass callback");
    requireValidModule(m);
    auto machine = createTargetMachine(m);
    if (!machine || m.getDataLayoutStr().empty() || m.getDataLayout() != machine->createDataLayout())
        throw std::invalid_argument("ThinLTO requires a supported target and matching data layout");
    checkLtoFlag(m, "ThinLTO", true);
    checkLtoFlag(m, "EnableSplitLTOUnit", false);
    checkLtoFlag(m, "UnifiedLTO", false);

    // The writer can rewrite type metadata and remove debug intrinsic declarations.
    // Keep those mutations, including the default split policy, on a private copy.
    ScopedDiagnostics diagnostics(m.getContext());
    auto copy = llvm::CloneModule(m);
    if (copy->getSourceFileName().empty()) {
        if (copy->getModuleIdentifier().empty())
            throw std::invalid_argument("ThinLTO requires a source file name or module identifier");
        copy->setSourceFileName(copy->getModuleIdentifier());
    }
    if (!copy->getModuleFlag("EnableSplitLTOUnit"))
        copy->addModuleFlag(llvm::Module::Error, "EnableSplitLTOUnit", uint32_t(0));
    requireValidModule(*copy);
    llvm::PassBuilder builder(machine.get());
    Analyses analyses(builder);
    llvm::ThinLTOBitcodeWriterPass(out, /*ThinLinkOS=*/nullptr).run(*copy, analyses.modules);
    diagnostics.check("LLVM ThinLTO bitcode emission failed");
}

void JNICALL writeThinLtoBitcode(JNIEnv *env, jclass, jlong id, jstring fileName) {
    guarded(env, [&] {
        const auto path = utf8(env, fileName);
        // Complete the pass before opening an output, including validation and diagnostics.
        llvm::SmallVector<char, 0> bytes;
        llvm::raw_svector_ostream buffer(bytes);
        emitThinLto(module(id), buffer);
        writeFile(path, [&](llvm::raw_ostream &out) { out.write(bytes.data(), bytes.size()); });
    });
}

jbyteArray JNICALL serializeThinLtoBitcode(JNIEnv *env, jclass, jlong id) {
    return serializeBytes(env, [&](llvm::raw_ostream &out) { emitThinLto(module(id), out); });
}

jobject JNICALL inspectBitcode(JNIEnv *env, jclass, jstring fileName) {
    llvm::BitcodeLTOInfo info{};
    jstring hash = guarded(env, [&] {
        const auto path = utf8(env, fileName);
        auto input = llvm::MemoryBuffer::getFile(path);
        if (!input) throw std::ios_base::failure(path, input.getError());
        auto modules = llvm::getBitcodeModuleList((*input)->getMemBufferRef());
        if (!modules) throw std::ios_base::failure(path + ": " + llvm::toString(modules.takeError()));
        if (modules->size() != 1)
            throw std::ios_base::failure(path + ": expected a single LLVM bitcode module");
        auto &bc = modules->front();
        auto flags = bc.getLTOInfo();
        if (!flags) throw std::ios_base::failure(path + ": " + llvm::toString(flags.takeError()));
        info = *flags;

        // Read the serialized MODULE_CODE_HASH instead of hashing the file.
        // Register the path up front, even for a module without a source filename.
        llvm::ModuleSummaryIndex index(/*HaveGVs=*/false);
        index.addModule(path);
        if (auto error = bc.readSummary(index, path))
            throw std::ios_base::failure(path + ": " + llvm::toString(std::move(error)));
        const auto &words = index.getModuleHash(path);
        std::string hex;
        if (words != llvm::ModuleHash{}) {
            llvm::raw_string_ostream stream(hex);
            for (auto word : words) stream << llvm::format_hex_no_prefix(word, 8);
        }
        return toJavaString(env, hex);
    });
    if (env->ExceptionCheck() || !hash) return nullptr;
    // A Java constructor may trigger class initialization. Leave the native gate first.
    auto type = env->FindClass("gd/script/justclang/BitcodeLtoInfo");
    if (!type) return nullptr;
    auto ctor = env->GetMethodID(type, "<init>", "(ZZZZLjava/lang/String;)V");
    if (!ctor) return nullptr;
    return env->NewObject(type, ctor, info.IsThinLTO, info.HasSummary, info.EnableSplitLTOUnit,
                          info.UnifiedLTO, hash);
}

jstring JNICALL verifyModule(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, moduleDiagnostics(module(id))); });
}

jstring JNICALL printModule(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        std::string text;
        llvm::raw_string_ostream out(text);
        writeIr(module(id), out, /*bitcode=*/false);
        return toJavaString(env, text);
    });
}

void JNICALL configureModule(JNIEnv *env, jclass, jlong id, jstring target) {
    guarded(env, [&] {
        auto &m = module(id);
        if (passPipelineUses(m))
            throw std::logic_error("The target of an active LLVM pass pipeline cannot change");
        auto triple = llvm::Triple(utf8(env, target));
        auto machine = createTargetMachine(triple);
        if (!machine) throw std::invalid_argument("Missing LLVM module target");
        m.setTargetTriple(std::move(triple));
        m.setDataLayout(machine->createDataLayout());
    });
}

jstring JNICALL moduleTriple(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, module(id).getTargetTriple().str()); });
}

jstring JNICALL moduleDataLayout(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        return toJavaString(env, module(id).getDataLayout().getStringRepresentation());
    });
}

void JNICALL runModule(JNIEnv *env, jclass, jlong id, jobject pipeline) {
    guarded(env, [&] {
        auto &m = module(id);
        llvm::SaveAndRestore<const llvm::Module *> active(activePipelineModule, &m);
        PipelineBindings bindings(env);
        ScopedDiagnostics diagnostics(m.getContext());
        std::unique_ptr<llvm::TargetMachine> machine;
        runIrGuarded([&] {
            requireValidModule(m);
            machine = createTargetMachine(m);
        });
        llvm::PassBuilder builder(machine.get());
        Analyses analyses(builder);
        ModulePipeline plan;
        runIrGuarded([&] {
            plan = bindings.readModule(builder, pipeline);
            validateBitcodeEmbedding(m, plan);
        });
        for (auto &step : plan) {
            if (auto *passes = std::get_if<llvm::ModulePassManager>(&step)) {
                runIrGuarded([&] {
                    passes->run(m, analyses.modules);
                    diagnostics.check("LLVM module pass failed");
                });
            } else if (auto *functions = std::get_if<FunctionPipeline>(&step)) {
                runFunctionAdaptor(bindings, *functions, m, analyses, diagnostics);
            } else {
                runIrGuarded([&] {
                    analyses.modules.getResult<llvm::FunctionAnalysisManagerModuleProxy>(m);
                });
                const auto triple = m.getTargetTriple().str();
                const auto layout = m.getDataLayoutStr();
                auto kept = llvm::PreservedAnalyses::none();
                withFunctionAnalyses(m, analyses.functions, [&](jlong scope) {
                    kept = bindings.invoke(std::get<Callback>(step).get(), id, scope);
                });
                runIrGuarded([&] {
                    if (m.getTargetTriple().str() != triple || m.getDataLayoutStr() != layout) {
                        throw std::logic_error("A Java LLVM module pass cannot change the active pipeline target");
                    }
                    requireValidModule(m);
                    diagnostics.check("Java LLVM module pass failed");
                    analyses.modules.invalidate(m, kept);
                });
            }
        }
        runIrGuarded([&] { requireValidModule(m); });
    }, runIrPipeline);
}

void JNICALL runFunction(JNIEnv *env, jclass, jlong id, jlong expectedModule, jobject pipeline) {
    guarded(env, [&] {
        auto &f = asFunction(id);
        auto *m = f.getParent();
        if (!m || (expectedModule && m != &module(expectedModule))) {
            throw std::invalid_argument("The LLVM function must belong to the pass manager's module");
        }
        if (f.isDeclaration()) throw std::invalid_argument("A function definition is required");
        llvm::SaveAndRestore<const llvm::Module *> active(activePipelineModule, m);
        PipelineBindings bindings(env);
        ScopedDiagnostics diagnostics(m->getContext());
        std::unique_ptr<llvm::TargetMachine> machine;
        runIrGuarded([&] {
            requireValidModule(*m);
            machine = createTargetMachine(*m);
        });
        llvm::PassBuilder builder(machine.get());
        Analyses analyses(builder);
        FunctionPipeline plan;
        runIrGuarded([&] { plan = bindings.readFunction(builder, pipeline); });
        runFunctionStages(bindings, plan, id, f, analyses.functions, diagnostics);
        runIrGuarded([&] { requireValidModule(*m); });
    }, runIrPipeline);
}

jlong JNICALL linkCopies(JNIEnv *env, jclass, jlong destination, jlong source) {
    return guarded(env, [&]() -> jlong {
        auto &dst = module(destination);
        auto &src = module(source);
        if (&dst == &src || &dst.getContext() != &src.getContext()) {
            throw std::invalid_argument("LLVM linking requires two distinct modules in one context");
        }
        if (!dst.getTargetTriple().empty() && !src.getTargetTriple().empty()
                && dst.getTargetTriple().str() != src.getTargetTriple().str()) {
            throw std::invalid_argument("LLVM module target triples differ");
        }
        const auto &dstLayout = dst.getDataLayout().getStringRepresentation();
        const auto &srcLayout = src.getDataLayout().getStringRepresentation();
        if (!dstLayout.empty() && !srcLayout.empty() && dst.getDataLayout() != src.getDataLayout()) {
            throw std::invalid_argument("LLVM module data layouts differ");
        }
        requireValidModule(dst);
        requireValidModule(src);
        ScopedDiagnostics diagnostics(dst.getContext());
        auto linked = llvm::CloneModule(dst);
        const bool failed = llvm::Linker::linkModules(*linked, llvm::CloneModule(src));
        diagnostics.check("LLVM module linking failed", failed);
        requireValidModule(*linked);
        return rememberModule(std::move(linked));
    });
}

} // namespace

bool passPipelineUses(const llvm::Module &module) noexcept {
    return activePipelineModule == &module;
}

bool passPipelineUses(const llvm::LLVMContext &context) noexcept {
    return activePipelineModule && &activePipelineModule->getContext() == &context;
}

bool registerPasses(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("parseModule", "(JLjava/lang/String;)J", parseModule),
        IR_JNI_METHOD("writeModule", "(JLjava/lang/String;Z)V", writeModule),
        IR_JNI_METHOD("serializeModule", "(JZ)[B", serializeModule),
        IR_JNI_METHOD("writeThinLtoBitcode", "(JLjava/lang/String;)V", writeThinLtoBitcode),
        IR_JNI_METHOD("serializeThinLtoBitcode", "(J)[B", serializeThinLtoBitcode),
        IR_JNI_METHOD("inspectBitcode", "(Ljava/lang/String;)Lgd/script/justclang/BitcodeLtoInfo;", inspectBitcode),
        IR_JNI_METHOD("verifyModule", "(J)Ljava/lang/String;", verifyModule),
        IR_JNI_METHOD("printModule", "(J)Ljava/lang/String;", printModule),
        IR_JNI_METHOD("configureModule", "(JLjava/lang/String;)V", configureModule),
        IR_JNI_METHOD("moduleTriple", "(J)Ljava/lang/String;", moduleTriple),
        IR_JNI_METHOD("moduleDataLayout", "(J)Ljava/lang/String;", moduleDataLayout),
        IR_JNI_METHOD("runModule", "(JLgd/script/justclang/llvm/PassNative$Pipeline;)V", runModule),
        IR_JNI_METHOD("runFunction", "(JJLgd/script/justclang/llvm/PassNative$Pipeline;)V", runFunction),
        IR_JNI_METHOD("linkCopies", "(JJ)J", linkCopies),
    };
    return registerMethods(env, "gd/script/justclang/llvm/PassNative", methods, std::size(methods));
}

} // namespace justclang::ir
