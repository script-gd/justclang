// SPDX-License-Identifier: LGPL-3.0-only
// Adapted from script-gd/probe-env, commit 0c50d7641fc24b8e030f36ac625aa3115dc84a16.
#include <stdexcept>
#include <jni.h>
#include <clang/Basic/Diagnostic.h>
#include <clang/Basic/DiagnosticOptions.h>
#ifdef GDCC_CLANG_C_ONLY
#include <clang/Basic/LangOptions.h>
#include <clang/Basic/TargetOptions.h>
#include <clang/Frontend/FrontendOptions.h>
#include <clang/Lex/PreprocessorOptions.h>
#include <llvm/TargetParser/Triple.h>
#endif
#include <clang/CodeGen/CodeGenAction.h>
#include <clang/Driver/Compilation.h>
#include <clang/Driver/Driver.h>
#include <clang/Driver/Job.h>
#include <clang/Frontend/CompilerInstance.h>
#include <clang/Frontend/CompilerInvocation.h>
#include <clang/Frontend/TextDiagnosticPrinter.h>
#include <lld/Common/Driver.h>
#include <llvm/ADT/ArrayRef.h>
#include <llvm/BinaryFormat/Magic.h>
#include <llvm/Object/ArchiveWriter.h>
#include <llvm/Support/Caching.h>
#include <llvm/Support/CrashRecoveryContext.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/ErrorHandling.h>
#include <llvm/Support/FileSystem.h>
#include <llvm/Support/MemoryBuffer.h>
#include <llvm/Support/Path.h>
#include <llvm/Support/Process.h>
#include <llvm/Support/TargetSelect.h>
#include <llvm/Support/VirtualFileSystem.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/TargetParser/Host.h>
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <exception>
#include <functional>
#include <limits>
#include <memory>
#include <mutex>
#include <optional>
#include <sstream>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>
#include <vector>
#ifndef _WIN32
#include <signal.h>
#else
#include <windows.h>
#include <stdlib.h>
#endif

LLD_HAS_DRIVER(elf)
LLD_HAS_DRIVER(coff)
LLD_HAS_DRIVER(mingw)
LLD_HAS_DRIVER(macho)
LLD_HAS_DRIVER(wasm)

namespace justclang::ir {
void initializeTargetsOnce();
bool registerCore(JNIEnv *);
bool registerBuilder(JNIEnv *);
bool registerPasses(JNIEnv *);
bool registerMetadata(JNIEnv *);
bool registerConstants(JNIEnv *);
bool registerAbi(JNIEnv *);
bool registerSymbols(JNIEnv *);
bool registerCfg(JNIEnv *);
bool registerIntrinsics(JNIEnv *);
bool registerDebug(JNIEnv *);
bool registerAnalysis(JNIEnv *);
bool registerTransforms(JNIEnv *);
bool registerCfgTransforms(JNIEnv *);
}

namespace {
struct Result { int code = 1; bool canRunAgain = true; std::string diagnostics; };

class PassCallbackInProgress : public std::logic_error {
public:
    PassCallbackInProgress()
        : std::logic_error("LLVM calls during a Java pass callback must use its calling thread") {}
};

class CompilerGate {
    std::mutex mutex;
    std::condition_variable changed;
    bool owned = false;
    bool callbackActive = false;

public:
    void lock() {
        std::unique_lock<std::mutex> lock(mutex);
        changed.wait(lock, [&] { return !owned || callbackActive; });
        if (callbackActive) throw PassCallbackInProgress();
        owned = true;
    }

    void unlock() {
        {
            std::lock_guard<std::mutex> lock(mutex);
            owned = false;
        }
        changed.notify_one();
    }

