// SPDX-License-Identifier: LGPL-3.0-only
#include "ir_internal.h"

#include <llvm/ADT/SmallVector.h>
#include <llvm/Analysis/LoopInfo.h>
#include <llvm/Bitcode/BitcodeWriter.h>
#include <llvm/IR/DiagnosticInfo.h>
#include <llvm/IR/DiagnosticPrinter.h>
#include <llvm/IR/Dominators.h>
#include <llvm/IR/Function.h>
#include <llvm/IR/Module.h>
#include <llvm/IR/Verifier.h>
#include <llvm/IRReader/IRReader.h>
#include <llvm/Linker/Linker.h>
#include <llvm/MC/TargetRegistry.h>
#include <llvm/Passes/OptimizationLevel.h>
#include <llvm/Passes/PassBuilder.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/SourceMgr.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/Target/TargetMachine.h>
#include <llvm/TargetParser/Triple.h>
#include <llvm/Transforms/Utils/Cloning.h>
#include <ios>
#include <iterator>
#include <limits>
#include <optional>

namespace justclang::ir {
namespace {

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

std::unique_ptr<llvm::TargetMachine> createTargetMachine(llvm::StringRef triple) {
    if (triple.empty()) return {};
    const llvm::Triple targetTriple(triple);
    if ((targetTriple.getArch() != llvm::Triple::x86_64 &&
         targetTriple.getArch() != llvm::Triple::aarch64) ||
        !(targetTriple.isOSLinux() || targetTriple.isMacOSX() || targetTriple.isOSWindows())) {
        throw std::invalid_argument("Unsupported LLVM module target: " + triple.str());
    }
    initializeTargetsOnce();
    std::string diagnostics;
    const auto *target = llvm::TargetRegistry::lookupTarget(triple, diagnostics);
    if (!target) throw std::invalid_argument(diagnostics);
    std::unique_ptr<llvm::TargetMachine> machine(
        target->createTargetMachine(triple, "", "", llvm::TargetOptions{}, std::nullopt));
    if (!machine) throw std::logic_error("Could not create LLVM target machine for " + triple.str());
    return machine;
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

llvm::BasicBlock &blockInFunction(jlong id, const llvm::Function &f) {
    auto *bb = llvm::dyn_cast<llvm::BasicBlock>(&value(id));
    if (!bb || bb->getParent() != &f) {
        throw std::invalid_argument("An LLVM block in the requested function is required");
    }
    return *bb;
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

template<class Manager>
void parsePipelines(JNIEnv *env, llvm::PassBuilder &builder, Manager &passes,
                    jobjectArray pipelines) {
    if (!pipelines) throw std::invalid_argument("Missing LLVM pass pipelines");
    const jsize count = env->GetArrayLength(pipelines);
    for (jsize i = 0; i < count; ++i) {
        auto entry = static_cast<jstring>(env->GetObjectArrayElement(pipelines, i));
        if (!entry) throw std::invalid_argument("Missing LLVM pass pipeline");
        auto pipeline = utf8(env, entry);
        env->DeleteLocalRef(entry);
        if (auto error = builder.parsePassPipeline(passes, pipeline)) {
            throw std::invalid_argument(llvm::toString(std::move(error)));
        }
    }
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

void JNICALL writeModule(JNIEnv *env, jclass, jlong id, jstring fileName, jboolean bitcode) {
    guarded(env, [&] {
        auto &m = module(id);
        if (bitcode) requireValidModule(m);
        const auto path = utf8(env, fileName);
        if (auto error = llvm::writeToOutput(path, [&](llvm::raw_ostream &out) -> llvm::Error {
                writeIr(m, out, bitcode);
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
    });
}

jbyteArray JNICALL serializeModule(JNIEnv *env, jclass, jlong id, jboolean bitcode) {
    llvm::SmallVector<char, 0> bytes;
    guarded(env, [&] {
        auto &m = module(id);
        if (bitcode) requireValidModule(m);
        llvm::raw_svector_ostream out(bytes);
        writeIr(m, out, bitcode);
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
        const auto triple = utf8(env, target);
        auto machine = createTargetMachine(triple);
        if (!machine) throw std::invalid_argument("Missing LLVM module target");
        m.setTargetTriple(triple);
        m.setDataLayout(machine->createDataLayout());
    });
}

jstring JNICALL moduleTriple(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] { return toJavaString(env, module(id).getTargetTriple()); });
}

jstring JNICALL moduleDataLayout(JNIEnv *env, jclass, jlong id) {
    return guarded(env, [&] {
        return toJavaString(env, module(id).getDataLayout().getStringRepresentation());
    });
}

void JNICALL runModule(JNIEnv *env, jclass, jlong id, jint level, jobjectArray pipelines) {
    guarded(env, [&] {
        auto &m = module(id);
        requireValidModule(m);
        ScopedDiagnostics diagnostics(m.getContext());
        auto machine = createTargetMachine(m.getTargetTriple());
        llvm::PassBuilder builder(machine.get());
        Analyses analyses(builder);
        llvm::ModulePassManager passes;
        if (level >= 0) {
            auto opt = optimizationLevel(level);
            passes = opt == llvm::OptimizationLevel::O0
                ? builder.buildO0DefaultPipeline(opt)
                : builder.buildPerModuleDefaultPipeline(opt);
        }
        parsePipelines(env, builder, passes, pipelines);
        passes.run(m, analyses.modules);
        diagnostics.check("LLVM module pass failed");
        requireValidModule(m);
    });
}

void JNICALL runFunction(JNIEnv *env, jclass, jlong id, jlong expectedModule, jint level,
                         jobjectArray pipelines) {
    guarded(env, [&] {
        auto &f = asFunction(id);
        auto *m = f.getParent();
        if (!m || (expectedModule && m != &module(expectedModule))) {
            throw std::invalid_argument("The LLVM function must belong to the pass manager's module");
        }
        if (f.isDeclaration()) throw std::invalid_argument("A function definition is required");
        requireValidModule(*m);
        ScopedDiagnostics diagnostics(m->getContext());
        auto machine = createTargetMachine(m->getTargetTriple());
        llvm::PassBuilder builder(machine.get());
        Analyses analyses(builder);
        llvm::FunctionPassManager passes;
        if (level >= 0) {
            auto opt = optimizationLevel(level);
            if (opt == llvm::OptimizationLevel::O0) {
                throw std::invalid_argument("The LLVM function simplification pipeline requires optimization");
            }
            passes = builder.buildFunctionSimplificationPipeline(opt, llvm::ThinOrFullLTOPhase::None);
        }
        parsePipelines(env, builder, passes, pipelines);
        passes.run(f, analyses.functions);
        diagnostics.check("LLVM function pass failed");
        requireValidModule(*m);
    });
}

jlong JNICALL linkCopies(JNIEnv *env, jclass, jlong destination, jlong source) {
    return guarded(env, [&]() -> jlong {
        auto &dst = module(destination);
        auto &src = module(source);
        if (&dst == &src || &dst.getContext() != &src.getContext()) {
            throw std::invalid_argument("LLVM linking requires two distinct modules in one context");
        }
        if (!dst.getTargetTriple().empty() && !src.getTargetTriple().empty()
                && dst.getTargetTriple() != src.getTargetTriple()) {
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

jboolean JNICALL dominates(JNIEnv *env, jclass, jlong fn, jlong first, jlong second) {
    return guarded(env, [&]() -> jboolean {
        auto &f = asFunction(fn);
        auto &a = blockInFunction(first, f);
        auto &b = blockInFunction(second, f);
        requireValidFunction(f);
        return llvm::DominatorTree(f).dominates(&a, &b) ? JNI_TRUE : JNI_FALSE;
    });
}

jlong JNICALL immediateDominator(JNIEnv *env, jclass, jlong fn, jlong block) {
    return guarded(env, [&]() -> jlong {
        auto &f = asFunction(fn);
        auto &bb = blockInFunction(block, f);
        requireValidFunction(f);
        const llvm::DominatorTree tree(f);
        const auto *node = tree.getNode(&bb);
        const auto *idom = node ? node->getIDom() : nullptr;
        return idom ? rememberValue(idom->getBlock()) : 0;
    });
}

jint JNICALL loopDepth(JNIEnv *env, jclass, jlong fn, jlong block) {
    return guarded(env, [&]() -> jint {
        auto &f = asFunction(fn);
        auto &bb = blockInFunction(block, f);
        requireValidFunction(f);
        const llvm::DominatorTree tree(f);
        return static_cast<jint>(llvm::LoopInfo(tree).getLoopDepth(&bb));
    });
}

jlong JNICALL loopHeader(JNIEnv *env, jclass, jlong fn, jlong block) {
    return guarded(env, [&]() -> jlong {
        auto &f = asFunction(fn);
        auto &bb = blockInFunction(block, f);
        requireValidFunction(f);
        const llvm::DominatorTree tree(f);
        const llvm::LoopInfo loops(tree);
        const auto *loop = loops.getLoopFor(&bb);
        return loop ? rememberValue(loop->getHeader()) : 0;
    });
}

} // namespace

bool registerPasses(JNIEnv *env) {
    const JNINativeMethod methods[] = {
        IR_JNI_METHOD("parseModule", "(JLjava/lang/String;)J", parseModule),
        IR_JNI_METHOD("writeModule", "(JLjava/lang/String;Z)V", writeModule),
        IR_JNI_METHOD("serializeModule", "(JZ)[B", serializeModule),
        IR_JNI_METHOD("verifyModule", "(J)Ljava/lang/String;", verifyModule),
        IR_JNI_METHOD("printModule", "(J)Ljava/lang/String;", printModule),
        IR_JNI_METHOD("configureModule", "(JLjava/lang/String;)V", configureModule),
        IR_JNI_METHOD("moduleTriple", "(J)Ljava/lang/String;", moduleTriple),
        IR_JNI_METHOD("moduleDataLayout", "(J)Ljava/lang/String;", moduleDataLayout),
        IR_JNI_METHOD("runModule", "(JI[Ljava/lang/String;)V", runModule),
        IR_JNI_METHOD("runFunction", "(JJI[Ljava/lang/String;)V", runFunction),
        IR_JNI_METHOD("linkCopies", "(JJ)J", linkCopies),
        IR_JNI_METHOD("dominates", "(JJJ)Z", dominates),
        IR_JNI_METHOD("immediateDominator", "(JJ)J", immediateDominator),
        IR_JNI_METHOD("loopDepth", "(JJ)I", loopDepth),
        IR_JNI_METHOD("loopHeader", "(JJ)J", loopHeader),
    };
    return registerMethods(env, "gd/script/justclang/llvm/PassNative", methods, std::size(methods));
}

} // namespace justclang::ir
