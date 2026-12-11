package gd.script.justclang;

import gd.script.justclang.llvm.ArrayType;
import gd.script.justclang.llvm.AtomicOrdering;
import gd.script.justclang.llvm.AtomicRmwOperation;
import gd.script.justclang.llvm.Attribute;
import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.Constant;
import gd.script.justclang.llvm.ConstantFP;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.DominatorTree;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionPassManager;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.GlobalVariable;
import gd.script.justclang.llvm.IRBuilder;
import gd.script.justclang.llvm.Instruction;
import gd.script.justclang.llvm.IntegerType;
import gd.script.justclang.llvm.IntPredicate;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.Linker;
import gd.script.justclang.llvm.LocalTransform;
import gd.script.justclang.llvm.LoopInfo;
import gd.script.justclang.llvm.MDNode;
import gd.script.justclang.llvm.MDString;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.OptimizationLevel;
import gd.script.justclang.llvm.PassBuilder;
import gd.script.justclang.llvm.PreservedAnalyses;
import gd.script.justclang.llvm.StructType;
import gd.script.justclang.llvm.SyncScope;
import gd.script.justclang.llvm.Type;
import gd.script.justclang.llvm.VectorType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

final class IrNativeSmoke {
    private IrNativeSmoke() {}

    static void testCore(JustClang clang, Path work) throws Exception {
        testContextAndUseDef(clang);
        testTypesGlobalsAndCalls(clang, work);
        testVectorsAtomicsAndSwitch(clang, work);
        testModuleAndBuilderLifetimes(clang);
        testDiagnosticsAndPasses(clang, work);
        testModuleSerialization(clang, work);
        testLoopAnalysis(clang, work);
        testMetadataAndAttributes(clang, work);
        testModuleLinking(clang, work);
        IrBuilderSmoke.run(clang);
        IrExtendedSmoke.run(clang, work);
        IrJavaPassSmoke.run(clang, work);
        FunctionAnalysisSmoke.run(clang);
        IrLocalTransformSmoke.run(clang, work);
        IrCfgTransformSmoke.run(clang);
        System.out.println("JustClang LLVM Java object model, lifecycle and optimization OK");
    }

    private static void testContextAndUseDef(JustClang clang) throws Exception {
        try (var context = clang.llvmContext();
             var foreignContext = clang.llvmContext();
             var module = context.createModule("use_def");
             var builder = new IRBuilder(context)) {
            var i32 = Type.getInt32Ty(context);
            var i64 = Type.getInt64Ty(context);
            var one = ConstantInt.get(i32, 1);
            var two = ConstantInt.get(i32, 2);
            var foreignOne = ConstantInt.get(Type.getInt32Ty(foreignContext), 1);
            var signature = FunctionType.get(i32, List.of(i32), false);
            var function = Function.create(signature, Linkage.EXTERNAL, "計算🧪", module);
            var block = BasicBlock.create(context, "入口", function);
            var argument = function.getArg(0);
            check(module.getFunction("missing") == null, "missing function lookup");
            check(module.getFunction("計算🧪").getName().equals("計算🧪"), "UTF-8 function lookup");
            check(module.functions().size() == 1, "module function iteration");
            check(function.arguments().size() == 1, "argument iteration");
            check(function.basicBlocks().size() == 1, "basic block iteration");
            expect(IndexOutOfBoundsException.class, () -> function.getArg(1));
            expect(IllegalArgumentException.class, () -> BasicBlock.create(foreignContext, "foreign", function));
            expect(IllegalStateException.class, () -> builder.createAdd(argument, one));
            builder.setInsertPoint(block);
            expect(IllegalArgumentException.class, () -> builder.createAdd(argument, foreignOne));
            expect(IllegalArgumentException.class, () -> builder.createAdd(argument, ConstantInt.get(i64, 1)));
            var folded = builder.createAdd(one, two);
            check(folded instanceof ConstantInt && folded.toString().contains("i32 3"), "C++ constant folding");

            var oldOperand = (Instruction) builder.createAdd(argument, one, "old");
            var product = (Instruction) builder.createMul(oldOperand, two, "product");
            check(oldOperand.users().size() == 1, "instruction users before RAUW");
            check(product.getOperand(0).getName().equals("old"), "instruction operand lookup");
            oldOperand.replaceAllUsesWith(argument);
            check(oldOperand.users().isEmpty(), "RAUW cleared the old value's uses");
            check(oldOperand.getName().equals("old"), "RAUW preserved the old value's identity");
            check(product.getOperand(0).getType().toString().equals("i32"), "RAUW updated the operand");
            expect(IndexOutOfBoundsException.class, () -> product.getOperand(2));
            oldOperand.removeFromParent();
            check(oldOperand.getParent() == null, "detached instruction remains accessible");
            builder.insert(oldOperand);
            check(oldOperand.getParent().getName().equals("入口"), "reinserted instruction");
            oldOperand.eraseFromParent();
            expect(IllegalStateException.class, oldOperand::getType);
            builder.createRet(product);
            module.verify();
        }
    }

