package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;

/** Builds instructions in an LLVM context using LLVM's default constant folder. */
public final class IRBuilder implements AutoCloseable {
    private enum BinaryOp {
        ADD, SUB, MUL, UDIV, SDIV, UREM, SREM, SHL, LSHR, ASHR, AND, OR, XOR,
        FADD, FSUB, FMUL, FDIV, FREM
    }

    private enum UnaryOp { NEG, NOT, FNEG, FREEZE }

    private enum CastOp {
        TRUNC, ZEXT, SEXT, FP_TO_UI, FP_TO_SI, UI_TO_FP, SI_TO_FP, FP_TRUNC, FP_EXT,
        PTR_TO_INT, INT_TO_PTR, BITCAST, ADDR_SPACE_CAST
    }

    private static final int NO_UNSIGNED_WRAP = 1;
    private static final int NO_SIGNED_WRAP = 2;
    private static final int EXACT = 4;

    private final LLVMContext context;
    private volatile long handle;

    public IRBuilder(LLVMContext context) {
        this.context = Objects.requireNonNull(context, "context");
        handle = BuilderNative.create(context.handle());
    }

    public LLVMContext getContext() {
        return context;
    }

    private long handle() {
        long id = handle;
        if (id == 0) {
            throw new IllegalStateException("IRBuilder is closed");
        }
        context.handle();
        return id;
    }

    @Override
    public synchronized void close() {
        if (handle != 0) {
            BuilderNative.dispose(handle);
            handle = 0;
        }
    }

    public void setInsertPoint(BasicBlock block) {
        BuilderNative.setInsertPoint(handle(), context.check(block), false);
    }

    /** Places the insertion point immediately before an instruction. */
    public void setInsertPoint(Instruction before) {
        BuilderNative.setInsertPoint(handle(), context.check(before), true);
    }

    public void clearInsertionPoint() {
        BuilderNative.clearInsertionPoint(handle());
    }

    /** Returns the current insertion block, or null when the insertion point is clear. */
    public BasicBlock getInsertBlock() {
        return (BasicBlock) Value.wrap(context, BuilderNative.getInsertBlock(handle()));
    }

    /** Inserts a detached instruction at the current position. */
    public void insert(Instruction instruction) {
        BuilderNative.insert(handle(), context.check(instruction));
    }

    private Value binary(BinaryOp op, Value left, Value right, String name, int flags) {
        return Value.wrap(context, BuilderNative.binary(handle(), op.ordinal(), context.check(left),
                context.check(right), name, flags));
    }

    private static int wrapping(boolean noUnsignedWrap, boolean noSignedWrap) {
        return (noUnsignedWrap ? NO_UNSIGNED_WRAP : 0) | (noSignedWrap ? NO_SIGNED_WRAP : 0);
    }

    private Value unary(UnaryOp op, Value input, String name, int flags) {
        return Value.wrap(context, BuilderNative.unary(handle(), op.ordinal(), context.check(input), name, flags));
    }

    private Value cast(CastOp op, Value input, Type type, String name) {
        return Value.wrap(context, BuilderNative.cast(handle(), op.ordinal(), context.check(input),
                context.check(type), name));
    }

    public Value createAdd(Value left, Value right) {
        return createAdd(left, right, "");
    }

    public Value createAdd(Value left, Value right, String name) {
        return binary(BinaryOp.ADD, left, right, name, 0);
    }

    public Value createAdd(Value left, Value right, String name, boolean noUnsignedWrap, boolean noSignedWrap) {
        return binary(BinaryOp.ADD, left, right, name, wrapping(noUnsignedWrap, noSignedWrap));
    }

    public Value createSub(Value left, Value right) {
        return createSub(left, right, "");
    }

    public Value createSub(Value left, Value right, String name) {
        return binary(BinaryOp.SUB, left, right, name, 0);
    }

    public Value createSub(Value left, Value right, String name, boolean noUnsignedWrap, boolean noSignedWrap) {
        return binary(BinaryOp.SUB, left, right, name, wrapping(noUnsignedWrap, noSignedWrap));
    }

    public Value createMul(Value left, Value right) {
        return createMul(left, right, "");
    }

    public Value createMul(Value left, Value right, String name) {
        return binary(BinaryOp.MUL, left, right, name, 0);
    }