    void setCallbackActive(bool active) {
        {
            std::lock_guard<std::mutex> lock(mutex);
            callbackActive = active;
        }
        // Waiting workers must fail promptly even if they entered during a native stage.
        if (active) changed.notify_all();
    }
};

CompilerGate gate;
thread_local bool pipelineOwnsGate = false;
std::once_flag initTargets;
std::atomic<bool> poisoned{false};
const lld::DriverDef drivers[] = {
    {lld::Gnu, &lld::elf::link}, {lld::WinLink, &lld::coff::link},
    {lld::MinGW, &lld::mingw::link}, {lld::Darwin, &lld::macho::link},
    {lld::Wasm, &lld::wasm::link},
};

// The handler is process-global. It is installed only while the serialized
// compiler or linker operation is active. Never call Java or throw a C++ exception from it.
struct FatalState { char message[1024] = {}; };
void fatalHandler(void *opaque, const char *reason, bool) {
    auto *state = static_cast<FatalState *>(opaque);
    if (auto *context = llvm::CrashRecoveryContext::GetCurrent()) {
        const auto n = std::min(std::strlen(reason), sizeof(state->message) - 1);
        std::memcpy(state->message, reason, n);
        state->message[n] = '\0';
        context->HandleExit(71);
    }
    // Fatal on another LLVM thread cannot be caught by this TLS context.
    // Returning deliberately leaves LLVM's normal abort/exit behavior intact.
}

// Calls using LLVM's global error handler share gate. The Support patches
// limit recovery to explicit exits and leave JVM signal handlers installed.
class RecoveryScope {
public:
    explicit RecoveryScope(FatalState &fatal) {
        llvm::CrashRecoveryContext::Enable();
        llvm::install_fatal_error_handler(fatalHandler, &fatal);
    }
    ~RecoveryScope() {
        llvm::remove_fatal_error_handler();
        llvm::CrashRecoveryContext::Disable();
    }
    RecoveryScope(const RecoveryScope &) = delete;
    RecoveryScope &operator=(const RecoveryScope &) = delete;
};

bool runRecoverably(llvm::CrashRecoveryContext &crc, llvm::function_ref<void()> operation,
                    std::exception_ptr &exception) {
    // LLVM Support is built without C++ exception handling. Catch before
    // control would unwind through CrashRecoveryContext::RunSafely.
    return crc.RunSafely([&] {
        try {
            operation();
        } catch (...) {
            exception = std::current_exception();
        }
    });
}

std::vector<const char *> ptrs(const std::vector<std::string> &args) {
    std::vector<const char *> out;
    out.reserve(args.size());
    for (const auto &s : args) out.push_back(s.c_str());
    return out;
}

enum : int {
    CompileCObject = 0,
    EmitLlvmText = 5,
    EmitLlvmBitcode = 6,
    CompileIrObject = 7,
    QueryClangTarget = 8,
    EmitIrThinBitcode = 9,
};

bool isClangOperation(int operation) {
    return operation == CompileCObject || operation == EmitLlvmText ||
           operation == EmitLlvmBitcode || operation == CompileIrObject ||
           operation == QueryClangTarget || operation == EmitIrThinBitcode;
}

#ifdef GDCC_CLANG_C_ONLY
// The C-only ablation changes compiler implementation assumptions. Fail
// explicitly before entering the reduced frontend; these are contract checks,
// not the size-reduction patch itself. This probe is not a sandbox.
bool cOnlyTriple(llvm::StringRef text) {
    llvm::Triple triple(llvm::Triple::normalize(text));
    if (triple.getArch() == llvm::Triple::wasm32 && triple.isOSBinFormatWasm()) return true;
    return (triple.getArch() == llvm::Triple::x86_64 ||
            triple.getArch() == llvm::Triple::aarch64) &&
           (triple.isOSLinux() || triple.isOSWindows() || triple.isMacOSX());
}

bool cOnlyArgs(llvm::ArrayRef<const char *> args, bool irInput, llvm::raw_ostream &log) {
    auto reject = [&](llvm::StringRef arg) {
        log << "GDCC C-only: unsupported compiler argument: " << arg << '\n';
        return false;
    };
    for (size_t i = 0; i < args.size(); ++i) {
        llvm::StringRef s(args[i]);
        if (s == "-x") {
            if (++i >= args.size()) return reject(s);
            llvm::StringRef lang(args[i]);
            if (lang != "c" && lang != "cpp-output" && !(irInput && lang == "ir"))
                return reject(lang);
        } else if (s == "-xc++" || s == "-xobjective-c" || s == "-xobjective-c++" ||
                   s == "-xcuda" || s == "-xhip" || s == "-xhlsl" || s == "-xassembler") {
            return reject(s);
        } else if (s == "-target" || s == "--target" || s == "-triple") {
            if (++i >= args.size() || !cOnlyTriple(args[i])) return reject(s);
        } else if (s.starts_with("--target=") || s.starts_with("-target=")) {
            if (!cOnlyTriple(s.split('=').second)) return reject(s);
        } else if ((s.starts_with("-std=") || s.starts_with("--std=")) &&
                   s.contains("++")) {
            return reject(s);
        } else if (s.starts_with("@") ||
                   s.starts_with("-fopenmp") || s.starts_with("-fopenacc") ||
                   s == "-fexperimental-new-constant-interpreter" ||
                   s == "--config" || s.starts_with("--config=") ||
                   s == "-working-directory" || s.starts_with("-working-directory=") ||
                   s.starts_with("-fobjc") || s.starts_with("-fcuda") ||
                   s.starts_with("--cuda") || s.starts_with("-fhip") ||
                   s.starts_with("--hip") || s.starts_with("-fsycl") ||
                   s.starts_with("-fhlsl") || s.starts_with("--offload") ||
                   s.starts_with("-foffload") ||
                   s == "-include-pch" || s == "-include-pth" ||
                   s == "-fmodules" || s == "-fcxx-modules" ||
                   s.starts_with("-fmodule-file") || s.starts_with("-fmodule-map-file") ||
                   s.starts_with("-fprebuilt-module-path") || s == "-ast-merge") {
            return reject(s);
        }
    }
    return true;
}
#endif

int clangCompile(int operation, llvm::ArrayRef<const char *> argv, llvm::raw_ostream &log) {
    if (argv.size() < 2) { log << "Missing Clang driver argv\n"; return 2; }
#ifdef GDCC_CLANG_C_ONLY
    const bool irInput = operation == CompileIrObject || operation == EmitIrThinBitcode;
    if (!cOnlyArgs(argv.drop_front(), irInput, log)) return 2;
#endif
    // Do not call Driver::ExecuteCompilation(), driver main, or cc1_main.
    clang::DiagnosticOptions driverOptions;
    clang::TextDiagnosticPrinter driverPrinter(log, driverOptions);
    clang::DiagnosticsEngine driverDiags(clang::DiagnosticIDs::create(), driverOptions,
                                         &driverPrinter, false);
    // A physical VFS owns its logical working directory. The default Clang
    // driver VFS would call real chdir() for -working-directory.
    llvm::IntrusiveRefCntPtr<llvm::vfs::FileSystem> fs(
        llvm::vfs::createPhysicalFileSystem().release());
    clang::driver::Driver driver(argv[0], llvm::sys::getDefaultTargetTriple(),
                                 driverDiags, "JustClang", fs);
    std::unique_ptr<clang::driver::Compilation> plan(driver.BuildCompilation(argv));
    if (!plan || plan->containsError() || driverDiags.hasErrorOccurred()) return 1;
    if (plan->getJobs().size() != 1) {
        log << "Expected exactly one compiler job, never an external job\n"; return 2;
    }
    const auto &job = *plan->getJobs().begin();
    llvm::ArrayRef<const char *> cc1(job.getArguments());
    if (cc1.empty() || llvm::StringRef(cc1.front()) != "-cc1") {
        log << "Expected integrated Clang frontend job\n"; return 2;
    }
    // Clang adds -flto-unit alongside -flto=thin. Only allow this pair
    // when the driver selected ThinLTO for explicit bitcode emission.
    const bool thinBitcode = (operation == EmitLlvmBitcode || operation == EmitIrThinBitcode) &&
                             driver.getLTOMode() == clang::driver::LTOK_Thin;
    // Passes and plugins can change process state. Reject compiler-side
    // backend option injection and loading extra code into the JVM.
    for (const char *arg : cc1) {
        llvm::StringRef s(arg);
        if (thinBitcode && (s == "-flto=thin" || s == "-flto-unit")) continue;
        if (s == "-mllvm" || s == "-load" || s == "-plugin" || s == "-add-plugin" ||
            s.starts_with("-fpass-plugin=") || s.starts_with("-flto")) {
            log << "Unsupported global/plugin/LTO option: " << s << '\n'; return 2;
        }
    }
#ifdef GDCC_CLANG_C_ONLY
    if (!cOnlyArgs(cc1.drop_front(), irInput, log)) return 2;
#endif
    auto invocation = std::make_shared<clang::CompilerInvocation>();
    if (!clang::CompilerInvocation::CreateFromArgs(*invocation, cc1.drop_front(), driverDiags, argv[0]))
        return 1;
#ifdef GDCC_CLANG_C_ONLY
    const auto &lang = invocation->getLangOpts();
    const auto &inputs = invocation->getFrontendOpts().Inputs;
    const auto expectedLanguage = irInput ? clang::Language::LLVM_IR : clang::Language::C;
    if (inputs.size() != 1 ||
        inputs.front().getKind().getLanguage() != expectedLanguage ||
        inputs.front().getKind().getFormat() != clang::InputKind::Source ||
        lang.Modules || !invocation->getPreprocessorOpts().ImplicitPCHInclude.empty() ||
        !invocation->getFrontendOpts().ModuleFiles.empty() ||
        !invocation->getFrontendOpts().ASTMergeFiles.empty() ||
        lang.CPlusPlus || lang.ObjC || lang.OpenMP || lang.OpenACC ||
        lang.CUDA || lang.HIP || lang.SYCLIsDevice || lang.SYCLIsHost ||
        lang.HLSL || !cOnlyTriple(invocation->getTargetOpts().Triple)) {
        log << "Expected one " << (irInput ? "LLVM IR" : "C source")
            << " input for a supported target\n";
        return 2;
    }
#endif
    auto expectedAction = clang::frontend::EmitObj;
    if (operation == EmitLlvmText)
        expectedAction = clang::frontend::EmitLLVM;
    else if (operation == EmitLlvmBitcode || operation == EmitIrThinBitcode)
        expectedAction = clang::frontend::EmitBC;
    if (operation == EmitIrThinBitcode &&
        (!thinBitcode || !invocation->getCodeGenOpts().PrepareForThinLTO ||
         invocation->getCodeGenOpts().DisableLLVMPasses ||
         !invocation->getCodeGenOpts().ThinLTOIndexFile.empty())) {
        log << "Expected a ThinLTO pre-link bitcode emission with LLVM passes enabled\n";
        return 2;
    }
    if (invocation->getFrontendOpts().ProgramAction != expectedAction) {
        log << "Clang frontend action does not match the requested output\n";
        return 2;
    }
    if (operation == QueryClangTarget) {
        log << invocation->getTargetOpts().Triple;
        return 0;
    }
    // The CLI defaults to intentionally leaking compiler state at process exit.
    invocation->getFrontendOpts().DisableFree = false;
    invocation->getCodeGenOpts().DisableFree = false;
    clang::CompilerInstance compiler(std::move(invocation));
    compiler.setVerboseOutputStream(log);
    compiler.createVirtualFileSystem(std::move(fs), &driverPrinter);
    compiler.createDiagnostics(new clang::TextDiagnosticPrinter(log, compiler.getDiagnosticOpts()));
    if (!compiler.hasDiagnostics()) return 1;
    compiler.createFileManager();
    std::unique_ptr<clang::CodeGenAction> action;
    if (expectedAction == clang::frontend::EmitLLVM)
        action = std::make_unique<clang::EmitLLVMAction>();
    else if (expectedAction == clang::frontend::EmitBC)
        action = std::make_unique<clang::EmitBCAction>();
    else
        action = std::make_unique<clang::EmitObjAction>();
    const bool ok = compiler.ExecuteAction(*action);
    return ok && !compiler.getDiagnostics().hasErrorOccurred() ? 0 : 1;
}

std::string signalSnapshot() {
    std::ostringstream out;
#ifndef _WIN32
    // Query every available signal disposition without changing it.
    for (int sig = 1; sig < NSIG; ++sig) {
        struct sigaction sa{};
        if (sigaction(sig, nullptr, &sa) == 0) {
            out << sig << ":handler=" << static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(sa.sa_sigaction))
                << ",flags=" << static_cast<unsigned>(sa.sa_flags) << ",mask=";
            for (int n = 1; n < NSIG; ++n) if (sigismember(&sa.sa_mask, n) == 1) out << n << ',';
            out << '\n';
        }
    }
#else
    // Windows has no public enumeration/query API for arbitrary VEH/SEH
    // handlers. These limited process/CRT settings are observables, not proof
    // that the JVM's exception handlers have not changed.
    out << "process_error_mode=" << GetErrorMode() << '\n';
    out << "thread_error_mode=" << GetThreadErrorMode() << '\n';
#ifdef _MSC_VER
    out << "bridge_crt_abort_behavior=" << _set_abort_behavior(0, 0) << '\n';
    out << "bridge_crt_error_mode=" << _set_error_mode(_REPORT_ERRMODE) << '\n';
#endif
#endif
    return out.str();
}