    private static void testModuleAndBuilderLifetimes(JustClang clang) throws Exception {
        try (var context = clang.llvmContext();
             var builder = new IRBuilder(context)) {
            var i32 = Type.getInt32Ty(context);
            var one = ConstantInt.get(i32, 1);
            var signature = FunctionType.get(i32, List.of(), false);
            var module = context.createModule("destroyed_module");
            var function = Function.create(signature, Linkage.EXTERNAL, "one", module);
            var block = BasicBlock.create(context, "entry", function);
            builder.setInsertPoint(block);
            module.close();
            module.close();
            expect(IllegalStateException.class, module::functions);
            expect(IllegalStateException.class, function::getName);
            expect(IllegalStateException.class, block::getType);
            expect(IllegalStateException.class, () -> builder.createRet(one));
            check(i32.toString().equals("i32"), "context-owned type remains valid");
            var orphaned = context.createModule("context_owned_module");
            var attachedFunction = Function.create(signature, Linkage.EXTERNAL, "attached", orphaned);
            var detachedBlock = BasicBlock.create(context, "detached", null);
            check(detachedBlock.getParent() == null, "basic block can start detached");
            detachedBlock.insertInto(attachedFunction, null);
            builder.setInsertPoint(detachedBlock);
            var detachedSlot = builder.createAlloca(i32, "movable");
            detachedSlot.removeFromParent();
            var ret = builder.createRet(one);
            builder.setInsertPoint(ret);
            builder.insert(detachedSlot);
            check(detachedBlock.instructions().equals(List.of(detachedSlot, ret)), "instruction inserted before terminator");
            orphaned.verify();
            detachedSlot.removeFromParent();
            var unattachedBlock = BasicBlock.create(context, "unattached");
            builder.close();
            expect(IllegalStateException.class, () -> builder.createRet(one));
            context.close();
            expect(IllegalStateException.class, orphaned::functions);
            expect(IllegalStateException.class, detachedSlot::getParent);
            expect(IllegalStateException.class, unattachedBlock::getParent);
            orphaned.close();
            expect(IllegalStateException.class, i32::toString);
            expect(IllegalStateException.class, () -> context.createModule("closed"));
        }
    }

    private static void testTypesGlobalsAndCalls(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("types_and_calls");
             var builder = new IRBuilder(context)) {
            var i32 = Type.getInt32Ty(context);
            var i130 = IntegerType.get(context, 130);
            var allBits = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.ONE);
            var wide = ConstantInt.get(i130, allBits);
            check(wide.getUnsignedValue().equals(allBits), "wide unsigned constant");
            check(wide.getSignedValue().equals(BigInteger.valueOf(-1)), "wide signed constant");
            check(ConstantInt.get(i32, -1).getZExtValue() == 0xffff_ffffL, "zero-extend a signed input");