    public Value createMul(Value left, Value right, String name, boolean noUnsignedWrap, boolean noSignedWrap) {
        return binary(BinaryOp.MUL, left, right, name, wrapping(noUnsignedWrap, noSignedWrap));
    }

    public Value createUDiv(Value left, Value right) {
        return createUDiv(left, right, "");
    }

    public Value createUDiv(Value left, Value right, String name) {
        return binary(BinaryOp.UDIV, left, right, name, 0);
    }

    public Value createUDiv(Value left, Value right, String name, boolean exact) {
        return binary(BinaryOp.UDIV, left, right, name, exact ? EXACT : 0);
    }

    public Value createSDiv(Value left, Value right) {
        return createSDiv(left, right, "");
    }

    public Value createSDiv(Value left, Value right, String name) {
        return binary(BinaryOp.SDIV, left, right, name, 0);
    }

    public Value createSDiv(Value left, Value right, String name, boolean exact) {
        return binary(BinaryOp.SDIV, left, right, name, exact ? EXACT : 0);
    }

    public Value createURem(Value left, Value right) {
        return createURem(left, right, "");
    }

    public Value createURem(Value left, Value right, String name) {
        return binary(BinaryOp.UREM, left, right, name, 0);
    }

    public Value createSRem(Value left, Value right) {
        return createSRem(left, right, "");
    }

    public Value createSRem(Value left, Value right, String name) {
        return binary(BinaryOp.SREM, left, right, name, 0);
    }

    public Value createShl(Value left, Value right) {
        return createShl(left, right, "");
    }

    public Value createShl(Value left, Value right, String name) {
        return binary(BinaryOp.SHL, left, right, name, 0);
    }

    public Value createShl(Value left, Value right, String name, boolean noUnsignedWrap, boolean noSignedWrap) {
        return binary(BinaryOp.SHL, left, right, name, wrapping(noUnsignedWrap, noSignedWrap));
    }

    public Value createLShr(Value left, Value right) {
        return createLShr(left, right, "");
    }

    public Value createLShr(Value left, Value right, String name) {
        return binary(BinaryOp.LSHR, left, right, name, 0);
    }

    public Value createLShr(Value left, Value right, String name, boolean exact) {
        return binary(BinaryOp.LSHR, left, right, name, exact ? EXACT : 0);
    }

    public Value createAShr(Value left, Value right) {
        return createAShr(left, right, "");
    }

    public Value createAShr(Value left, Value right, String name) {
        return binary(BinaryOp.ASHR, left, right, name, 0);
    }

    public Value createAShr(Value left, Value right, String name, boolean exact) {
        return binary(BinaryOp.ASHR, left, right, name, exact ? EXACT : 0);
    }

    public Value createAnd(Value left, Value right) {
        return createAnd(left, right, "");
    }

    public Value createAnd(Value left, Value right, String name) {
        return binary(BinaryOp.AND, left, right, name, 0);
    }

    public Value createOr(Value left, Value right) {
        return createOr(left, right, "");
    }

    public Value createOr(Value left, Value right, String name) {
        return binary(BinaryOp.OR, left, right, name, 0);
    }

    public Value createXor(Value left, Value right) {
        return createXor(left, right, "");
    }

    public Value createXor(Value left, Value right, String name) {
        return binary(BinaryOp.XOR, left, right, name, 0);
    }

    public Value createFAdd(Value left, Value right) {
        return createFAdd(left, right, "");
    }

    public Value createFAdd(Value left, Value right, String name) {
        return binary(BinaryOp.FADD, left, right, name, 0);
    }

    public Value createFSub(Value left, Value right) {
        return createFSub(left, right, "");
    }

    public Value createFSub(Value left, Value right, String name) {
        return binary(BinaryOp.FSUB, left, right, name, 0);
    }

    public Value createFMul(Value left, Value right) {
        return createFMul(left, right, "");
    }

    public Value createFMul(Value left, Value right, String name) {
        return binary(BinaryOp.FMUL, left, right, name, 0);
    }

    public Value createFDiv(Value left, Value right) {
        return createFDiv(left, right, "");
    }

    public Value createFDiv(Value left, Value right, String name) {
        return binary(BinaryOp.FDIV, left, right, name, 0);
    }

    public Value createFRem(Value left, Value right) {
        return createFRem(left, right, "");
    }

