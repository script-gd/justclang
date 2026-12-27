# SPDX-License-Identifier: LGPL-3.0-only
"""Pinned source specializations for the in-process Wasm backend."""
from pathlib import Path
import subprocess
import tarfile

BINARYEN = "version_125"
SHA256 = "36177034ef0f0d826fd7dc9ab9d92ef20190a79d69856f764151ffe9c11d7350"
URL = f"https://codeload.github.com/WebAssembly/binaryen/tar.gz/refs/tags/{BINARYEN}"


def patch_lld(source: Path):
    driver = source / "lld/wasm/Driver.cpp"
    text = driver.read_text(encoding="utf-8")
    anchor = "  lazyBitcodeFiles.clear();\n  syntheticFunctions.clear();"
    if text.count(anchor) != 1:
        raise RuntimeError("Expected LLVM 22.1.8 wasm::Ctx::reset")
    # The next lldMain invocation may add new bitcode even if this one ran LTO.
    driver.write_text(text.replace(anchor, "  lazyBitcodeFiles.clear();\n"
                                   "  BitcodeFile::doneLTO = false;\n"
                                   "  syntheticFunctions.clear();"), encoding="utf-8", newline="\n")


def specialize_passes(path: Path):
    # Retain upstream pass creation, per-function cloning and IR fixups. The
    # generic registry and optimization pipelines reference every other pass.
    text = path.read_text(encoding="utf-8")

    def replace(start, end, body):
        nonlocal text
        a = text.index(start)
        b = text.index(end, a + len(start))
        text = text[:a] + body + text[b:]

    replace("void PassRegistry::registerPasses()", "void PassRunner::add(std::string", """
void PassRegistry::registerPasses() {
  registerPass("asyncify", "", createAsyncifyPass);
  registerPass("flatten", "", createFlattenPass);
  registerPass("dce", "", createDeadCodeEliminationPass);
  registerPass("simplify-locals-nostructure", "", createSimplifyLocalsNoStructurePass);
  registerPass("vacuum", "", createVacuumPass);
  registerPass("reorder-locals", "", createReorderLocalsPass);
  registerPass("strip-debug", "", createStripDebugPass);
  registerPass("strip-producers", "", createStripProducersPass);
}

void PassRunner::addDefaultFunctionOptimizationPasses() {
  Fatal() << "Only unoptimized Asyncify is available";
}

""")
    # An uncaught worker exception terminates the JVM. Nested passes (including
    # call graph analysis) must propagate errors on the calling thread as well.
    replace("void PassRunner::addDefaultGlobalOptimizationPostPasses()",
            "void PassRunner::runOnFunction", """
void PassRunner::run() {
  for (auto& pass : passes) {
    if (!pass->isFunctionParallel()) {
      runPass(pass.get());
    } else {
      for (auto& func : wasm->functions) {
        if (!func->imported()) {
          runPassOnFunction(pass.get(), func.get());
        }
      }
    }
  }
}

""")
    replace("  if (pass->invalidatesDWARF()", "  passes.emplace_back", "")
    replace("  auto passDebug = getPassDebug();", "  auto instance = pass->create();", "")
    replace("  if (extraFunctionValidation)", "void PassRunner::handleAfterEffects", "}\n\n")
    replace("int PassRunner::getPassDebug()", "bool Pass::hasArgument", """
int PassRunner::getPassDebug() { return 0; }
bool PassRunner::shouldPreserveDWARF() { return false; }

""")
    path.write_text(text, encoding="utf-8", newline="\n")


def prepare(work: Path, windows: bool, sha_file, archive=None) -> Path:
    if archive is None:
        archive = work / "binaryen.tar.gz"
        subprocess.run(["curl.exe" if windows else "curl", "--fail", "--location",
                        "--retry", "3", "--output", archive, URL], check=True)
    if sha_file(archive) != SHA256:
        raise RuntimeError("Binaryen source digest mismatch")
    root = work / "binaryen"
    with tarfile.open(archive, "r:gz") as source:
        for entry in source:
            if not entry.isfile():
                continue
            path = entry.name.split("/", 1)[1]
            if path.startswith(("src/", "third_party/FP16/include/")):
                entry.name = path
                source.extract(entry, root, filter="data")
    specialize_passes(root / "src/passes/pass.cpp")
    # COFF resolves references before dropping unused functions. Keep the
    # operation name in the two debug paths that otherwise need the WAT printer.
    for file, expression, replacement in (
        ("wasm/wasm.cpp", "std::cout << *this", "std::cout << getExpressionName(this)"),
        ("ir/intrinsics.cpp", '<< "): " << *call;', '<< "): " << getExpressionName(call);'),
    ):
        path = root / "src" / file
        source = path.read_text(encoding="utf-8")
        if source.count(expression) != 1:
            raise RuntimeError(f"Unexpected expression printer in {file}")
        path.write_text(source.replace(expression, replacement), encoding="utf-8", newline="\n")
    # Capture messages per call without redirecting stderr for the entire JVM.
    for file in ("passes/Asyncify.cpp", "wasm/wasm-binary.cpp"):
        path = root / "src" / file
        source = path.read_text(encoding="utf-8")
        source = ("#include <ostream>\nnamespace justclang { std::ostream &binaryenDiagnostics(); }\n"
                  + source.replace("std::cerr", "justclang::binaryenDiagnostics()"))
        # JNI lists are literal strings. Never interpret @names as response files.
        source = source.replace("read_possible_response_file(", "(")
        path.write_text(source, encoding="utf-8", newline="\n")
    return root