            var array = ArrayType.get(i32, 3);
            check(array.getNumElements() == 3 && array.getElementType().toString().equals("i32"), "array type");
            var vector = VectorType.get(i32, 4, false);
            var scalable = VectorType.get(i32, 2, true);
            check(!vector.isScalable() && vector.getKnownMinNumElements() == 4, "fixed vector type");
            check(scalable.isScalable() && scalable.getKnownMinNumElements() == 2, "scalable vector type");
            var record = StructType.create(context, "test.record");
            check(record.isOpaque() && record.getName().equals("test.record"), "opaque named struct");
            record.setBody(List.of(i32, array), true);
            check(!record.isOpaque() && record.isPacked() && record.elements().size() == 2, "packed struct body");
            var literal = StructType.get(context, List.of(i32, vector), false);
            check(!literal.isOpaque() && !literal.isPacked() && literal.elements().size() == 2, "literal struct body");

            var zero = ConstantInt.get(i32, 0);
            var two = ConstantInt.get(i32, 2);
            var arrayConstant = Constant.getArray(array, List.of(two, zero, two));
            var recordConstant = Constant.getStruct(record, List.of(zero, arrayConstant));
            check(recordConstant.getAggregateElement(1).getAggregateElement(2).toString().contains("i32 2"),
                    "nested aggregate constants");
            var utf8 = Constant.getString(context, "κ", true);
            check(((ConstantInt) utf8.getAggregateElement(0)).getZExtValue() == 0xce
                    && ((ConstantInt) utf8.getAggregateElement(1)).getZExtValue() == 0xba
                    && ((ConstantInt) utf8.getAggregateElement(2)).getZExtValue() == 0
                    && Arrays.equals(utf8.getStringBytes(), new byte[]{(byte) 0xce, (byte) 0xba, 0}),
                    "UTF-8 string constant");
            check(Arrays.equals(Constant.getString(context, new byte[]{0, 0}, false).getStringBytes(),
                    new byte[]{0, 0}), "an aggregate-zero string preserves its bytes");
            expect(IllegalArgumentException.class, () -> zero.getAggregateElement(0));
            var global = GlobalVariable.create(module, i32, true, Linkage.INTERNAL, zero, "test.global");
            check(global.isConstant() && global.getLinkage() == Linkage.INTERNAL, "global flags");
            check(module.globals().size() == 1 && module.getGlobalVariable("test.global") != null, "global lookup");
            global.setInitializer(two);
            global.setConstant(false);
            check(!global.isConstant() && global.getInitializer().toString().contains("i32 2"),
                    "global initializer replacement");