    public Value createFRem(Value left, Value right, String name) {
        return binary(BinaryOp.FREM, left, right, name, 0);
    }

    public Value createNeg(Value value) {
        return createNeg(value, "");
    }

    public Value createNeg(Value value, String name) {
        return unary(UnaryOp.NEG, value, name, 0);
    }

    public Value createNot(Value value) {
        return createNot(value, "");
    }

    public Value createNot(Value value, String name) {
        return unary(UnaryOp.NOT, value, name, 0);
    }

    public Value createFNeg(Value value) {
        return createFNeg(value, "");
    }

    public Value createFNeg(Value value, String name) {
        return unary(UnaryOp.FNEG, value, name, 0);
    }

    public Value createFreeze(Value value) {
        return createFreeze(value, "");
    }

    public Value createFreeze(Value value, String name) {
        return unary(UnaryOp.FREEZE, value, name, 0);
    }

    public Value createTrunc(Value value, Type type) {
        return createTrunc(value, type, "");
    }

    public Value createTrunc(Value value, Type type, String name) {
        return cast(CastOp.TRUNC, value, type, name);
    }

    public Value createZExt(Value value, Type type) {
        return createZExt(value, type, "");
    }

    public Value createZExt(Value value, Type type, String name) {
        return cast(CastOp.ZEXT, value, type, name);
    }

    public Value createSExt(Value value, Type type) {
        return createSExt(value, type, "");
    }

    public Value createSExt(Value value, Type type, String name) {
        return cast(CastOp.SEXT, value, type, name);
    }

    public Value createFPToUI(Value value, Type type) {
        return createFPToUI(value, type, "");
    }

    public Value createFPToUI(Value value, Type type, String name) {
        return cast(CastOp.FP_TO_UI, value, type, name);
    }

    public Value createFPToSI(Value value, Type type) {
        return createFPToSI(value, type, "");
    }

    public Value createFPToSI(Value value, Type type, String name) {
        return cast(CastOp.FP_TO_SI, value, type, name);
    }

    public Value createUIToFP(Value value, Type type) {
        return createUIToFP(value, type, "");
    }

    public Value createUIToFP(Value value, Type type, String name) {
        return cast(CastOp.UI_TO_FP, value, type, name);
    }

    public Value createSIToFP(Value value, Type type) {
        return createSIToFP(value, type, "");
    }

    public Value createSIToFP(Value value, Type type, String name) {
        return cast(CastOp.SI_TO_FP, value, type, name);
    }

    public Value createFPTrunc(Value value, Type type) {
        return createFPTrunc(value, type, "");
    }

    public Value createFPTrunc(Value value, Type type, String name) {
        return cast(CastOp.FP_TRUNC, value, type, name);
    }

    public Value createFPExt(Value value, Type type) {
        return createFPExt(value, type, "");
    }

    public Value createFPExt(Value value, Type type, String name) {
        return cast(CastOp.FP_EXT, value, type, name);
    }

    public Value createPtrToInt(Value value, Type type) {
        return createPtrToInt(value, type, "");
    }

    public Value createPtrToInt(Value value, Type type, String name) {
        return cast(CastOp.PTR_TO_INT, value, type, name);
    }

    public Value createIntToPtr(Value value, Type type) {
        return createIntToPtr(value, type, "");
    }

    public Value createIntToPtr(Value value, Type type, String name) {
        return cast(CastOp.INT_TO_PTR, value, type, name);
    }

    public Value createBitCast(Value value, Type type) {
        return createBitCast(value, type, "");
    }

    public Value createBitCast(Value value, Type type, String name) {
        return cast(CastOp.BITCAST, value, type, name);
    }

    public Value createAddrSpaceCast(Value value, Type type) {
        return createAddrSpaceCast(value, type, "");
    }

    public Value createAddrSpaceCast(Value value, Type type, String name) {
        return cast(CastOp.ADDR_SPACE_CAST, value, type, name);
    }

    public Value createICmp(IntPredicate predicate, Value left, Value right) {
        return createICmp(predicate, left, right, "");
    }

    public Value createICmp(IntPredicate predicate, Value left, Value right, String name) {
        return Value.wrap(context, BuilderNative.compare(handle(), false, predicate.ordinal(), context.check(left),
                context.check(right), name));
    }