int writeStaticArchive(llvm::ArrayRef<const char *> argv, llvm::raw_ostream &log) {
    if (argv.size() < 3) {
        log << "Static archive requires an output path and at least one object\n";
        return 2;
    }
    const llvm::StringRef format(argv[0]);
    llvm::object::Archive::Kind kind;
    llvm::file_magic objectType;
    if (format == "gnu") {
        kind = llvm::object::Archive::K_GNU;
        objectType = llvm::file_magic::elf_relocatable;
    } else if (format == "wasm") {
        kind = llvm::object::Archive::K_GNU;
        objectType = llvm::file_magic::wasm_object;
    } else if (format == "coff") {
        kind = llvm::object::Archive::K_COFF;
        objectType = llvm::file_magic::coff_object;
    } else if (format == "darwin") {
        kind = llvm::object::Archive::K_DARWIN;
        objectType = llvm::file_magic::macho_object;
    } else {
        log << "Unknown static archive format: " << format << '\n';
        return 2;
    }
    const llvm::StringRef output(argv[1]);
    if (!llvm::sys::path::is_absolute(output)) {
        log << "Static archive output path must be absolute\n";
        return 2;
    }
    std::vector<llvm::NewArchiveMember> members;
    members.reserve(argv.size() - 2);
    for (llvm::StringRef input : argv.drop_front(2)) {
        if (!llvm::sys::path::is_absolute(input) ||
            input == output || llvm::sys::fs::equivalent(output, input)) {
            log << "Static archive member must be an absolute object path "
                   "distinct from the output: " << input << '\n';
            return 2;
        }
        auto member = llvm::NewArchiveMember::getFile(input, /*Deterministic=*/true);
        if (!member) {
            log << input << ": " << llvm::toString(member.takeError()) << '\n';
            return 1;
        }
        if (llvm::identify_magic(member->Buf->getBuffer()) != objectType) {
            log << input << ": object format does not match " << format << " archive\n";
            return 1;
        }
        member->MemberName = llvm::sys::path::filename(member->MemberName);
        members.push_back(std::move(*member));
    }
    const auto warning = [&](llvm::Error error) {
        log << "Static archive warning: " << llvm::toString(std::move(error)) << '\n';
    };
    if (llvm::Error error = llvm::writeArchive(
            output, members, llvm::SymtabWritingMode::NormalSymtab,
            kind, /*Deterministic=*/true, /*Thin=*/false,
            /*OldArchiveBuf=*/nullptr, /*IsEC=*/std::nullopt, warning)) {
        log << "Static archive failed: " << llvm::toString(std::move(error)) << '\n';
        return 1;
    }
    return 0;
}

