package gd.script.justclang;

import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.MDString;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.ModuleFlagBehavior;
import gd.script.justclang.llvm.PreservedAnalyses;
import gd.script.justclang.llvm.Type;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Writer and serialized summary contracts, independent of target linker tests. */
final class ThinLtoWriterSmoke {
    private ThinLtoWriterSmoke() {}

    static void test(JustClang tools, Path dir) throws IOException {
        Path work = Files.createDirectories(dir.resolve("ThinLTO writer"));
        Path thin = work.resolve("module.bc");
        Path plain = work.resolve("pre-link.bc");
        ByteBuffer snapshot;
        byte[] expected;
        try (var context = tools.llvmContext();
             var module = context.createModule("writer.c", Target.host())) {
            define(module, "answer", 42);
            module.passManager().addPass("thinlto-pre-link<O2>").run();
            module.verify();
            module.write(plain, IrFormat.BITCODE);
            check(tools.inspectBitcode(plain).equals(new BitcodeLtoInfo(false, false, false, false, "")),
                    "pre-link passes alone must not emit a summary or hash");

            String before = module.print();
            var function = module.getFunction("answer");
            module.writeThinLtoBitcode(thin);
            var info = tools.inspectBitcode(thin);
            check(info.thinLto() && info.hasSummary() && !info.splitLtoUnit() && !info.unifiedLto(),
                    "single-module ThinLTO flags");
            check(info.moduleHash().matches("[0-9a-f]{40}"), "missing module hash");
            expected = Files.readAllBytes(thin);
            snapshot = module.toThinLtoByteBuffer();
            check(snapshot.isReadOnly() && snapshot.position() == 0, "snapshot ownership");
            testDestinations(module, work, expected);
            check(before.equals(module.print()) && function.getName().equals("answer"),
                    "writer changed input IR or invalidated a function");
            check(module.getModuleFlag("EnableSplitLTOUnit") == null, "split flag leaked into source");

            try (var copy = context.parseModule(thin)) {
                copy.verify();
                check(copy.getModuleFlag("EnableSplitLTOUnit") != null, "missing serialized split policy");
                copy.write(plain, IrFormat.BITCODE);
                var rewritten = Module.inspectBitcode(plain);
                check(!rewritten.thinLto() && !rewritten.hasSummary() && rewritten.moduleHash().isEmpty(),
                        "a surviving module flag is not a serialized summary");
            }

            define(module, "extra", 17);
            module.passManager().addPass("thinlto-pre-link<O2>").run();
            Path changed = work.resolve("changed.bc");
            module.writeThinLtoBitcode(changed);
            String second = tools.inspectBitcode(changed).moduleHash();
            check(second.matches("[0-9a-f]{40}") && !second.equals(info.moduleHash()),
                    "changing the IR must change the module hash");
        }
        check(snapshot.equals(ByteBuffer.wrap(expected)), "snapshot after closing module and context");
        testFailures(tools, work, thin, expected);
        System.out.println("JustClang ThinLTO writer and bitcode inspection OK");
    }

    private static void define(Module module, String name, int value) {
        var context = module.getContext();
        var i32 = Type.getInt32Ty(context);
        var function = Function.create(FunctionType.get(i32, List.of(), false), Linkage.EXTERNAL, name, module);
        try (var builder = context.createBuilder()) {
            builder.setInsertPoint(BasicBlock.create(context, "entry", function));
            builder.createRet(ConstantInt.get(i32, value));
        }
    }

    private static void testDestinations(Module module, Path work, byte[] expected) throws IOException {
        var stream = new ByteArrayOutputStream() {
            @Override public void close() { throw new AssertionError("closed caller's stream"); }
            @Override public void flush() { throw new AssertionError("flushed caller's stream"); }
        };
        module.writeThinLtoBitcode(stream);
        check(Arrays.equals(expected, stream.toByteArray()), "stream output differs from file");
        var buffer = ByteBuffer.allocateDirect(expected.length + 2);
        buffer.put((byte) 7).limit(expected.length + 1);
        module.writeThinLtoBitcode(buffer);
        check(buffer.position() == expected.length + 1, "buffer position");
        buffer.flip();
        check(buffer.get() == 7 && buffer.equals(ByteBuffer.wrap(expected)), "buffer output differs from file");

        var small = ByteBuffer.wrap(new byte[]{1, 2, 3}).position(1);
        expect(BufferOverflowException.class, () -> module.writeThinLtoBitcode(small));
        check(small.position() == 1 && Arrays.equals(small.array(), new byte[]{1, 2, 3}), "partial write");
        expect(ReadOnlyBufferException.class, () -> module.writeThinLtoBitcode(buffer.asReadOnlyBuffer()));
        var closed = OutputStream.nullOutputStream();
        closed.close();
        expect(IOException.class, () -> module.writeThinLtoBitcode(closed));
        expect(IOException.class, () -> module.writeThinLtoBitcode(work.resolve("missing/dir/out.bc")));
        check(module.toThinLtoByteBuffer().equals(ByteBuffer.wrap(expected)), "writer after I/O errors");
    }

