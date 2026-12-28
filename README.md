# JustClang

Compile C, create static archives, and link native libraries and executables in a Java 25 process. JustClang embeds LLVM, Clang and LLD 22.1.8. Linux, macOS, and Windows are supported on x64 and ARM64, with cross-compilation between all six desktop targets and to wasm32.

## Install

Use JitPack or download the fat JAR. [Releases](https://github.com/script-gd/justclang/releases)

```kotlin
repositories {
    maven("https://jitpack.io") {
        content { includeGroup("gd.script") }
    }
}

dependencies {
    implementation("gd.script:justclang:0.2.4")
}
```

Use `--enable-native-access=ALL-UNNAMED` when running on the classpath. Linux hosts need glibc 2.31 and libstdc++ compatible with Ubuntu 20.04 or later.

## Compile and link

This example produces a Linux x64 shared library from `example.c`.

```java
import java.nio.file.Path;
import java.util.List;
import gd.script.justclang.*;

var clang = JustClang.open();
var target = Target.LINUX_X64;
var object = Path.of("example.o");

var compile = clang.compile(new CompileRequest(
        target, Path.of("example.c"), object, List.of("-std=c23", "-O2", "-fPIC")));
if (!compile.succeeded()) {
    throw new IllegalStateException(compile.diagnostics());
}

var link = clang.link(new LinkRequest(
        target, OutputKind.SHARED_LIBRARY, Path.of("libexample.so"), List.of(object)));
if (!link.succeeded()) {
    throw new IllegalStateException(link.diagnostics());
}
```

Use `createArchive` for static libraries and `OutputKind.EXECUTABLE` for executables. Requests accept compiler and linker options. `Configuration` selects the JNI library and extraction cache, and `Toolchain` sets target headers, sysroots, and library paths.

## Compile for the browser

The WebAssembly API is available in builds from this branch. Compile a freestanding
module with the same requests used for desktop targets. For example, save
`int answer(void) { return 42; }` in `answer.c` and run the following Java code.

```java
var clang = JustClang.open();
var object = Path.of("answer.o");
var wasm = Path.of("answer.wasm");
var compile = clang.compile(new CompileRequest(Target.WASM32, Path.of("answer.c"), object,
        List.of("-Oz")));
if (!compile.succeeded()) throw new IllegalStateException(compile.diagnostics());
var link = clang.link(new LinkRequest(Target.WASM32, OutputKind.EXECUTABLE, wasm,
        List.of(object), List.of("--export=answer")));
if (!link.succeeded()) throw new IllegalStateException(link.diagnostics());
```

Serve the file over HTTP and load it in a browser.

```js
const bytes = await (await fetch("answer.wasm")).arrayBuffer();
const { instance } = await WebAssembly.instantiate(bytes);
console.log(instance.exports.answer()); // 42
```

- `WASM32` uses `wasm32-unknown-unknown`, freestanding C and Clang's built-in headers.
  Executable links default to `--no-entry`. Supply `--entry=name` for a start function.
- `WASM32_EMSCRIPTEN` uses `wasm32-unknown-emscripten`, PIC and bulk memory.
  `SHARED_LIBRARY` creates a side module with `dylink.0` for an Emscripten host.
  The bundled headers cover common C declarations. The host supplies imports,
  memory, table and runtime functions. No full libc, Emscripten SDK or JS loader
  is bundled. Use a custom `Toolchain` for additional headers and libraries.
- Both targets support `emitLlvmIr`, `compileLlvmIr`, static archives and direct
  bitcode linking. Generate IR for the same target and ABI as the link.

### Optional Asyncify transformation

Apply Asyncify after linking, before stripping function names. Select the imports
that may suspend using `module.field` names. The host must implement the unwind
and rewind protocol and reserve stack storage.

```java
var options = AsyncifyOptions.builder().addImport("env.wait").build();
var result = clang.asyncify(new AsyncifyRequest(wasm, Path.of("async.wasm"), options));
if (!result.succeeded()) throw new IllegalStateException(result.diagnostics());
byte[] transformed = clang.asyncify(Files.readAllBytes(wasm), options);
```

By default all imports and indirect calls may suspend. For a known call graph,
`ignoreImports(true)`, `ignoreIndirectCalls(true)` and `addFunction("entry")`
allow explicit selection. Check diagnostics for unmatched names. The file API
returns a `ToolResult` and keeps the output intact on transformation errors.
The byte-array API throws `IllegalArgumentException` on rejected input.
The embedded Binaryen 125 subset runs serially, removes debug and producer
metadata, and omits the general optimizer and validator. Use trusted, valid linked
wasm32 modules. Malformed native inputs and internal compiler faults can still
terminate a process.

## Compile through LLVM IR

`emitLlvmIr` compiles a C source or header as a translation unit to textual LLVM IR. Pass `IrFormat.BITCODE` for binary bitcode. `compileLlvmIr` accepts either format and emits a native object. Use the same target and ABI options for both stages.

To include a ThinLTO summary, add `-flto=thin` to the arguments of `emitLlvmIr(request, IrFormat.BITCODE)`. This works on the six desktop targets and both WebAssembly targets. Omit the flag when emitting text or compiling bitcode to an object.

For example, if `client.c` includes `api.h` and `api.c` defines the functions it declares, compile the client through IR and link both objects.

```java
void check(ToolResult result) {
    if (!result.succeeded()) {
        throw new IllegalStateException(result.diagnostics());
    }
}

var ir = Path.of("client.ll");
var clientObject = Path.of("client.o");
var apiObject = Path.of("api.o");
var cFlags = List.of("-I", "include", "-O2", "-fPIC");

check(clang.emitLlvmIr(new CompileRequest(target, Path.of("client.c"), ir, cFlags)));
check(clang.compileLlvmIr(new CompileRequest(target, ir, clientObject, List.of("-O2", "-fPIC"))));
check(clang.compile(new CompileRequest(target, Path.of("api.c"), apiObject, cFlags)));
check(clang.link(new LinkRequest(target, OutputKind.SHARED_LIBRARY,
        Path.of("libclient.so"), List.of(clientObject, apiObject))));
```

C headers are processed during C compilation. When writing IR directly, declare C functions with the target's ABI and link their implementation objects or libraries.

## Build and optimize LLVM IR

The Java IR API follows LLVM's C++ object model and uses the embedded LLVM through JNI. This example writes bitcode for the same target as the compiler.

```java
import gd.script.justclang.llvm.*;

var bitcode = Path.of("increment.bc");
try (var context = clang.llvmContext();
     var module = context.createModule("demo", target);
     var ir = context.createBuilder()) {
    var i32 = Type.getInt32Ty(context);
    var signature = FunctionType.get(i32, List.of(i32), false);
    var function = Function.create(signature, Linkage.EXTERNAL, "increment", module);
    ir.setInsertPoint(BasicBlock.create(context, "entry", function));
    ir.createRet(ir.createAdd(function.getArg(0), ConstantInt.get(i32, 1)));
    module.verify();
    module.optimize(OptimizationLevel.O2);
    module.write(bitcode, IrFormat.BITCODE);
}
```

Use `context.parseModule` to optimize an existing IR file. Pass the resulting bitcode to `compileLlvmIr` and link the target object as usual. [LLVM binding checklist](LLVM-JNI.md)

Use `module.print()` for a Java `String` or `module.toByteBuffer(format)` for a read-only snapshot. `module.write(output, format)` also accepts a writable `ByteBuffer` or an `OutputStream`. Both accept `IrFormat.TEXT` (UTF-8) and `IrFormat.BITCODE`. The caller manages the stream's lifetime.

### ThinLTO and incremental linking

Keep each independently compiled unit in a separate bitcode file with a stable name. Pass the bitcode files directly to LLD so the linker can import definitions between modules. For example, to link a Linux shared library from a C runtime and an existing LLVM IR file, use the `check` helper above.

```java
var runtime = Path.of("runtime.bc");
var client = Path.of("client.bc");
check(clang.emitLlvmIr(new CompileRequest(target, Path.of("runtime.c"), runtime,
        List.of("-O2", "-fPIC", "-flto=thin")), IrFormat.BITCODE));
check(clang.emitThinLtoBitcode(new CompileRequest(target, Path.of("client.ll"), client,
        List.of("-O2", "-fPIC"))));
var info = clang.inspectBitcode(client);
if (!info.thinLto() || !info.hasSummary() || info.moduleHash().isEmpty()) {
    throw new IllegalStateException(info.toString());
}
var link = new LinkRequest(target, OutputKind.SHARED_LIBRARY,
        Path.of("libclient.so"), List.of(client, runtime));
check(clang.link(link, Path.of("cache", target.id())));
```

`emitThinLtoBitcode` accepts textual IR and ordinary bitcode. It runs Clang's pre-link pipeline. Use the target's ABI, triple, layout and function attributes when building the input. The compiler rejects a mismatched triple by default. An existing `optnone` attribute can prevent optimization.

For Java-built IR, resolve the C target settings once and reuse them across contexts. `clang.llvmTargetOptions(target, List.of("-fPIC"))` compiles a small temporary C source. If you already have a representative C definition in a parsed module, use `LlvmTargetOptions.from(runtimeModule, "function_name")` instead. Apply the settings after building the definitions and before running passes.

```java
var options = clang.llvmTargetOptions(target, List.of("-fPIC"));
options.applyTo(module);
module.verify();
module.passManager().addPass("thinlto-pre-link<O2>").run();
module.writeThinLtoBitcode(client);
```

- `applyTo` supplies the triple, data layout, PIC/PIE levels and CPU, tuning and feature attributes on current definitions. It rejects conflicts. Specify ABI details such as calling conventions and parameter attributes separately.
- The ThinLTO writer verifies and clones the module, then emits one unsplit module with a summary and LLVM module hash. It preserves the original module and its handles. Optimization is explicit. Ordinary `write` still emits ordinary bitcode even after the pre-link passes.
- `writeThinLtoBitcode` accepts a `Path`, `ByteBuffer` or `OutputStream`. `toThinLtoByteBuffer()` returns a read-only snapshot. `inspectBitcode` reads the serialized records of a single module. Its 40-digit hexadecimal module hash is empty when absent and does not cover all link settings.
- Keep a dedicated, trusted cache directory per target and toolchain. LLD keys cached native objects on module content, imports and link settings. Your build system still decides which inputs need regenerating. Calling `link(request)` without cache flags leaves caching off.
- Cache I/O failures produce a warning in `ToolResult.diagnostics()`. The linker can continue with in-memory objects, at the cost of extra memory. Invalid object contents and ordinary link errors can still fail the link. Discard a corrupted cache before retrying.

### IR construction and editing

Use `Intrinsic` to declare overloaded LLVM intrinsics. The builder also provides memory, overflow, masked vector, and lifetime operations. For C interfaces, use `module.dataLayout()` to query ABI sizes and offsets, then set the calling convention and attributes on the function and its calls.

Use the typed CFG instructions, `Use`, and `Cloning` to edit existing modules. For debug information, create a `DIBuilder` for the module, attach source locations to the IR builder, and finalize the debug information before running passes or writing bitcode.

## Write an LLVM pass in Java

Use `module.optimize(level)` to run an LLVM default pipeline in place. To customize it, start with `module.passManager()` and add stages in execution order. The following Java function pass simplifies instructions before LLVM runs its full O2 pipeline.

```java
FunctionPass simplify = (function, analyses) -> {
    boolean changed = false;
    for (var block : function.basicBlocks()) {
        for (var instruction : block.instructions()) {
            if (!LocalTransform.wouldInstructionBeTriviallyDead(instruction)) {
                continue;
            }
            var replacement = LocalTransform.simplifyInstruction(instruction);
            if (replacement != null) {
                instruction.replaceAllUsesWith(replacement);
                instruction.eraseFromParent();
                changed = true;
            }
        }
    }
    return changed ? PreservedAnalyses.preserveCFGAnalyses() : PreservedAnalyses.all();
};

module.passManager()
        .addFunctionPass(simplify)
        .addDefaultPipeline(OptimizationLevel.O2)
        .addPass("verify")
        .run();
```

Use `addPass(modulePass)` for a Java module pass and `addPass("function(mem2reg)")` for LLVM pipeline text. Stages after `addDefaultPipeline` see the optimized IR. Look up functions and instructions again if earlier stages may have removed them.

LLVM 22 supports `embed-bitcode` and `fatlto-pre-link` on ELF and COFF targets. On macOS targets JustClang rejects these pipelines with `IllegalArgumentException` before any stage runs. You can continue using the module and run `thinlto-pre-link<O2>` without embedding bitcode.

For a reusable pipeline, create a `ModulePassManager` and call `run(module)` for each input. Adding a `FunctionPassManager` captures its current stages and runs the whole group on each definition before visiting the next one. Its `addSimplificationPipeline(level)` selects LLVM's function simplification pipeline and requires an optimization level above O0.

Use the callback's analysis manager for dominance, post-dominance, loops, alias and Mod/Ref queries, and value tracking. Use `CfgTransform` to split edges, merge blocks, and remove unreachable blocks. Call `analyses.invalidate()` before querying an analysis affected by an in-pass change.

Callbacks run synchronously on the pipeline's calling thread. Use the borrowed analyses during the callback and leave valid IR. Start any additional compiler, linker, or pipeline work after the callback pipeline returns. An exception stops the pipeline and propagates to the caller. Earlier edits remain in place.

The `StackScopedCallCSEPass` example takes an external LLVM symbol and an ordered, contiguous caller chain ending at its immediate caller.

```java
import gd.script.justclang.llvm.passes.StackScopedCallCSEPass;
import java.util.List;

var calls = new StackScopedCallCSEPass("external_query", List.of("entry", "worker"));
module.passManager()
        .addPass(calls)
        .addDefaultPipeline(OptimizationLevel.Os)
        .run();
```

The external function must return normally with the same result and no observable effects for equal, defined arguments along the given chain. The pass proves the chain from direct uses of each local frame after the first, then replaces an equivalent call's uses with a dominating call's result. A call from a different parent or an escaped frame address prevents that proof. Run this pass while the relevant caller chain is visible in IR. If the external implementation inspects machine stack frames, preserve those frames through subsequent inlining and tail-call lowering.

[Build from source](BUILD.md)