Result runNative(int op, const std::vector<std::string> &args) {
    // Allow a read-only platform snapshot after an explicit LLVM exit so CI
    // can compare process state before and after the engine becomes poisoned.
    if (op == 4) return {0, true, signalSnapshot()};
    if (!isClangOperation(op) && op != 1 && op != 2)
        return {2, true, "Unknown JustClang operation"};
    Result result;
    auto argv = ptrs(args);
    // All native library calls are on a native thread (no JNIEnv on it). This
    // does NOT isolate native memory or process-global signal dispositions.
    std::thread worker([&] {
        FatalState fatal;
        llvm::raw_string_ostream diagnostics(result.diagnostics);
        {
            RecoveryScope recovery(fatal);
            llvm::CrashRecoveryContext crc;
            crc.DumpStackAndCleanupOnFailure = false;
            bool returned = true;
            std::exception_ptr exception;
            try {
                returned = runRecoverably(crc, [&] {
                    if (isClangOperation(op)) {
                        justclang::ir::initializeTargetsOnce();
                        result.code = clangCompile(op, argv, diagnostics);
                        return;
                    }
                    if (op == 2) {
                        result.code = writeStaticArchive(argv, diagnostics);
                        return;
                    }
                    auto linkArgs = argv;
                    const llvm::StringRef program = argv.front();
                    // Keep code generation on the native recovery thread.
                    linkArgs.push_back(program == "lld-link" ? "/threads:1" : "--threads=1");
                    (void)llvm::takeJustClangCacheFailures();
                    auto linked = lld::lldMain(linkArgs, diagnostics, diagnostics, drivers);
                    if (unsigned failures = llvm::takeJustClangCacheFailures())
                        diagnostics << "warning: ThinLTO cache I/O failed (" << failures
                                    << " operations); continuing without affected entries\n";
                    result.code = linked.retCode;
                    result.canRunAgain = linked.canRunAgain;
                }, exception);
                if (exception) std::rethrow_exception(exception);
            } catch (const std::exception &e) {
                result.code = 73;
                result.canRunAgain = false;
                diagnostics << "C++ exception at bridge boundary: " << e.what() << '\n';
            } catch (...) {
                result.code = 73;
                result.canRunAgain = false;
                diagnostics << "Unknown C++ exception at bridge boundary\n";
            }
            if (!returned) {
                result.code = crc.RetCode;
                result.canRunAgain = false;
                diagnostics << "CRC stopped native operation; code=" << crc.RetCode << '\n';
            }
        }
        if (fatal.message[0]) diagnostics << "LLVM fatal: " << fatal.message << '\n';
        if (!result.canRunAgain) diagnostics << "Native engine marked poisoned\n";
    });
    worker.join();
    if (!result.canRunAgain) poisoned = true;
    return result;
}