            var callee = Function.create(FunctionType.get(i32, List.of(i32), false),
                    Linkage.INTERNAL, "callee", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", callee));
            builder.createRet(builder.createAdd(callee.getArg(0), ConstantInt.get(i32, 1)));

            var caller = Function.create(FunctionType.get(i32, List.of(), false),
                    Linkage.EXTERNAL, "caller", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", caller));
            var buffer = builder.createAlloca(array, "buffer");
            var entryAddress = builder.createInBoundsGEP(array, buffer, List.of(zero, two), "item");
            builder.createStore(two, entryAddress);
            var entryValue = builder.createLoad(i32, entryAddress, "item_value");
            expect(IllegalArgumentException.class, () -> builder.createCall(callee, List.of()));
            builder.createRet(builder.createCall(callee, List.of(entryValue), "answer"));

            var f64 = Type.getDoubleTy(context);
            var fp = Function.create(FunctionType.get(f64, List.of(f64), false),
                    Linkage.EXTERNAL, "add_fraction", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", fp));
            builder.createRet(builder.createFAdd(fp.getArg(0), ConstantFP.get(f64, "0.5"), "sum"));
            module.verify();
            Path text = work.resolve("java types and calls.ll");
            module.write(text, IrFormat.TEXT);
            String ir = Files.readString(text);
            check(ir.contains("getelementptr inbounds") && ir.contains("call i32 @callee")
                    && ir.contains("fadd double"), "address indexing, calls and floating-point instructions");
        }
    }

    private static void testDiagnosticsAndPasses(JustClang clang, Path work) throws Exception {
        Path malformed = work.resolve("malformed java api.ll");
        Files.writeString(malformed, "define i32 @missing_brace(\n");
        Path input = work.resolve("pass input.ll");
        Files.writeString(input, """
                define i32 @identity(i32 %x) {
                entry:
                  %slot = alloca i32, align 4
                  store i32 %x, ptr %slot, align 4
                  %copy = load i32, ptr %slot, align 4
                  %sum = add i32 %copy, 0
                  ret i32 %sum
                }
                """);
        try (var context = clang.llvmContext()) {
            expect(IOException.class, () -> context.parseModule(malformed));
            expect(IOException.class, () -> context.parseModule(work.resolve("nonexistent.ll")));
            try (var invalid = context.createModule("invalid_module")) {
                var signature = FunctionType.get(Type.getInt32Ty(context), List.of(), false);
                var function = Function.create(signature, Linkage.EXTERNAL, "invalid", invalid);
                BasicBlock.create(context, "unterminated", function);
                expect(IllegalStateException.class, invalid::verify);
            }
            try (var module = context.parseModule(input)) {
                module.verify();
                var passes = PassBuilder.forModule(module);
                expect(IllegalArgumentException.class,
                        () -> passes.parseModulePassPipeline("justclang-unknown-pass").run(module));
                var function = module.getFunction("identity");
                var eliminated = function.basicBlocks().getFirst().instructions().getFirst();
                try (var builder = new IRBuilder(context)) {
                    builder.setInsertPoint(eliminated);
                    passes.parseFunctionPassPipeline("mem2reg,instcombine").run(function);
                    expect(IllegalStateException.class, eliminated::getType);
                    var argument = function.getArg(0);
                    var one = ConstantInt.get(Type.getInt32Ty(context), 1);
                    expect(IllegalStateException.class, () -> builder.createAdd(argument, one));
                }
                module.verify();
                Path optimized = work.resolve("optimized function.ll");
                module.write(optimized, IrFormat.TEXT);
                String ir = Files.readString(optimized);
                check(!ir.contains("alloca") && ir.contains("ret i32 %x"), "function pipeline optimized the IR");
                Path bitcode = work.resolve("最適化 function.bc");
                module.write(bitcode, IrFormat.BITCODE);
                try (var roundTrip = context.parseModule(bitcode)) {
                    roundTrip.verify();
                    check(roundTrip.getFunction("identity") != null, "bitcode round trip");
                }
            }
            expect(IllegalArgumentException.class,
                    () -> new PassBuilder().buildFunctionSimplificationPipeline(OptimizationLevel.O0));
            for (var level : OptimizationLevel.values()) {
                try (var module = context.parseModule(input)) {
                    PassBuilder.forModule(module).buildPerModuleDefaultPipeline(level).run();
                    module.verify();
                }
            }
            try (var module = context.parseModule(input)) {
                PassBuilder.forModule(module).buildFunctionSimplificationPipeline(OptimizationLevel.O1)
                        .run(module.getFunction("identity"));
                module.verify();
            }
        }
    }

    private static void testVectorsAtomicsAndSwitch(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("atomic_and_vector");
             var builder = new IRBuilder(context)) {
            var i32 = Type.getInt32Ty(context);
            var i64 = Type.getInt64Ty(context);
            var vector = VectorType.get(i32, 4, false);
            var signature = FunctionType.get(i32, List.of(i64, vector), false);
            var function = Function.create(signature, Linkage.EXTERNAL, "exercise", module);
            var entry = BasicBlock.create(context, "entry", function);
            var otherwise = BasicBlock.create(context, "otherwise", function);
            var empty = BasicBlock.create(context, "empty", function);
            var zero = ConstantInt.get(i32, 0);
            var one = ConstantInt.get(i32, 1);
            builder.setInsertPoint(entry);
            var narrow = builder.createTrunc(function.getArg(0), i32, "narrow");
            var original = function.getArg(1);
            var inserted = builder.createInsertElement(original, narrow, one, "updated");
            var shuffled = builder.createShuffleVector(inserted, original, new int[]{1, 0, 4, 5}, "shuffled");
            var first = builder.createExtractElement(shuffled, zero, "first");
            var slot = builder.createAlloca(i32, "memory");
            builder.createAlignedStore(first, slot, 4, false);
            expect(IllegalArgumentException.class, () -> builder.createAlignedLoad(i32, slot, 3, false, "invalid"));
            var old = builder.createAtomicRMW(AtomicRmwOperation.ADD, slot, one, 4,
                    AtomicOrdering.MONOTONIC, SyncScope.SYSTEM);
            var exchange = builder.createAtomicCmpXchg(slot, old, zero, 4,
                    AtomicOrdering.ACQUIRE_RELEASE, AtomicOrdering.ACQUIRE, SyncScope.SYSTEM, false);
            builder.createFence(AtomicOrdering.ACQUIRE, SyncScope.SINGLE_THREAD);
            var result = builder.createExtractValue(exchange, new int[]{0}, "prior");
            var switchInst = builder.createSwitch(result, otherwise, 1);
            switchInst.addCase(zero, empty);
            builder.setInsertPoint(empty);
            builder.createRet(zero);
            builder.setInsertPoint(otherwise);
            builder.createRet(result);
            module.verify();
            Path text = work.resolve("java atomic and vector.ll");
            module.write(text, IrFormat.TEXT);
            String ir = Files.readString(text);
            check(ir.contains("trunc i64") && ir.contains("shufflevector") && ir.contains("atomicrmw add")
                    && ir.contains("cmpxchg") && ir.contains("fence syncscope")
                    && ir.contains("switch i32"), "cast, vector, atomic and switch instructions");
        }
    }

