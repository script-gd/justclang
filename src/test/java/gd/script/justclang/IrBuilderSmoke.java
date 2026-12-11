package gd.script.justclang;

import gd.script.justclang.llvm.AtomicOrdering;
import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.IRBuilder;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.PointerType;
import gd.script.justclang.llvm.StructType;
import gd.script.justclang.llvm.SyncScope;
import gd.script.justclang.llvm.Type;

import java.util.List;

final class IrBuilderSmoke {
    private IrBuilderSmoke() {}

    static void run(JustClang clang) {
        try (var context = clang.llvmContext(); var module = context.createModule("builder_smoke");
             var builder = context.createBuilder()) {
            testExceptionHandling(module, builder);
            testInsertionAndFlags(module, builder);
            testVoidOperands(module, builder);
            module.verify();
            String ir = module.print();
            require(ir.contains("invoke i32 @may_throw"), "invoke instruction");
            require(ir.contains("landingpad { ptr, i32 }"), "landingpad instruction");
            require(ir.contains("resume { ptr, i32 }"), "resume instruction");
            require(ir.contains("add nuw nsw i32"), "integer wrap flags");
            require(ir.contains("udiv exact i32"), "exact division flag");
        }
    }

    private static void testExceptionHandling(Module module, IRBuilder builder) {
        var context = module.getContext();
        var i32 = Type.getInt32Ty(context);
        var signature = FunctionType.get(i32, List.of(i32), false);
        var personality = Function.create(FunctionType.get(i32, true), Linkage.EXTERNAL, "personality", module);
        var mayThrow = Function.create(signature, Linkage.EXTERNAL, "may_throw", module);
        var invoke = Function.create(signature, Linkage.EXTERNAL, "invoke_helper", module);
        invoke.setPersonalityFunction(personality);
        var entry = BasicBlock.create(context, "entry", invoke);
        var normal = BasicBlock.create(context, "normal", invoke);
        var unwind = BasicBlock.create(context, "unwind", invoke);

        builder.setInsertPoint(entry);
        var result = builder.createInvoke(signature, mayThrow, normal, unwind, List.of(invoke.getArg(0)), "result");
        builder.setInsertPoint(normal);
        builder.createRet(result);
        builder.setInsertPoint(unwind);
        var catchType = StructType.get(context, List.of(PointerType.get(context, 0), i32), false);
        var pad = builder.createLandingPad(catchType, 0, "exception");
        pad.setCleanup(true);
        builder.createResume(pad);

        builder.setInsertPoint(pad);
        expect(IllegalStateException.class, () -> builder.createAdd(invoke.getArg(0), invoke.getArg(0)));
    }

    private static void testInsertionAndFlags(Module module, IRBuilder builder) {
        var context = module.getContext();
        var i32 = Type.getInt32Ty(context);
        var fn = Function.create(FunctionType.get(i32, List.of(i32), false), Linkage.EXTERNAL, "flags", module);
        var entry = BasicBlock.create(context, "entry", fn);
        builder.setInsertPoint(entry);
        require(builder.getInsertBlock().equals(entry), "insertion block");
        var arg = fn.getArg(0);
        var plus = builder.createAdd(arg, ConstantInt.get(i32, 1), "sum", true, true);
        expect(IllegalStateException.class, () -> builder.createPHI(i32, 0));
        var ratio = builder.createUDiv(plus, ConstantInt.get(i32, 2), "ratio", true);
        var pointer = builder.createAlloca(i32, "slot");
        builder.createStore(ratio, pointer);
        var read = builder.createLoad(i32, pointer, "unused");
        read.removeFromParent();
        expect(IllegalStateException.class, () -> read.setAtomic(AtomicOrdering.MONOTONIC, SyncScope.SYSTEM));
        builder.insert(read);
        builder.createRet(ratio);
        expect(IllegalStateException.class, () -> builder.createRet(ratio));
        builder.clearInsertionPoint();
        require(builder.getInsertBlock() == null, "cleared insertion block");

        var scratch = BasicBlock.create(context, "scratch", fn);
        builder.setInsertPoint(scratch);
        scratch.eraseFromParent();
        require(builder.getInsertBlock() == null, "erased insertion block");
        expect(IllegalStateException.class, builder::createUnreachable);
    }

    private static void testVoidOperands(Module module, IRBuilder builder) {
        var context = module.getContext();
        var voidType = Type.getVoidTy(context);
        var i32 = Type.getInt32Ty(context);
        var fn = Function.create(FunctionType.get(voidType, false), Linkage.EXTERNAL, "void_operands", module);
        var variadic = Function.create(FunctionType.get(voidType, true), Linkage.EXTERNAL, "variadic", module);
        builder.setInsertPoint(BasicBlock.create(context, "entry", fn));
        var pointer = builder.createAlloca(i32);
        var store = builder.createStore(ConstantInt.get(i32, 42), pointer);
        var condition = ConstantInt.get(Type.getInt1Ty(context), 1);
        expect(IllegalArgumentException.class, () -> builder.createSelect(condition, store, store, "invalid"));
        expect(IllegalArgumentException.class, () -> builder.createCall(variadic, List.of(store)));
        expect(IllegalArgumentException.class, () -> builder.createRet(store));
        builder.createRetVoid();
    }

    private static void expect(Class<? extends RuntimeException> type, Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            if (type.isInstance(e)) return;
            throw e;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