void appendUtf8(std::string &text, uint32_t ch) {
    if (ch <= 0x7f) {
        text.push_back(static_cast<char>(ch));
    } else if (ch <= 0x7ff) {
        text.push_back(static_cast<char>(0xc0 | (ch >> 6)));
        text.push_back(static_cast<char>(0x80 | (ch & 0x3f)));
    } else if (ch <= 0xffff) {
        text.push_back(static_cast<char>(0xe0 | (ch >> 12)));
        text.push_back(static_cast<char>(0x80 | ((ch >> 6) & 0x3f)));
        text.push_back(static_cast<char>(0x80 | (ch & 0x3f)));
    } else {
        text.push_back(static_cast<char>(0xf0 | (ch >> 18)));
        text.push_back(static_cast<char>(0x80 | ((ch >> 12) & 0x3f)));
        text.push_back(static_cast<char>(0x80 | ((ch >> 6) & 0x3f)));
        text.push_back(static_cast<char>(0x80 | (ch & 0x3f)));
    }
}

bool readUtf8(JNIEnv *env, jstring input, std::string &result) {
    const jsize length = env->GetStringLength(input);
    std::vector<jchar> utf16(static_cast<size_t>(length));
    if (length != 0) {
        env->GetStringRegion(input, 0, length, utf16.data());
        if (env->ExceptionCheck()) return false;
    }
    result.reserve(utf16.size());
    for (size_t i = 0; i < utf16.size(); ++i) {
        uint32_t ch = utf16[i];
        if (ch == 0) return false;
        if (ch >= 0xd800 && ch <= 0xdbff) {
            if (i + 1 == utf16.size()) return false;
            const uint32_t low = utf16[++i];
            if (low < 0xdc00 || low > 0xdfff) return false;
            ch = 0x10000 + ((ch - 0xd800) << 10) + (low - 0xdc00);
        } else if (ch >= 0xdc00 && ch <= 0xdfff) {
            return false;
        }
        appendUtf8(result, ch);
    }
    return true;
}