    private static void testFailures(JustClang tools, Path work, Path thin, byte[] expected) throws IOException {
        Path invalid = Files.writeString(work.resolve("wrong.ll"), "define void @f() { ret void }\n");
        expect(IOException.class, () -> tools.inspectBitcode(invalid));
        expect(IOException.class, () -> tools.inspectBitcode(work.resolve("absent.bc")));
        try (var context = tools.llvmContext();
             var module = context.createModule("flags.c")) {
            expect(IllegalArgumentException.class, module::toThinLtoByteBuffer);
            module.setTarget(Target.host());
            String layout = module.getDataLayout();
            module.setDataLayout("E-p:32:32");
            expect(IllegalArgumentException.class, module::toThinLtoByteBuffer);
            module.setDataLayout(layout);
            var i32 = Type.getInt32Ty(context);
            var f = Function.create(FunctionType.get(i32, List.of(), false), Linkage.EXTERNAL, "f", module);
            var entry = BasicBlock.create(context, "entry", f);
            expect(IllegalStateException.class, () -> module.writeThinLtoBitcode(thin));
            try (var builder = context.createBuilder()) {
                builder.setInsertPoint(entry);
                builder.createRet(ConstantInt.get(i32, 0));
            }
            module.addModuleFlag(ModuleFlagBehavior.ERROR, "ThinLTO", 0);
            expect(IllegalArgumentException.class, () -> module.writeThinLtoBitcode(thin));
            Path conflict = work.resolve("full.bc");
            module.write(conflict, IrFormat.BITCODE);
            var result = tools.emitThinLtoBitcode(new CompileRequest(Target.host(), conflict,
                    work.resolve("conflict.bc"), List.of("-O2")));
            check(!result.succeeded() && result.canRunAgain() && !result.diagnostics().isBlank(),
                    "file conversion accepted a conflicting full LTO flag");
            module.setModuleFlag(ModuleFlagBehavior.ERROR, "ThinLTO", 1);
            for (String flag : List.of("EnableSplitLTOUnit", "UnifiedLTO")) {
                module.addModuleFlag(ModuleFlagBehavior.ERROR, flag, 1);
                expect(IllegalArgumentException.class, module::toThinLtoByteBuffer);
                module.setModuleFlag(ModuleFlagBehavior.ERROR, flag, 0);
            }
            module.setModuleFlag(ModuleFlagBehavior.ERROR, "ThinLTO", MDString.get(context, "invalid"));
            expect(IllegalArgumentException.class, module::toThinLtoByteBuffer);
            check(Arrays.equals(expected, Files.readAllBytes(thin)), "failure clobbered previous output");
            module.setModuleFlag(ModuleFlagBehavior.ERROR, "ThinLTO", 1);
            module.verify();
            expect(IllegalStateException.class, () -> module.passManager().addPass((current, analyses) -> {
                current.toThinLtoByteBuffer();
                return PreservedAnalyses.all();
            }).run());
            module.writeThinLtoBitcode(thin);
            check(tools.inspectBitcode(thin).thinLto(), "writer did not recover");
            var closed = context.createModule("closed", Target.host());
            closed.close();
            expect(IllegalStateException.class, closed::toThinLtoByteBuffer);
        }
    }

    @FunctionalInterface
    private interface Operation {
        void run() throws IOException;
    }

    private static void expect(Class<? extends Exception> type, Operation operation) throws IOException {
        try {
            operation.run();
        } catch (IOException | RuntimeException error) {
            if (type.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("ThinLTO writer: " + message);
    }
}
