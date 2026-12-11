# JustClang

Compile C, create static archives, and link native libraries and executables in a Java 25 process. JustClang embeds Clang and LLD. Linux, macOS, and Windows are supported on x64 and ARM64, with cross-compilation between all six targets.

## Install

Use JitPack or download the fat JAR. [Releases](https://github.com/script-gd/justclang/releases)

```kotlin
repositories {
    maven("https://jitpack.io") {
        content { includeGroup("com.github.script-gd") }
    }
}

dependencies {
    implementation("com.github.script-gd:justclang:0.1.2")
}
```

Use `--enable-native-access=ALL-UNNAMED` when running on the classpath.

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

## Compile through LLVM IR

`emitLlvmIr` compiles a C source or header as a translation unit to textual LLVM IR. Pass `IrFormat.BITCODE` for binary bitcode. `compileLlvmIr` accepts either format and emits a native object. Use the same target and ABI options for both stages.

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
    PassBuilder.forModule(module).buildPerModuleDefaultPipeline(OptimizationLevel.O2).run();
    module.write(bitcode, IrFormat.BITCODE);
}
```

Use `context.parseModule` to optimize an existing IR file. Pass the resulting bitcode to `compileLlvmIr` and link the target object as usual. [LLVM binding checklist](LLVM-JNI.md)

Use `module.print()` for a Java `String` or `module.toByteBuffer(format)` for a read-only snapshot. `module.write(output, format)` also accepts a writable `ByteBuffer` or an `OutputStream`. Both accept `IrFormat.TEXT` (UTF-8) and `IrFormat.BITCODE`. The caller manages the stream's lifetime.

Use `Intrinsic` to declare overloaded LLVM intrinsics. The builder also provides memory, overflow, masked vector, and lifetime operations. For C interfaces, use `module.dataLayout()` to query ABI sizes and offsets, then set the calling convention and attributes on the function and its calls.

Use the typed CFG instructions, `Use`, and `Cloning` to edit existing modules. For debug information, create a `DIBuilder` for the module, attach source locations to the IR builder, and finalize the debug information before running passes or writing bitcode.

## Write an LLVM pass in Java

Implement `FunctionPass` or `ModulePass` and add it alongside native LLVM passes. A module pipeline can also run a function pipeline on each definition.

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

var functions = new FunctionPassManager().addPass("mem2reg").addPass(simplify);
new ModulePassManager().addPass(functions).addPass("globaldce").run(module);
```

Use the callback's analysis manager for dominance, post-dominance, loops, alias and Mod/Ref queries, and value tracking. Use `CfgTransform` to split edges, merge blocks, and remove unreachable blocks. Call `analyses.invalidate()` before querying an analysis affected by an in-pass change.

Callbacks run synchronously on the pipeline's calling thread. Use the borrowed analyses during the callback and leave valid IR. Start any additional compiler, linker, or pipeline work after the callback pipeline returns. An exception stops the pipeline and propagates to the caller. Earlier edits remain in place.

The `StackScopedCallCSEPass` example takes an external LLVM symbol and an ordered, contiguous caller chain ending at its immediate caller.

```java
import gd.script.justclang.llvm.passes.StackScopedCallCSEPass;
import java.util.List;

var calls = new StackScopedCallCSEPass("external_query", List.of("entry", "worker"));
new ModulePassManager().addPass(calls).addPass("function(instcombine)").run(module);
```

The external function must return normally with the same result and no observable effects for equal, defined arguments along the given chain. The pass proves the chain from direct uses of each local frame after the first, then replaces an equivalent call's uses with a dominating call's result. A call from a different parent or an escaped frame address prevents that proof. Run this pass while the relevant caller chain is visible in IR. If the external implementation inspects machine stack frames, preserve those frames through subsequent inlining and tail-call lowering.

[Build from source](BUILD.md)