    public Value createFCmp(RealPredicate predicate, Value left, Value right) {
        return createFCmp(predicate, left, right, "");
    }

    public Value createFCmp(RealPredicate predicate, Value left, Value right, String name) {
        return Value.wrap(context, BuilderNative.compare(handle(), true, predicate.ordinal(), context.check(left),
                context.check(right), name));
    }

    public Value createSelect(Value condition, Value ifTrue, Value ifFalse) {
        return createSelect(condition, ifTrue, ifFalse, "");
    }

    public Value createSelect(Value condition, Value ifTrue, Value ifFalse, String name) {
        return Value.wrap(context, BuilderNative.select(handle(), context.check(condition), context.check(ifTrue),
                context.check(ifFalse), name));
    }

    public AllocaInst createAlloca(Type type) {
        return createAlloca(type, "");
    }

    public AllocaInst createAlloca(Type type, String name) {
        return createAlloca(type, null, name);
    }

    public AllocaInst createAlloca(Type type, Value arraySize, String name) {
        return (AllocaInst) Value.wrap(context, BuilderNative.alloca(handle(), context.check(type),
                arraySize == null ? 0 : context.check(arraySize), -1, name));
    }

    public AllocaInst createAlloca(Type type, int addressSpace, Value arraySize, String name) {
        if (addressSpace < 0) {
            throw new IllegalArgumentException("Address space must be non-negative");
        }
        return (AllocaInst) Value.wrap(context, BuilderNative.alloca(handle(), context.check(type),
                arraySize == null ? 0 : context.check(arraySize), addressSpace, name));
    }

    public LoadInst createLoad(Type type, Value pointer) {
        return createLoad(type, pointer, "");
    }

    public LoadInst createLoad(Type type, Value pointer, String name) {
        return createAlignedLoad(type, pointer, 0, false, name);
    }

    public LoadInst createAlignedLoad(Type type, Value pointer, int alignment, boolean isVolatile, String name) {
        return (LoadInst) Value.wrap(context, BuilderNative.load(handle(), context.check(type),
                context.check(pointer), isVolatile, alignment, name));
    }

    public StoreInst createStore(Value value, Value pointer) {
        return createAlignedStore(value, pointer, 0, false);
    }

    public StoreInst createAlignedStore(Value value, Value pointer, int alignment, boolean isVolatile) {
        return (StoreInst) Value.wrap(context, BuilderNative.store(handle(), context.check(value),
                context.check(pointer), isVolatile, alignment));
    }

    public Value createGEP(Type type, Value pointer, List<? extends Value> indices) {
        return createGEP(type, pointer, indices, "");
    }

    public Value createGEP(Type type, Value pointer, List<? extends Value> indices, String name) {
        return gep(type, pointer, indices, false, name);
    }

    public Value createInBoundsGEP(Type type, Value pointer, List<? extends Value> indices) {
        return createInBoundsGEP(type, pointer, indices, "");
    }

    public Value createInBoundsGEP(Type type, Value pointer, List<? extends Value> indices, String name) {
        return gep(type, pointer, indices, true, name);
    }

    private Value gep(Type type, Value pointer, List<? extends Value> indices, boolean inBounds, String name) {
        return Value.wrap(context, BuilderNative.gep(handle(), context.check(type), context.check(pointer),
                context.valueHandles(indices), inBounds, name));
    }

    public PHINode createPHI(Type type, int reservedValues) {
        return createPHI(type, reservedValues, "");
    }

    public PHINode createPHI(Type type, int reservedValues, String name) {
        return (PHINode) Value.wrap(context, BuilderNative.phi(handle(), context.check(type), reservedValues, name));
    }

    public SwitchInst createSwitch(Value condition, BasicBlock defaultDestination, int reservedCases) {
        return (SwitchInst) Value.wrap(context, BuilderNative.switchInst(handle(), context.check(condition),
                context.check(defaultDestination), reservedCases));
    }

    public BranchInst createBr(BasicBlock destination) {
        return (BranchInst) Value.wrap(context, BuilderNative.branch(handle(), 0, context.check(destination), 0));
    }

    public BranchInst createCondBr(Value condition, BasicBlock ifTrue, BasicBlock ifFalse) {
        return (BranchInst) Value.wrap(context, BuilderNative.branch(handle(), context.check(condition),
                context.check(ifTrue), context.check(ifFalse)));
    }