jstring javaDiagnostics(JNIEnv *env, jclass string, const std::string &message) {
    if (message.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        jclass type = env->FindClass("java/lang/IllegalStateException");
        if (type) env->ThrowNew(type, "JustClang diagnostics exceed the JVM array limit");
        return nullptr;
    }
    const auto size = static_cast<jsize>(message.size());
    jbyteArray bytes = env->NewByteArray(size);
    if (!bytes) return nullptr;
    if (size != 0) {
        env->SetByteArrayRegion(bytes, 0, size,
                               reinterpret_cast<const jbyte *>(message.data()));
        if (env->ExceptionCheck()) return nullptr;
    }
    jclass charsets = env->FindClass("java/nio/charset/StandardCharsets");
    if (!charsets) return nullptr;
    jfieldID utf8 = env->GetStaticFieldID(charsets, "UTF_8", "Ljava/nio/charset/Charset;");
    if (!utf8) return nullptr;
    jobject charset = env->GetStaticObjectField(charsets, utf8);
    if (!charset) return nullptr;
    jmethodID ctor = env->GetMethodID(string, "<init>", "([BLjava/nio/charset/Charset;)V");
    if (!ctor) return nullptr;
    return static_cast<jstring>(env->NewObject(string, ctor, bytes, charset));
}