    private static void testModuleSerialization(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("serialization");
             var builder = new IRBuilder(context)) {
            var i32 = Type.getInt32Ty(context);
            var signature = FunctionType.get(i32, List.of(), false);
            String functionName = "輸出🧪";
            var function = Function.create(signature, Linkage.EXTERNAL, functionName, module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", function));
            builder.createRet(ConstantInt.get(i32, 42));
            module.verify();

            for (IrFormat format : IrFormat.values()) {
                String extension = format == IrFormat.TEXT ? ".ll" : ".bc";
                Path file = work.resolve("serialization" + extension);
                module.write(file, format);
                byte[] expected = Files.readAllBytes(file);
                check(expected.length > 0, "nonempty " + format + " serialization");
                if (format == IrFormat.TEXT) {
                    check(module.print().equals(new String(expected, StandardCharsets.UTF_8)),
                            "String uses textual assembly");
                }

                var snapshot = module.toByteBuffer(format);
                check(snapshot.isReadOnly() && snapshot.position() == 0
                                && snapshot.remaining() == expected.length,
                        "read-only " + format + " snapshot");
                check(snapshot.equals(ByteBuffer.wrap(expected)), "snapshot and file bytes agree");

                checkBufferWrite(module, format, expected, ByteBuffer.allocate(expected.length + 3));
                checkBufferWrite(module, format, expected, ByteBuffer.allocateDirect(expected.length + 3));
                byte[] original = new byte[expected.length + 1];
                Arrays.fill(original, (byte) 0x5a);
                var shortBuffer = ByteBuffer.wrap(original.clone()).position(1).limit(expected.length);
                expect(BufferOverflowException.class, () -> module.write(shortBuffer, format));
                check(shortBuffer.position() == 1 && shortBuffer.limit() == expected.length
                                && Arrays.equals(shortBuffer.array(), original),
                        "overflow preserves buffer bytes and position");
                expect(ReadOnlyBufferException.class, () -> module.write(snapshot, format));
                check(snapshot.position() == 0, "read-only buffer rejection preserves position");

                var stream = new SerializationStream();
                module.write(stream, format);
                check(Arrays.equals(stream.toByteArray(), expected), "stream and file bytes agree");
                check(!stream.flushed && !stream.closed, "stream lifecycle is caller-owned");
                Path copy = work.resolve("serialization-stream" + extension);
                Files.write(copy, stream.toByteArray());
                try (var roundTrip = context.parseModule(copy)) {
                    roundTrip.verify();
                    check(roundTrip.getFunction(functionName) != null, "stream round trip for " + format);
                }
            }

            var sinkFailure = new IOException("test stream failure");
            var failingStream = new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    throw sinkFailure;
                }
            };
            try {
                module.write(failingStream, IrFormat.TEXT);
                throw new AssertionError("Expected stream write failure");
            } catch (IOException failure) {
                check(failure == sinkFailure, "stream write exception propagates");
            }
            module.verify();

