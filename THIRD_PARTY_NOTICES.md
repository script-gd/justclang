# Third-party notices

JustClang's original Java and JNI code, build and packaging scripts are
available under LGPL-3.0-only. See `LICENSE` and `COPYING`.

- LLVM, Clang and LLD 22.1.8 are licensed under Apache-2.0 WITH
  LLVM-exception. JNI distributions include their license. The source is the
  `llvmorg-22.1.8` release of [LLVM](https://github.com/llvm/llvm-project/tree/llvmorg-22.1.8).
  The JustClang native build specifies the exact toolchain integration and
  patches. Its upstream integration snapshot is
  [probe-env 0c50d764](https://github.com/script-gd/probe-env/tree/0c50d7641fc24b8e030f36ac625aa3115dc84a16).
- [Binaryen 125](https://github.com/WebAssembly/binaryen/tree/version_125)
  is distributed under Apache-2.0. The embedded subset specializes the pass
  registry, dispatch, diagnostics and option handling for Asyncify. The included
  FP16 headers are MIT-licensed. See Binaryen-LICENSE and FP16-LICENSE.
- Selected headers from [Emscripten 4.0.10](https://github.com/emscripten-core/emscripten/tree/4.0.10)
  include musl and WASI declarations. See Emscripten-LICENSE,
  Emscripten-musl-COPYRIGHT and the CC0 notice in wasi/api.h.
- The Java XZ decoder is [XZ for Java 1.12](https://tukaani.org/xz/java.html)
  under 0BSD. Its binary and notice come from the corresponding Maven
  dependency.
- Bundled compiler headers and cross-link inputs are built from LLVM and Zig.
  The resource build records the exact inputs and packages the notices of the
  bundled contributors. See the resource build and the distribution's licenses.
  External resource trees and libraries retain their own terms.
- The [Gradle Wrapper](https://github.com/gradle/gradle/tree/v9.1.0) is an
  Apache-2.0 build tool.

The fat and single-host JAR formats support a caller-supplied compatible JNI
library and a caller-supplied resource tree. To rebuild and replace the JNI
library, use the pinned source and commands in the repository. Preserve the
included license and attribution files when redistributing a JAR.
