# Cross-compilation resources

Use a native Python 3.12 or later and the stock Clang, LLD, llvm-readobj, and llvm-lib
tools from LLVM 22.1.8. One host can generate resources for all six desktop targets and both wasm32 targets.
Wasm reuses the Clang headers. The Emscripten profile adds a small set of C
headers from Emscripten 4.0.10 under `clang/include/justclang/emscripten`.
Its include path is enabled only for that profile. No Wasm startup objects,
JavaScript glue or libc archives are included.

```sh
python3 resources/build.py --llvm-bin /usr/lib/llvm-22/bin --out resource-stage
```

The builder validates its Zig 0.15.2 release downloads against SHA-256 values
pinned from the [official release index](https://ziglang.org/download/index.json).
Use `--zig` to supply a local executable, `--zig-source` to supply the verified
source archive, or `--resource-dir` to override the Clang builtin-header
directory. Use `--work` if the checkout path contains spaces or non-ASCII
characters. Zig 0.15.2 emits unquoted trace arguments, so its own executable
and the temporary discovery directory must use ASCII paths without spaces or
quotes. The resource output directory and installed/extracted kit can use spaces.

The script reuses the discovery and replay code pinned to
[probe-env 0c50d76](https://github.com/script-gd/probe-env/tree/0c50d7641fc24b8e030f36ac625aa3115dc84a16).
It uses trace mode to discover Zig's bundled Zig-target libc headers, startup
objects and linker inputs, then compiles and links independent C fixtures
with Clang and LLD after deleting the discovery cache. It checks the format
and architecture of all six outputs and runs the executable on the build
host if it matches the target. Use `--shared-only` to generate a kit without
executable startup resources.

| Target identifiers | ABI and deployment floor | Linker |
| --- | --- | --- |
| `linux-x64`, `linux-arm64` | GNU, glibc 2.17 | ELF |
| `windows-x64`, `windows-arm64` | MinGW ABI, Windows 10 UCRT | COFF |
| `macos-x64`, `macos-arm64` | macOS 11 | Mach-O |

The Windows ARM64 profiles include a separate archive for Clang’s `__clear_cache` libcall. Both shared libraries and executables can use it to call `FlushInstructionCache` from Kernel32.

## Outputs

- `resources-shared.zip` contains the Clang builtin headers, target headers,
  startup objects and link inputs. Its manifest maps logical paths to
  byte-preserving, SHA-256-addressed payloads. Package entry ordering and ZIP
  metadata are fixed.
- `resource-manifest.json` and `resource-summary.json` expose the generated
  profiles and exact archive size and checksum.
- `licenses/` preserves the Zig and LLVM licenses and other applicable
  third-party notices. The headers also retain their own copyright and license
  notices.
- `sources/zig-0.15.2.tar.xz` and `sources/SOURCES.json` provide the pinned
  Zig source release and provenance. Publish these alongside the resource
  package, together with the justclang source and these build instructions,
  for the source form and build procedure for the Zig-generated objects.

The target directory is a relocatable link-time kit. Linux and Windows use
explicit linker input paths and an ordered list of system header directories.
Mach-O also passes the target directory as `-syslibroot` to LLD and explicitly
links Zig's `libSystem.tbd` stubs. These inputs are meant for linking. The
operating system supplies runtime libraries, including glibc, the Windows
UCRT and macOS libSystem. Supply extra headers or libraries through the Java
configuration or pass caller-managed compiler and linker arguments directly.

The upstream Zig release contains the build source under `lib/libc`,
`lib/compiler_rt`, `lib/std` and `src` for the resource kit, including Zig's
modifications to glibc sources. The kit also contains Linux UAPI headers with
their original license notices, MinGW headers and runtime objects, and Darwin
headers and interface stubs from Zig. It uses no locally installed Xcode SDK.
Licenses collected from the Zig release preserve the original paths in their
filenames. Supplemental license texts are the upstream
[glibc LGPL 2.1](https://github.com/bminor/glibc/blob/glibc-2.41/COPYING.LIB),
[Linux GPL 2.0](https://github.com/torvalds/linux/blob/v6.15/LICENSES/preferred/GPL-2.0),
[Linux syscall note](https://github.com/torvalds/linux/blob/v6.15/LICENSES/exceptions/Linux-syscall-note)
and [APSL 2.0](https://github.com/spdx/license-list-data/blob/v3.26.0/text/APSL-2.0.txt).