    public ReturnInst createRet(Value value) {
        return (ReturnInst) Value.wrap(context, BuilderNative.ret(handle(), context.check(value)));
    }

    public ReturnInst createRetVoid() {
        return (ReturnInst) Value.wrap(context, BuilderNative.ret(handle(), 0));
    }

    public Instruction createUnreachable() {
        return (Instruction) Value.wrap(context, BuilderNative.unreachable(handle()));
    }

    public CallInst createCall(Function callee, List<? extends Value> arguments) {
        return createCall(callee, arguments, "");
    }

    public CallInst createCall(Function callee, List<? extends Value> arguments, String name) {
        return createCall(callee.getFunctionType(), callee, arguments, name);
    }

    public CallInst createCall(FunctionType type, Value callee, List<? extends Value> arguments) {
        return createCall(type, callee, arguments, "");
    }

    public CallInst createCall(FunctionType type, Value callee, List<? extends Value> arguments, String name) {
        return (CallInst) Value.wrap(context, BuilderNative.call(handle(), context.check(type), context.check(callee),
                context.valueHandles(arguments), name));
    }

    public InvokeInst createInvoke(FunctionType type, Value callee, BasicBlock normal, BasicBlock unwind,
                                   List<? extends Value> arguments, String name) {
        return (InvokeInst) Value.wrap(context, BuilderNative.invoke(handle(), context.check(type), context.check(callee),
                context.valueHandles(arguments), context.check(normal), context.check(unwind), name));
    }

    public LandingPadInst createLandingPad(Type type, int reservedClauses, String name) {
        return (LandingPadInst) Value.wrap(context, BuilderNative.landingPad(handle(), context.check(type),
                reservedClauses, name));
    }

    public Instruction createResume(Value exception) {
        return (Instruction) Value.wrap(context, BuilderNative.resume(handle(), context.check(exception)));
    }

    public Value createExtractElement(Value vector, Value index, String name) {
        return Value.wrap(context, BuilderNative.element(handle(), context.check(vector), 0, context.check(index), name));
    }

    public Value createInsertElement(Value vector, Value value, Value index, String name) {
        return Value.wrap(context, BuilderNative.element(handle(), context.check(vector), context.check(value),
                context.check(index), name));
    }

    public Value createShuffleVector(Value first, Value second, int[] mask, String name) {
        return Value.wrap(context, BuilderNative.shuffle(handle(), context.check(first), context.check(second), mask, name));
    }

    public Value createExtractValue(Value aggregate, int[] indices, String name) {
        return Value.wrap(context, BuilderNative.aggregate(handle(), context.check(aggregate), 0, indices, name));
    }

    public Value createInsertValue(Value aggregate, Value element, int[] indices, String name) {
        return Value.wrap(context, BuilderNative.aggregate(handle(), context.check(aggregate), context.check(element),
                indices, name));
    }

    public FenceInst createFence(AtomicOrdering ordering, SyncScope scope) {
        return (FenceInst) Value.wrap(context, BuilderNative.fence(handle(), ordering.ordinal(), singleThread(scope)));
    }

    public AtomicRMWInst createAtomicRMW(AtomicRmwOperation operation, Value pointer, Value value,
                                         int alignment, AtomicOrdering ordering, SyncScope scope) {
        return (AtomicRMWInst) Value.wrap(context, BuilderNative.atomicRmw(handle(), operation.ordinal(),
                context.check(pointer), context.check(value), ordering.ordinal(), alignment, singleThread(scope)));
    }

    public AtomicCmpXchgInst createAtomicCmpXchg(Value pointer, Value expected, Value replacement, int alignment,
                                                AtomicOrdering success, AtomicOrdering failure, SyncScope scope,
                                                boolean weak) {
        return (AtomicCmpXchgInst) Value.wrap(context, BuilderNative.atomicCmpXchg(handle(), context.check(pointer),
                context.check(expected), context.check(replacement), success.ordinal(), failure.ordinal(), alignment,
                singleThread(scope), weak));
    }

    static boolean singleThread(SyncScope scope) {
        return Objects.requireNonNull(scope, "scope") == SyncScope.SINGLE_THREAD;
    }
}