jobjectArray javaResult(JNIEnv *env, const Result &result) {
    jclass string = env->FindClass("java/lang/String");
    if (!string) return nullptr;
    jobjectArray output = env->NewObjectArray(3, string, nullptr);
    if (!output) return nullptr;
    const std::string codeText = std::to_string(result.code);
    jstring code = env->NewStringUTF(codeText.c_str());
    if (!code) return nullptr;
    jstring canRunAgain = env->NewStringUTF(result.canRunAgain ? "true" : "false");
    if (!canRunAgain) return nullptr;
    jstring diagnostics = javaDiagnostics(env, string, result.diagnostics);
    if (!diagnostics) return nullptr;
    jstring entries[] = {code, canRunAgain, diagnostics};
    for (jsize i = 0; i < 3; ++i) {
        env->SetObjectArrayElement(output, i, entries[i]);
        if (env->ExceptionCheck()) return nullptr;
    }
    return output;
}

Result runSerialized(jint operation, const std::vector<std::string> &args) {
    if (pipelineOwnsGate)
        return {2, true, "Clang and LLD cannot run from an LLVM pass callback"};
    std::unique_lock<CompilerGate> lock(gate, std::defer_lock);
    try {
        lock.lock();
    } catch (const PassCallbackInProgress &error) {
        return {2, true, error.what()};
    }
    if (poisoned && operation != 4)
        return {-100, false, "JustClang native compiler must be restarted"};
    if (operation == 1 &&
        (args.empty() ||
         (args.front() != "ld.lld" && args.front() != "lld-link" &&
          args.front() != "ld64.lld" && args.front() != "wasm-ld"))) {
        return {2, true, "LLD argv must begin with ld.lld, lld-link, ld64.lld, or wasm-ld"};
    }
    return runNative(operation, args);
}
} // namespace

namespace justclang::ir {
void initializeTargetsOnce() {
    std::call_once(initTargets, [] {
        LLVMInitializeWebAssemblyTargetInfo();
        LLVMInitializeWebAssemblyTarget();
        LLVMInitializeWebAssemblyTargetMC();
        LLVMInitializeWebAssemblyAsmPrinter();
        LLVMInitializeWebAssemblyAsmParser();
        LLVMInitializeX86TargetInfo();
        LLVMInitializeX86Target();
        LLVMInitializeX86TargetMC();
        LLVMInitializeX86AsmPrinter();
        LLVMInitializeX86AsmParser();
        LLVMInitializeAArch64TargetInfo();
        LLVMInitializeAArch64Target();
        LLVMInitializeAArch64TargetMC();
        LLVMInitializeAArch64AsmPrinter();
        LLVMInitializeAArch64AsmParser();
    });
}

void runIrGuarded(const std::function<void()> &operation) {
    // The recovery target is inside this native call. Functions in this scope
    // must neither invoke user Java code nor transfer control to another thread.
    FatalState fatal;
    std::exception_ptr exception;
    bool returned;
    int recoveryCode = 0;
    {
        std::unique_lock<CompilerGate> lock(gate, std::defer_lock);
        if (!pipelineOwnsGate) lock.lock();
        if (poisoned) throw std::logic_error("JustClang native compiler must be restarted");
        RecoveryScope recovery(fatal);
        llvm::CrashRecoveryContext crc;
        crc.DumpStackAndCleanupOnFailure = false;
        returned = runRecoverably(crc, operation, exception);
        if (!returned) {
            poisoned = true;
            recoveryCode = crc.RetCode;
        }
    }
    if (!returned) {
        if (fatal.message[0]) throw std::logic_error(std::string("LLVM fatal: ") + fatal.message);
        throw std::logic_error("LLVM stopped the IR operation with code " + std::to_string(recoveryCode));
    }
    if (exception) std::rethrow_exception(exception);
}

void runIrPipeline(const std::function<void()> &operation) {
    if (pipelineOwnsGate)
        throw std::logic_error("LLVM pass pipelines cannot run from a pass callback");
    std::lock_guard<CompilerGate> lock(gate);
    if (poisoned) throw std::logic_error("JustClang native compiler must be restarted");
    struct GateOwnership {
        GateOwnership() { pipelineOwnsGate = true; }
        ~GateOwnership() { pipelineOwnsGate = false; }
    } ownership;
    operation();
}

void runIrPassCallback(const std::function<void()> &callback) {
    struct CallbackScope {
        CallbackScope() { gate.setCallbackActive(true); }
        ~CallbackScope() { gate.setCallbackActive(false); }
    } scope;
    callback();
}

bool readJavaUtf8(JNIEnv *env, jstring input, std::string &result) {
    return input && readUtf8(env, input, result);
}

jstring newJavaUtf8(JNIEnv *env, const std::string &message) {
    jclass string = env->FindClass("java/lang/String");
    return string ? javaDiagnostics(env, string, message) : nullptr;
}
} // namespace justclang::ir