            byte[] savedAssembly = module.print().getBytes(StandardCharsets.UTF_8);
            var saved = module.toByteBuffer(IrFormat.TEXT);
            module.close();
            check(saved.equals(ByteBuffer.wrap(savedAssembly)), "snapshot survives closing its LLVM module");
            expect(IllegalStateException.class, module::print);
            expect(IllegalStateException.class, () -> module.toByteBuffer(IrFormat.TEXT));
            expect(IllegalStateException.class, () -> module.write(ByteBuffer.allocate(1), IrFormat.TEXT));
            expect(IllegalStateException.class, () -> module.write(new SerializationStream(), IrFormat.TEXT));

            try (var invalid = context.createModule("invalid_serialization")) {
                var unterminated = Function.create(signature, Linkage.EXTERNAL, "unterminated", invalid);
                BasicBlock.create(context, "entry", unterminated);
                var stream = new SerializationStream();
                var buffer = ByteBuffer.wrap(new byte[]{7, 8, 9}).position(1);
                expect(IllegalStateException.class, () -> invalid.toByteBuffer(IrFormat.BITCODE));
                expect(IllegalStateException.class, () -> invalid.write(stream, IrFormat.BITCODE));
                expect(IllegalStateException.class, () -> invalid.write(buffer, IrFormat.BITCODE));
                check(stream.size() == 0 && !stream.flushed && !stream.closed
                                && buffer.position() == 1 && Arrays.equals(buffer.array(), new byte[]{7, 8, 9}),
                        "bitcode validation failure leaves caller-owned destinations untouched");
            }
        }
    }

    private static void checkBufferWrite(Module module, IrFormat format, byte[] expected, ByteBuffer buffer) {
        byte marker = 0x5a;
        buffer.put(1, marker);
        int end = expected.length + 2;
        buffer.put(end, marker);
        buffer.position(2).limit(end);
        module.write(buffer, format);
        check(buffer.position() == end && buffer.limit() == end,
                "buffer write respects position and limit");
        check(buffer.duplicate().position(2).equals(ByteBuffer.wrap(expected)),
                "buffer and file bytes agree");
        buffer.clear();
        check(buffer.get(1) == marker && buffer.get(end) == marker, "buffer write preserves adjacent bytes");
    }

    private static final class SerializationStream extends ByteArrayOutputStream {
        private boolean flushed;
        private boolean closed;

        @Override
        public void flush() {
            flushed = true;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static void testLoopAnalysis(JustClang clang, Path work) throws Exception {
        Path input = work.resolve("loop analysis.ll");
        Files.writeString(input, """
                define i32 @loop(i32 %limit) {
                entry:
                  br label %header
                header:
                  %i = phi i32 [ 0, %entry ], [ %next, %body ]
                  %more = icmp slt i32 %i, %limit
                  br i1 %more, label %body, label %exit
                body:
                  %next = add i32 %i, 1
                  br label %header
                exit:
                  ret i32 %i
                }
                """);
        try (var context = clang.llvmContext();
             var module = context.parseModule(input)) {
            module.verify();
            var function = module.getFunction("loop");
            var blocks = function.basicBlocks();
            var entry = blocks.get(0);
            var header = blocks.get(1);
            var body = blocks.get(2);
            var exit = blocks.get(3);
            var tree = new DominatorTree(function);
            check(tree.dominates(header, body) && !tree.dominates(body, exit), "dominance queries");
            check(tree.getImmediateDominator(entry).isEmpty(), "entry has no immediate dominator");
            check(tree.getImmediateDominator(body).orElseThrow().getName().equals("header"), "body's idom");
            var loops = new LoopInfo(function);
            check(loops.isLoopHeader(header) && !loops.isLoopHeader(body), "loop header");
            check(loops.getLoopDepth(entry) == 0 && loops.getLoopDepth(body) == 1, "loop depth");
            check(loops.getLoopHeader(body).orElseThrow().getName().equals("header"), "enclosing loop");
            check(loops.getLoopHeader(exit).isEmpty(), "exit is outside the loop");
        }
    }

    private static void testMetadataAndAttributes(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("metadata");
             var builder = new IRBuilder(context)) {
            var i32 = Type.getInt32Ty(context);
            var signature = FunctionType.get(i32, List.of(i32), false);
            var function = Function.create(signature, Linkage.EXTERNAL, "tracked", module);
            var block = BasicBlock.create(context, "entry", function);
            builder.setInsertPoint(block);
            var sum = (Instruction) builder.createAdd(function.getArg(0), ConstantInt.get(i32, 1), "sum");
            var marker = MDNode.get(context, List.of(MDString.get(context, "追跡")));
            sum.setMetadata("justclang.note", marker);
            builder.createRet(sum);
            check(sum.getMetadata("justclang.note").operands().getFirst() instanceof MDString string
                    && string.getString().equals("追跡"),
                    "instruction metadata");
            check(sum.getMetadata("justclang.missing") == null, "missing instruction metadata");
            var named = module.getOrInsertNamedMetadata("justclang.markers");
            named.addOperand(marker);
            function.addFnAttr(Attribute.get(context, "noinline"));
            check(function.getFnAttr("noinline") != null, "function attribute");
            module.verify();
            Path bitcode = work.resolve("java metadata.bc");
            module.write(bitcode, IrFormat.BITCODE);
            try (var roundTrip = context.parseModule(bitcode)) {
                roundTrip.verify();
                var copy = roundTrip.getFunction("tracked");
                var copiedSum = copy.basicBlocks().getFirst().instructions().getFirst();
                check(copiedSum.getMetadata("justclang.note").operands().getFirst() instanceof MDString string
                        && string.getString().equals("追跡"),
                        "bitcode retains instruction metadata");
                check(roundTrip.getNamedMetadata("justclang.markers") != null, "bitcode retains named metadata");
                check(copy.getFnAttr("noinline") != null, "bitcode retains function attribute");
                copy.removeFnAttr("noinline");
                check(copy.getFnAttr("noinline") == null && function.getFnAttr("noinline") != null,
                        "attribute deletion leaves original IR intact");
                copiedSum.setMetadata("justclang.note", null);
                check(copiedSum.getMetadata("justclang.note") == null, "clear instruction metadata");
                roundTrip.verify();
            }
        }
    }

    private static void testModuleLinking(JustClang clang, Path work) throws Exception {
        Path caller = work.resolve("link caller.ll");
        Files.writeString(caller, """
                declare i32 @provided(i32)
                define i32 @caller(i32 %v) {
                  %result = call i32 @provided(i32 %v)
                  ret i32 %result
                }
                """);
        Path provider = work.resolve("link provider.ll");
        Files.writeString(provider, """
                define i32 @provided(i32 %v) {
                  %next = add i32 %v, 1
                  ret i32 %next
                }
                """);
        try (var context = clang.llvmContext();
             var otherContext = clang.llvmContext();
             var left = context.parseModule(caller);
             var right = context.parseModule(provider);
             var duplicate = context.parseModule(provider);
             var foreign = otherContext.parseModule(provider);
             var linked = Linker.linkCopies(left, right)) {
            linked.verify();
            check(linked.getFunction("caller") != null && linked.getFunction("provided").basicBlocks().size() == 1,
                    "LLVM module linker resolved the declaration");
            check(left.getFunction("provided").basicBlocks().isEmpty() && right.getFunction("caller") == null,
                    "LLVM module linker preserves both inputs");
            expect(IllegalArgumentException.class, () -> Linker.linkCopies(left, foreign));
            expect(IllegalStateException.class, () -> Linker.linkCopies(right, duplicate));
            right.verify();
            duplicate.verify();
        }
    }

    static Path compileFixture(JustClang clang, Target target, Path clangIr, Path work,
                               List<String> codeGenArgs) throws Exception {
        Path bitcode = work.resolve("java fixture.bc");
        try (var context = clang.llvmContext();
             var module = context.createModule("java_fixture", target);
             var reference = context.parseModule(clangIr);
             var builder = new IRBuilder(context)) {
            check(module.getTargetTriple().equals(reference.getTargetTriple()), "Clang triple on " + target);
            check(module.getDataLayout().equals(reference.getDataLayout()), "Clang data layout on " + target);
            var i32 = Type.getInt32Ty(context);
            var signature = FunctionType.get(i32, List.of(i32), false);
            var function = Function.create(signature, Linkage.EXTERNAL, "justclang_ir", module);
            var entry = BasicBlock.create(context, "entry", function);
            var positive = BasicBlock.create(context, "positive", function);
            var negative = BasicBlock.create(context, "negative", function);
            var merge = BasicBlock.create(context, "merge", function);
            builder.setInsertPoint(entry);
            var slot = builder.createAlloca(i32, "slot");
            builder.createStore(function.getArg(0), slot);
            var input = builder.createLoad(i32, slot, "input");
            var zero = ConstantInt.get(i32, 0);
            var condition = builder.createICmp(IntPredicate.SLT, input, zero);
            builder.createCondBr(condition, negative, positive);
            builder.setInsertPoint(positive);
            var increment = builder.createAdd(input, ConstantInt.get(i32, 1), "incremented");
            builder.createBr(merge);
            builder.setInsertPoint(negative);
            var absolute = builder.createSub(zero, input, "absolute");
            builder.createBr(merge);
            builder.setInsertPoint(merge);
            var result = builder.createPHI(i32, 2, "result");
            result.addIncoming(increment, positive);
            result.addIncoming(absolute, negative);
            var neutral = (Instruction) builder.createAdd(result, zero, "neutral");
            builder.createRet(neutral);
            module.verify();
            Path before = work.resolve("java before optimization.ll");
            module.write(before, IrFormat.TEXT);
            String unoptimized = Files.readString(before);
            check(unoptimized.contains("alloca") && unoptimized.contains("phi i32"), "memory and control flow IR");
            new FunctionPassManager().addPass((current, analyses) -> {
                var replacement = LocalTransform.simplifyInstruction(neutral);
                check(result.equals(replacement), "Java pass simplified the neutral add");
                neutral.replaceAllUsesWith(replacement);
                neutral.eraseFromParent();
                return PreservedAnalyses.preserveCFGAnalyses();
            }).run(function);
            check(!module.print().contains("%neutral"), "Java pass removed the redundant instruction");
            PassBuilder.forModule(module).buildPerModuleDefaultPipeline(OptimizationLevel.O2).run(module);
            module.verify();
            Path after = work.resolve("java after optimization.ll");
            module.write(after, IrFormat.TEXT);
            check(!Files.readString(after).contains("alloca"), "O2 removed temporary stack storage");
            module.write(bitcode, IrFormat.BITCODE);
        }
        Path object = work.resolve("java fixture.o");
        ToolResult compiled = clang.compileLlvmIr(new CompileRequest(target, bitcode, object, codeGenArgs));
        if (!compiled.succeeded()) {
            throw new AssertionError(target + " failed to compile Java-generated bitcode:\n"
                    + compiled.diagnostics());
        }
        return object;
    }

    @FunctionalInterface
    private interface CheckedOperation {
        void run() throws Exception;
    }

    private static void expect(Class<? extends Exception> exception, CheckedOperation operation) throws Exception {
        try {
            operation.run();
        } catch (Exception failure) {
            if (exception.isInstance(failure)) {
                return;
            }
            throw failure;
        }
        throw new AssertionError("Expected " + exception.getSimpleName());
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError("LLVM IR: " + description);
        }
    }
}