namespace justclang { bool registerAsyncify(JNIEnv *env); }

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    void *raw = nullptr;
    if (vm->GetEnv(&raw, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    auto *env = static_cast<JNIEnv *>(raw);
    using namespace justclang::ir;
    return justclang::registerAsyncify(env) && registerCore(env) && registerBuilder(env) && registerPasses(env) &&
           registerMetadata(env) && registerConstants(env) && registerAbi(env) &&
           registerSymbols(env) && registerCfg(env) && registerIntrinsics(env) &&
           registerDebug(env) && registerAnalysis(env) &&
           registerTransforms(env) && registerCfgTransforms(env)
        ? JNI_VERSION_1_8 : JNI_ERR;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_gd_script_justclang_NativeBridge_run(JNIEnv *env, jclass, jint operation,
                                           jobjectArray inputs, jstring executable) {
    try {
        if (!inputs) return javaResult(env, {2, true, "Missing argument array"});
        std::vector<std::string> args;
        const jsize count = env->GetArrayLength(inputs);
        args.reserve(static_cast<size_t>(count) + 2);
        if (isClangOperation(operation)) {
            std::string identity = "clang";
            if (executable) {
                identity.clear();
                if (!readUtf8(env, executable, identity) || identity.empty()) {
                    if (env->ExceptionCheck()) return nullptr;
                    return javaResult(env, {2, true, "Invalid Clang executable identity"});
                }
            }
            args.push_back(std::move(identity));
            args.emplace_back("--no-default-config");
        } else if (operation == 2) {
            std::string format;
            if (!executable || !readUtf8(env, executable, format)) {
                if (env->ExceptionCheck()) return nullptr;
                return javaResult(env, {2, true, "Missing or invalid static archive format"});
            }
            args.push_back(std::move(format));
        }
        for (jsize i = 0; i < count; ++i) {
            auto item = static_cast<jstring>(env->GetObjectArrayElement(inputs, i));
            if (env->ExceptionCheck()) return nullptr;
            if (!item) return javaResult(env, {2, true, "Null argument"});
            std::string argument;
            const bool valid = readUtf8(env, item, argument);
            env->DeleteLocalRef(item);
            if (!valid) {
                if (env->ExceptionCheck()) return nullptr;
                return javaResult(env, {2, true, "Invalid UTF-16 argument or embedded NUL"});
            }
            args.push_back(std::move(argument));
        }
        return javaResult(env, runSerialized(operation, args));
    } catch (const std::exception &e) {
        // Return after unwinding the C++ stack. No JNI call is made by the
        // worker or in the explicit-exit recovery handler.
        poisoned = true;
        if (env->ExceptionCheck()) return nullptr;
        try { return javaResult(env, {73, false, e.what()}); }
        catch (...) { return nullptr; }
    } catch (...) {
        poisoned = true;
        if (env->ExceptionCheck()) return nullptr;
        try { return javaResult(env, {73, false, "Unexpected JustClang exception"}); }
        catch (...) { return nullptr; }
    }
}
