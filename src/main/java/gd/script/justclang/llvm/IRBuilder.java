package gd.script.justclang.llvm;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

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
    private static final int NON_NEGATIVE = 8;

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
    public void close() {
        long owned = handle;
        if (owned != 0) {
            BuilderNative.dispose(owned);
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

    /** An insertion point immediately before an instruction or at the end of a block. */
    public record InsertPoint(BasicBlock block, Instruction before) {}

    public InsertPoint saveIP() {
        long[] position = BuilderNative.saveInsertionPoint(handle());
        return new InsertPoint((BasicBlock) Value.wrap(context, position[0]),
                (Instruction) Value.wrap(context, position[1]));
    }

    public void restoreIP(InsertPoint position) {
        Objects.requireNonNull(position, "position");
        if (position.before() != null) {
            if (position.block() == null || !position.block().equals(position.before().getParent())) {
                throw new IllegalArgumentException("Insertion instruction no longer belongs to its saved block");
            }
            setInsertPoint(position.before());
        } else if (position.block() != null) {
            setInsertPoint(position.block());
        } else {
            clearInsertionPoint();
        }
    }

    /** Places the builder at the first ordinary insertion point after PHIs and any exception pad. */
    public void setInsertPointAtStart(BasicBlock block) {
        BuilderNative.position(handle(), context.check(block), 1);
    }

    public void setInsertPointAfter(Instruction instruction) {
        BuilderNative.position(handle(), context.check(instruction), 0);
    }

    public void setInsertPointPastAllocas(Function function) {
        BuilderNative.position(handle(), context.check(function), 2);
    }

    public InsertPointGuard guardInsertPoint() {
        return new InsertPointGuard(saveIP(), getCurrentDebugLocation());
    }

    public final class InsertPointGuard implements AutoCloseable {
        private InsertPoint saved;
        private final DILocation location;

        private InsertPointGuard(InsertPoint saved, DILocation location) {
            this.saved = saved;
            this.location = location;
        }

        @Override
        public void close() {
            if (saved != null) {
                restoreIP(saved);
                setCurrentDebugLocation(location);
                saved = null;
            }
        }
    }

    public Set<FastMathFlag> getFastMathFlags() {
        return FastMathFlag.fromMask(BuilderNative.getFastMathFlags(handle()));
    }

    public void setFastMathFlags(Set<FastMathFlag> flags) {
        BuilderNative.setFastMathFlags(handle(), FastMathFlag.mask(flags));
    }

    public void setConstrainedFP(boolean enabled, FPRoundingMode rounding, FPExceptionBehavior exceptions) {
        BuilderNative.setConstrainedFP(handle(), enabled, rounding.ordinal(), exceptions.ordinal());
    }

    public void setConstrainedFPFunctionAttr() {
        BuilderNative.setConstrainedFPFunctionAttr(handle());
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
        return cast(op, input, type, name, 0);
    }

    private Value cast(CastOp op, Value input, Type type, String name, int flags) {
        return Value.wrap(context, BuilderNative.cast(handle(), op.ordinal(), context.check(input),
                context.check(type), name, flags));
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

    public Value createTrunc(Value value, Type type, String name, boolean noUnsignedWrap, boolean noSignedWrap) {
        return cast(CastOp.TRUNC, value, type, name, wrapping(noUnsignedWrap, noSignedWrap));
    }

    public Value createZExt(Value value, Type type) {
        return createZExt(value, type, "");
    }

    public Value createZExt(Value value, Type type, String name) {
        return cast(CastOp.ZEXT, value, type, name);
    }

    public Value createZExt(Value value, Type type, String name, boolean nonNegative) {
        return cast(CastOp.ZEXT, value, type, name, nonNegative ? NON_NEGATIVE : 0);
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

    public Value createUIToFP(Value value, Type type, String name, boolean nonNegative) {
        return cast(CastOp.UI_TO_FP, value, type, name, nonNegative ? NON_NEGATIVE : 0);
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

    public Value createIntCast(Value value, Type type, boolean signed, String name) {
        return Value.wrap(context, BuilderNative.intCast(handle(), context.check(value), context.check(type),
                signed, LLVMContext.name(name)));
    }

    public Value createICmp(IntPredicate predicate, Value left, Value right) {
        return createICmp(predicate, left, right, "");
    }

    public Value createICmp(IntPredicate predicate, Value left, Value right, String name) {
        return Value.wrap(context, BuilderNative.compare(handle(), false, predicate.ordinal(), context.check(left),
                context.check(right), name, false));
    }

    public Value createFCmp(RealPredicate predicate, Value left, Value right) {
        return createFCmp(predicate, left, right, "");
    }

    public Value createFCmp(RealPredicate predicate, Value left, Value right, String name) {
        return Value.wrap(context, BuilderNative.compare(handle(), true, predicate.ordinal(), context.check(left),
                context.check(right), name, false));
    }

    public Value createFCmpS(RealPredicate predicate, Value left, Value right, String name) {
        return Value.wrap(context, BuilderNative.compare(handle(), true, predicate.ordinal(), context.check(left),
                context.check(right), name, true));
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
                context.check(pointer), isVolatile, alignment, name, AtomicOrdering.NOT_ATOMIC.ordinal(), ""));
    }

    public LoadInst createAtomicLoad(Type type, Value pointer, int alignment, AtomicOrdering ordering,
                                     SyncScope scope, String name) {
        return createAtomicLoad(type, pointer, alignment, ordering, scope.nativeName(), name);
    }

    public LoadInst createAtomicLoad(Type type, Value pointer, int alignment, AtomicOrdering ordering,
                                     String scope, String name) {
        return (LoadInst) Value.wrap(context, BuilderNative.load(handle(), context.check(type), context.check(pointer),
                false, alignment, name, atomicOrder(ordering), LLVMContext.name(scope)));
    }

    public StoreInst createStore(Value value, Value pointer) {
        return createAlignedStore(value, pointer, 0, false);
    }

    public StoreInst createAlignedStore(Value value, Value pointer, int alignment, boolean isVolatile) {
        return (StoreInst) Value.wrap(context, BuilderNative.store(handle(), context.check(value),
                context.check(pointer), isVolatile, alignment, AtomicOrdering.NOT_ATOMIC.ordinal(), ""));
    }

    public StoreInst createAtomicStore(Value value, Value pointer, int alignment, AtomicOrdering ordering,
                                       SyncScope scope) {
        return createAtomicStore(value, pointer, alignment, ordering, scope.nativeName());
    }

    public StoreInst createAtomicStore(Value value, Value pointer, int alignment, AtomicOrdering ordering,
                                       String scope) {
        return (StoreInst) Value.wrap(context, BuilderNative.store(handle(), context.check(value), context.check(pointer),
                false, alignment, atomicOrder(ordering), LLVMContext.name(scope)));
    }

    private static int atomicOrder(AtomicOrdering ordering) {
        if (ordering == AtomicOrdering.NOT_ATOMIC) {
            throw new IllegalArgumentException("An atomic instruction requires an atomic ordering");
        }
        return ordering.ordinal();
    }

    public Value createGEP(Type type, Value pointer, List<? extends Value> indices) {
        return createGEP(type, pointer, indices, "");
    }

    public Value createGEP(Type type, Value pointer, List<? extends Value> indices, String name) {
        return createGEP(type, pointer, indices, Set.of(), name);
    }

    public Value createInBoundsGEP(Type type, Value pointer, List<? extends Value> indices) {
        return createInBoundsGEP(type, pointer, indices, "");
    }

    public Value createInBoundsGEP(Type type, Value pointer, List<? extends Value> indices, String name) {
        return createGEP(type, pointer, indices, Set.of(GEPNoWrapFlag.IN_BOUNDS), name);
    }

    public Value createGEP(Type type, Value pointer, List<? extends Value> indices,
                           Set<GEPNoWrapFlag> flags, String name) {
        return Value.wrap(context, BuilderNative.gep(handle(), context.check(type), context.check(pointer),
                context.valueHandles(indices), GEPNoWrapFlag.mask(flags), name));
    }

    public Value createStructGEP(StructType type, Value pointer, int field, String name) {
        if (field < 0 || field >= type.elements().size()) {
            throw new IndexOutOfBoundsException("LLVM struct field index out of range");
        }
        var i32 = Type.getInt32Ty(context);
        return createGEP(type, pointer, List.of(ConstantInt.get(i32, 0), ConstantInt.get(i32, field)),
                Set.of(GEPNoWrapFlag.IN_BOUNDS, GEPNoWrapFlag.NO_UNSIGNED_WRAP), name);
    }

    public Value createIsNull(Value value, String name) {
        return createICmp(IntPredicate.EQ, value, Constant.getNullValue(value.getType()), name);
    }

    public Value createIsNotNull(Value value, String name) {
        return createICmp(IntPredicate.NE, value, Constant.getNullValue(value.getType()), name);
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

    public ReturnInst createAggregateRet(List<? extends Value> values) {
        return (ReturnInst) Value.wrap(context, BuilderNative.aggregateRet(handle(), context.valueHandles(values)));
    }

    public GlobalVariable createGlobalString(String text, String name) {
        return createGlobalString(text, name, 0, null, true);
    }

    /**
     * Creates a global UTF-8 string and applies LLVM's default string linkage and alignment.
     * A null module selects the module at the current insertion point.
     */
    public GlobalVariable createGlobalString(String text, String name, int addressSpace, Module module,
                                              boolean addNull) {
        return createGlobalString(Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8),
                name, addressSpace, module, addNull);
    }

    public GlobalVariable createGlobalString(byte[] bytes, String name, int addressSpace, Module module,
                                              boolean addNull) {
        long owner = 0;
        if (module != null) {
            context.requireContext(module.getContext());
            owner = module.handle();
        }
        return (GlobalVariable) Value.wrap(context, BuilderNative.globalString(handle(), owner,
                Objects.requireNonNull(bytes, "bytes"), LLVMContext.name(name), addressSpace, addNull));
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
        return createFence(ordering, scope.nativeName());
    }

    public FenceInst createFence(AtomicOrdering ordering, String scope) {
        return (FenceInst) Value.wrap(context, BuilderNative.fence(handle(), ordering.ordinal(), LLVMContext.name(scope)));
    }

    public AtomicRMWInst createAtomicRMW(AtomicRmwOperation operation, Value pointer, Value value,
                                         int alignment, AtomicOrdering ordering, SyncScope scope) {
        return createAtomicRMW(operation, pointer, value, alignment, ordering, scope.nativeName());
    }

    public AtomicRMWInst createAtomicRMW(AtomicRmwOperation operation, Value pointer, Value value,
                                         int alignment, AtomicOrdering ordering, String scope) {
        return (AtomicRMWInst) Value.wrap(context, BuilderNative.atomicRmw(handle(), operation.ordinal(),
                context.check(pointer), context.check(value), ordering.ordinal(), alignment, LLVMContext.name(scope)));
    }

    public AtomicCmpXchgInst createAtomicCmpXchg(Value pointer, Value expected, Value replacement, int alignment,
                                                AtomicOrdering success, AtomicOrdering failure, SyncScope scope,
                                                boolean weak) {
        return createAtomicCmpXchg(pointer, expected, replacement, alignment, success, failure, scope.nativeName(), weak);
    }

    public AtomicCmpXchgInst createAtomicCmpXchg(Value pointer, Value expected, Value replacement, int alignment,
                                                AtomicOrdering success, AtomicOrdering failure, String scope,
                                                boolean weak) {
        return (AtomicCmpXchgInst) Value.wrap(context, BuilderNative.atomicCmpXchg(handle(), context.check(pointer),
                context.check(expected), context.check(replacement), success.ordinal(), failure.ordinal(), alignment,
                LLVMContext.name(scope), weak));
    }

    /** Emits a conditional region and leaves the builder at its continuation. */
    public BasicBlock ifThen(Value condition, Consumer<IRBuilder> body) {
        return conditional(condition, Objects.requireNonNull(body, "body"), null);
    }

    /** Emits both arms of a conditional region and leaves the builder at its continuation. */
    public BasicBlock ifElse(Value condition, Consumer<IRBuilder> thenBody, Consumer<IRBuilder> elseBody) {
        return conditional(condition, Objects.requireNonNull(thenBody, "thenBody"),
                Objects.requireNonNull(elseBody, "elseBody"));
    }

    private BasicBlock conditional(Value condition, Consumer<IRBuilder> thenBody, Consumer<IRBuilder> elseBody) {
        context.check(condition);
        if (!Type.getInt1Ty(context).equals(condition.getType())) {
            throw new IllegalArgumentException("Conditional region requires an i1 condition");
        }
        var point = saveIP();
        if (point.block() == null || point.before() != null || point.block().getTerminator() != null) {
            throw new IllegalStateException("Conditional region requires the end of an unterminated block");
        }
        var parent = point.block().getParent();
        var thenBlock = BasicBlock.create(context, "if.then", parent);
        var elseBlock = elseBody == null ? null : BasicBlock.create(context, "if.else", parent);
        var continuation = BasicBlock.create(context, "if.end", parent);
        createCondBr(condition, thenBlock, elseBlock == null ? continuation : elseBlock);
        emitConditionalArm(thenBlock, continuation, thenBody);
        if (elseBlock != null) emitConditionalArm(elseBlock, continuation, elseBody);
        setInsertPoint(continuation);
        return continuation;
    }

    private void emitConditionalArm(BasicBlock block, BasicBlock continuation, Consumer<IRBuilder> body) {
        setInsertPoint(block);
        body.accept(this);
        var end = getInsertBlock();
        if (end == null || !continuation.getParent().equals(end.getParent())) {
            throw new IllegalStateException("Conditional callback left its function");
        }
        if (end.getTerminator() == null) createBr(continuation);
    }

    public CallInst createCall(InlineAsm assembly, List<? extends Value> arguments) {
        return createCall(assembly, arguments, "");
    }

    public CallInst createCall(InlineAsm assembly, List<? extends Value> arguments, String name) {
        return createCall(assembly.getFunctionType(), assembly, arguments, name);
    }

    public CallInst createCall(FunctionCallee callee, List<? extends Value> arguments) {
        return createCall(callee, arguments, "");
    }

    public CallInst createCall(FunctionCallee callee, List<? extends Value> arguments, String name) {
        return createCall(callee.getFunctionType(), callee.getCallee(), arguments, name);
    }

    public CallInst createCall(Function callee, List<? extends Value> arguments,
                               List<OperandBundleDef> bundles, String name) {
        return createCall(callee.getFunctionType(), callee, arguments, bundles, name);
    }

    public CallInst createCall(FunctionType type, Value callee, List<? extends Value> arguments,
                               List<OperandBundleDef> bundles, String name) {
        var snapshot = List.copyOf(bundles);
        return new CallInst(context, AbiNative.createCall(handle(), context.check(type), context.check(callee),
                context.valueHandles(arguments), OperandBundleDef.tags(snapshot),
                OperandBundleDef.handles(context, snapshot), LLVMContext.name(name)));
    }

    public InvokeInst createInvoke(FunctionType type, Value callee, BasicBlock normal, BasicBlock unwind,
                                   List<? extends Value> arguments, List<OperandBundleDef> bundles, String name) {
        var snapshot = List.copyOf(bundles);
        return new InvokeInst(context, AbiNative.createInvoke(handle(), context.check(type), context.check(callee),
                context.check(normal), context.check(unwind), context.valueHandles(arguments),
                OperandBundleDef.tags(snapshot), OperandBundleDef.handles(context, snapshot), LLVMContext.name(name)));
    }

    /** Reads a named hardware register using an inline assembly constraint. */
    public CallInst createReadRegister(Type type, String registerName, String name) {
        var signature = FunctionType.get(type, List.of(), false);
        var assembly = InlineAsm.get(signature, "", "=" + registerConstraint(registerName), true);
        return createCall(assembly, List.of(), name);
    }

    /** Writes a named hardware register using an inline assembly constraint. */
    public CallInst createWriteRegister(Value value, String registerName) {
        var signature = FunctionType.get(Type.getVoidTy(context), List.of(value.getType()), false);
        var assembly = InlineAsm.get(signature, "", registerConstraint(registerName), true);
        return createCall(assembly, List.of(value));
    }

    private static String registerConstraint(String name) {
        LLVMContext.name(name);
        if (name.isEmpty() || name.indexOf('{') >= 0 || name.indexOf('}') >= 0 || name.indexOf(',') >= 0) {
            throw new IllegalArgumentException("Expected an LLVM inline assembly register name");
        }
        return "{" + name + "}";
    }

    public IndirectBrInst createIndirectBr(Value address, int reservedDestinations) {
        return (IndirectBrInst) Value.wrap(context,
                CfgNative.indirectBr(handle(), context.check(address), reservedDestinations));
    }

    public CallBrInst createCallBr(FunctionType type, Value callee, BasicBlock defaultDestination,
                                   List<BasicBlock> indirectDestinations, List<? extends Value> arguments,
                                   String name) {
        return createCallBr(type, callee, defaultDestination, indirectDestinations, arguments, List.of(), name);
    }

    public CallBrInst createCallBr(FunctionType type, Value callee, BasicBlock defaultDestination,
                                   List<BasicBlock> indirectDestinations, List<? extends Value> arguments,
                                   List<OperandBundleDef> bundles, String name) {
        var bundleSnapshot = List.copyOf(bundles);
        return (CallBrInst) Value.wrap(context, CfgNative.callBr(handle(), context.check(type),
                context.check(callee), context.check(defaultDestination), context.valueHandles(indirectDestinations),
                context.valueHandles(arguments), OperandBundleDef.tags(bundleSnapshot),
                OperandBundleDef.handles(context, bundleSnapshot), LLVMContext.name(name)));
    }

    public VAArgInst createVAArg(Value listPointer, Type resultType, String name) {
        return (VAArgInst) Value.wrap(context,
                CfgNative.vaArg(handle(), context.check(listPointer), context.check(resultType), LLVMContext.name(name)));
    }

    /** Null denotes the outermost pad or unwinding to the caller, respectively. */
    public CatchSwitchInst createCatchSwitch(Value parentPad, BasicBlock unwind, int reservedHandlers, String name) {
        return (CatchSwitchInst) Value.wrap(context, CfgNative.catchSwitch(handle(),
                parentPad == null ? 0 : context.check(parentPad), unwind == null ? 0 : context.check(unwind),
                reservedHandlers, LLVMContext.name(name)));
    }

    public CatchPadInst createCatchPad(CatchSwitchInst parent, List<? extends Value> arguments, String name) {
        return (CatchPadInst) Value.wrap(context, CfgNative.funcletPad(handle(), true, context.check(parent),
                context.valueHandles(arguments), LLVMContext.name(name)));
    }

    /** Null denotes the outermost pad. */
    public CleanupPadInst createCleanupPad(Value parentPad, List<? extends Value> arguments, String name) {
        return (CleanupPadInst) Value.wrap(context, CfgNative.funcletPad(handle(), false,
                parentPad == null ? 0 : context.check(parentPad), context.valueHandles(arguments), LLVMContext.name(name)));
    }

    public CatchReturnInst createCatchRet(CatchPadInst pad, BasicBlock destination) {
        return (CatchReturnInst) Value.wrap(context,
                CfgNative.funcletReturn(handle(), true, context.check(pad), context.check(destination)));
    }

    /** Null denotes unwinding to the caller. */
    public CleanupReturnInst createCleanupRet(CleanupPadInst pad, BasicBlock unwind) {
        return (CleanupReturnInst) Value.wrap(context, CfgNative.funcletReturn(handle(), false,
                context.check(pad), unwind == null ? 0 : context.check(unwind)));
    }

    public CallInst createIntrinsic(String intrinsic, List<? extends Type> overloadTypes,
                                    List<? extends Value> arguments, String name) {
        return (CallInst) Value.wrap(context, IntrinsicNative.call(handle(), LLVMContext.name(intrinsic),
                context.typeHandles(overloadTypes), context.valueHandles(arguments), LLVMContext.name(name)));
    }

    public CallInst createIntrinsic(String intrinsic, List<? extends Type> overloadTypes,
                                    List<? extends Value> arguments) {
        return createIntrinsic(intrinsic, overloadTypes, arguments, "");
    }

    public CallInst createSAddWithOverflow(Value left, Value right, String name) {
        return createBinaryIntrinsic("llvm.sadd.with.overflow", left, right, name);
    }

    public CallInst createUAddWithOverflow(Value left, Value right, String name) {
        return createBinaryIntrinsic("llvm.uadd.with.overflow", left, right, name);
    }

    public CallInst createSSubWithOverflow(Value left, Value right, String name) {
        return createBinaryIntrinsic("llvm.ssub.with.overflow", left, right, name);
    }

    public CallInst createUSubWithOverflow(Value left, Value right, String name) {
        return createBinaryIntrinsic("llvm.usub.with.overflow", left, right, name);
    }

    public CallInst createSMulWithOverflow(Value left, Value right, String name) {
        return createBinaryIntrinsic("llvm.smul.with.overflow", left, right, name);
    }

    public CallInst createUMulWithOverflow(Value left, Value right, String name) {
        return createBinaryIntrinsic("llvm.umul.with.overflow", left, right, name);
    }

    private CallInst createBinaryIntrinsic(String intrinsic, Value left, Value right, String name) {
        return createIntrinsic(intrinsic, List.of(left.getType()), List.of(left, right), name);
    }

    private CallInst createUnaryIntrinsic(String intrinsic, Value value, String name) {
        return createIntrinsic(intrinsic, List.of(value.getType()), List.of(value), name);
    }

    public CallInst createAssumption(Value condition) {
        return createIntrinsic("llvm.assume", List.of(), List.of(condition));
    }

    public CallInst createBSwap(Value value, String name) {
        return createUnaryIntrinsic("llvm.bswap", value, name);
    }

    public CallInst createBitReverse(Value value, String name) {
        return createUnaryIntrinsic("llvm.bitreverse", value, name);
    }

    public CallInst createCtPop(Value value, String name) {
        return createUnaryIntrinsic("llvm.ctpop", value, name);
    }

    public CallInst createCtlz(Value value, boolean isZeroPoison, String name) {
        return createCountZeros("llvm.ctlz", value, isZeroPoison, name);
    }

    public CallInst createCttz(Value value, boolean isZeroPoison, String name) {
        return createCountZeros("llvm.cttz", value, isZeroPoison, name);
    }

    private CallInst createCountZeros(String intrinsic, Value value, boolean isZeroPoison, String name) {
        var flag = ConstantInt.get(Type.getInt1Ty(context), isZeroPoison ? 1 : 0);
        return createIntrinsic(intrinsic, List.of(value.getType()), List.of(value, flag), name);
    }

    public CallInst createFMA(Value first, Value second, Value third, String name) {
        return createIntrinsic("llvm.fma", List.of(first.getType()), List.of(first, second, third), name);
    }

    public CallInst createConvertFromFP16(Type resultType, Value bits, String name) {
        return createIntrinsic("llvm.convert.from.fp16", List.of(resultType), List.of(bits), name);
    }

    public CallInst createConvertToFP16(Value value, String name) {
        return createUnaryIntrinsic("llvm.convert.to.fp16", value, name);
    }

    private enum MemoryTransfer { COPY, MOVE, COPY_INLINE, ATOMIC_COPY, ATOMIC_MOVE }
    private enum MemorySet { SET, INLINE_SET, ATOMIC_SET }

    /** An alignment of zero leaves the corresponding alignment attribute unspecified. */
    public CallInst createMemCpy(Value destination, int destinationAlignment, Value source, int sourceAlignment,
                                 Value size, boolean isVolatile) {
        return memoryTransfer(MemoryTransfer.COPY, destination, destinationAlignment, source, sourceAlignment,
                size, isVolatile, 0);
    }

    public CallInst createMemMove(Value destination, int destinationAlignment, Value source, int sourceAlignment,
                                  Value size, boolean isVolatile) {
        return memoryTransfer(MemoryTransfer.MOVE, destination, destinationAlignment, source, sourceAlignment,
                size, isVolatile, 0);
    }

    public CallInst createMemCpyInline(Value destination, int destinationAlignment, Value source, int sourceAlignment,
                                       ConstantInt size, boolean isVolatile) {
        return memoryTransfer(MemoryTransfer.COPY_INLINE, destination, destinationAlignment, source, sourceAlignment,
                size, isVolatile, 0);
    }

    public CallInst createElementUnorderedAtomicMemCpy(Value destination, int destinationAlignment,
                                                       Value source, int sourceAlignment, Value size,
                                                       int elementSize) {
        return memoryTransfer(MemoryTransfer.ATOMIC_COPY, destination, destinationAlignment, source, sourceAlignment,
                size, false, elementSize);
    }

    public CallInst createElementUnorderedAtomicMemMove(Value destination, int destinationAlignment,
                                                        Value source, int sourceAlignment, Value size,
                                                        int elementSize) {
        return memoryTransfer(MemoryTransfer.ATOMIC_MOVE, destination, destinationAlignment, source, sourceAlignment,
                size, false, elementSize);
    }

    private CallInst memoryTransfer(MemoryTransfer operation, Value destination, int destinationAlignment,
                                     Value source, int sourceAlignment, Value size, boolean isVolatile,
                                     int atomicElementSize) {
        return (CallInst) Value.wrap(context, IntrinsicNative.memoryTransfer(handle(), operation.ordinal(),
                context.check(destination), destinationAlignment, context.check(source), sourceAlignment,
                context.check(size), isVolatile, atomicElementSize));
    }

    /** Writes the low byte value to a region. An alignment of zero leaves it unspecified. */
    public CallInst createMemSet(Value destination, Value value, Value size, int alignment, boolean isVolatile) {
        return memorySet(MemorySet.SET, destination, value, size, alignment, isVolatile, 0);
    }

    public CallInst createMemSetInline(Value destination, int alignment, Value value, ConstantInt size,
                                       boolean isVolatile) {
        return memorySet(MemorySet.INLINE_SET, destination, value, size, alignment, isVolatile, 0);
    }

    public CallInst createElementUnorderedAtomicMemSet(Value destination, Value value, Value size, int alignment,
                                                       int elementSize) {
        return memorySet(MemorySet.ATOMIC_SET, destination, value, size, alignment, false, elementSize);
    }

    private CallInst memorySet(MemorySet operation, Value destination, Value value, Value size, int alignment,
                               boolean isVolatile, int atomicElementSize) {
        return (CallInst) Value.wrap(context, IntrinsicNative.memorySet(handle(), operation.ordinal(),
                context.check(destination), alignment, context.check(value), context.check(size), isVolatile,
                atomicElementSize));
    }

    private enum Lifetime { START, END, INVARIANT_START }

    /** Marks the start of the lifetime of the allocation addressed by the pointer. */
    public CallInst createLifetimeStart(Value pointer) {
        return lifetime(Lifetime.START, pointer, null);
    }

    /** @deprecated LLVM 22 lifetime markers use the entire allocation and ignore the byte count. */
    @Deprecated
    public CallInst createLifetimeStart(Value pointer, ConstantInt size) {
        return lifetime(Lifetime.START, pointer, size);
    }

    /** Marks the end of the lifetime of the allocation addressed by the pointer. */
    public CallInst createLifetimeEnd(Value pointer) {
        return lifetime(Lifetime.END, pointer, null);
    }

    /** @deprecated LLVM 22 lifetime markers use the entire allocation and ignore the byte count. */
    @Deprecated
    public CallInst createLifetimeEnd(Value pointer, ConstantInt size) {
        return lifetime(Lifetime.END, pointer, size);
    }

    public CallInst createInvariantStart(Value pointer) {
        return createInvariantStart(pointer, null);
    }

    public CallInst createInvariantStart(Value pointer, ConstantInt size) {
        return lifetime(Lifetime.INVARIANT_START, pointer, size);
    }

    public CallInst createInvariantEnd(Value invariant, ConstantInt size, Value pointer) {
        return createIntrinsic("llvm.invariant.end", List.of(pointer.getType()), List.of(invariant, size, pointer));
    }

    private CallInst lifetime(Lifetime operation, Value pointer, ConstantInt size) {
        return (CallInst) Value.wrap(context, IntrinsicNative.lifetime(handle(), operation.ordinal(),
                context.check(pointer), optionalIntrinsicOperand(size)));
    }

    public CallInst createStackSave(String name) {
        return (CallInst) Value.wrap(context, IntrinsicNative.stackSave(handle(), LLVMContext.name(name)));
    }

    public CallInst createStackRestore(Value pointer) {
        return (CallInst) Value.wrap(context, IntrinsicNative.stackRestore(handle(), context.check(pointer)));
    }

    public CallInst createThreadLocalAddress(Value pointer, String name) {
        return createUnaryIntrinsic("llvm.threadlocal.address", pointer, name);
    }

    public CallInst createVAStart(Value address) {
        return createUnaryIntrinsic("llvm.va_start", address, "");
    }

    public CallInst createVAEnd(Value address) {
        return createUnaryIntrinsic("llvm.va_end", address, "");
    }

    public CallInst createVACopy(Value destination, Value source) {
        return createBinaryIntrinsic("llvm.va_copy", destination, source, "");
    }

    public Instruction createNoAliasScopeDeclaration(MDNode scope) {
        context.requireContext(Objects.requireNonNull(scope, "scope").getContext());
        return (Instruction) Value.wrap(context, IntrinsicNative.noAliasScopeDeclaration(handle(), scope.handle()));
    }

    private enum MaskedMemory { LOAD, STORE, GATHER, SCATTER, EXPAND_LOAD, COMPRESS_STORE }

    /** A null mask enables all lanes, and a null passthrough produces poison in disabled lanes. */
    public CallInst createMaskedLoad(Type type, Value pointer, int alignment, Value mask, Value passThrough,
                                     String name) {
        return maskedMemory(MaskedMemory.LOAD, type, null, pointer, alignment, mask, passThrough, name);
    }

    public CallInst createMaskedStore(Value data, Value pointer, int alignment, Value mask) {
        return maskedMemory(MaskedMemory.STORE, null, data, pointer, alignment, mask, null, "");
    }

    public CallInst createMaskedGather(Type type, Value pointers, int alignment, Value mask, Value passThrough,
                                       String name) {
        return maskedMemory(MaskedMemory.GATHER, type, null, pointers, alignment, mask, passThrough, name);
    }

    public CallInst createMaskedScatter(Value data, Value pointers, int alignment, Value mask) {
        return maskedMemory(MaskedMemory.SCATTER, null, data, pointers, alignment, mask, null, "");
    }

    public CallInst createMaskedExpandLoad(Type type, Value pointer, int alignment, Value mask, Value passThrough,
                                           String name) {
        return maskedMemory(MaskedMemory.EXPAND_LOAD, type, null, pointer, alignment, mask, passThrough, name);
    }

    public CallInst createMaskedCompressStore(Value data, Value pointer, int alignment, Value mask) {
        return maskedMemory(MaskedMemory.COMPRESS_STORE, null, data, pointer, alignment, mask, null, "");
    }

    private CallInst maskedMemory(MaskedMemory operation, Type type, Value data, Value pointer, int alignment,
                                   Value mask, Value passThrough, String name) {
        return (CallInst) Value.wrap(context, IntrinsicNative.maskedMemory(handle(), operation.ordinal(),
                type == null ? 0 : context.check(type), optionalIntrinsicOperand(data), context.check(pointer),
                alignment, optionalIntrinsicOperand(mask), optionalIntrinsicOperand(passThrough),
                LLVMContext.name(name)));
    }

    private long optionalIntrinsicOperand(Value value) {
        return value == null ? 0 : context.check(value);
    }

    public Value createVectorSplat(int elements, Value value, String name) {
        return createVectorSplat(elements, false, value, name);
    }

    public Value createVectorSplat(int elements, boolean scalable, Value value, String name) {
        return Value.wrap(context, IntrinsicNative.vectorSplat(handle(), elements, scalable,
                context.check(value), LLVMContext.name(name)));
    }

    public Value createVectorReverse(Value vector, String name) {
        return createUnaryIntrinsic("llvm.vector.reverse", vector, name);
    }

    public Value createVectorSplice(Value first, Value second, long offset, String name) {
        return Value.wrap(context, IntrinsicNative.vectorSplice(handle(), context.check(first),
                context.check(second), offset, LLVMContext.name(name)));
    }

    public CallInst createAddReduce(Value vector) {
        return createReduction("add", vector);
    }

    public CallInst createMulReduce(Value vector) {
        return createReduction("mul", vector);
    }

    public CallInst createAndReduce(Value vector) {
        return createReduction("and", vector);
    }

    public CallInst createOrReduce(Value vector) {
        return createReduction("or", vector);
    }

    public CallInst createXorReduce(Value vector) {
        return createReduction("xor", vector);
    }

    public CallInst createIntMaxReduce(Value vector, boolean signed) {
        return createReduction(signed ? "smax" : "umax", vector);
    }

    public CallInst createIntMinReduce(Value vector, boolean signed) {
        return createReduction(signed ? "smin" : "umin", vector);
    }

    public CallInst createFPMaxReduce(Value vector) {
        return createReduction("fmax", vector);
    }

    public CallInst createFPMinReduce(Value vector) {
        return createReduction("fmin", vector);
    }

    public CallInst createFPMaximumReduce(Value vector) {
        return createReduction("fmaximum", vector);
    }

    public CallInst createFPMinimumReduce(Value vector) {
        return createReduction("fminimum", vector);
    }

    private CallInst createReduction(String operation, Value vector) {
        return createUnaryIntrinsic("llvm.vector.reduce." + operation, vector, "");
    }

    public CallInst createFAddReduce(Value accumulator, Value vector) {
        return createIntrinsic("llvm.vector.reduce.fadd", List.of(vector.getType()), List.of(accumulator, vector));
    }

    public CallInst createFMulReduce(Value accumulator, Value vector) {
        return createIntrinsic("llvm.vector.reduce.fmul", List.of(vector.getType()), List.of(accumulator, vector));
    }

    public CallInst createGCStatepointCall(long id, int patchBytes, FunctionType signature, Value callee,
                                          List<? extends Value> arguments, List<? extends Value> deopt,
                                          List<? extends Value> live, String name) {
        return (CallInst) createGCStatepoint(id, patchBytes, signature, callee, arguments, deopt, live, 0, 0, name);
    }

    public InvokeInst createGCStatepointInvoke(long id, int patchBytes, FunctionType signature, Value callee,
                                              BasicBlock normal, BasicBlock unwind, List<? extends Value> arguments,
                                              List<? extends Value> deopt, List<? extends Value> live, String name) {
        return (InvokeInst) createGCStatepoint(id, patchBytes, signature, callee, arguments, deopt, live,
                context.check(normal), context.check(unwind), name);
    }

    private Value createGCStatepoint(long id, int patchBytes, FunctionType signature, Value callee,
                                      List<? extends Value> arguments, List<? extends Value> deopt,
                                      List<? extends Value> live, long normal, long unwind, String name) {
        return Value.wrap(context, IntrinsicNative.gcStatepoint(handle(), id, patchBytes, context.check(signature),
                context.check(callee), context.valueHandles(arguments), context.valueHandles(deopt),
                context.valueHandles(live), normal, unwind, LLVMContext.name(name)));
    }

    public CallInst createGCResult(Instruction statepoint, Type resultType, String name) {
        return (CallInst) Value.wrap(context, IntrinsicNative.gcResult(handle(), context.check(statepoint),
                context.check(resultType), LLVMContext.name(name)));
    }

    public CallInst createGCRelocate(Instruction statepoint, int baseIndex, int derivedIndex, Type resultType,
                                     String name) {
        return (CallInst) Value.wrap(context, IntrinsicNative.gcRelocate(handle(), context.check(statepoint),
                baseIndex, derivedIndex, context.check(resultType), LLVMContext.name(name)));
    }

    public CallInst createGCGetPointerBase(Value derived, String name) {
        Type pointerType = derived.getType();
        return createIntrinsic("llvm.experimental.gc.get.pointer.base", List.of(pointerType, pointerType),
                List.of(derived), name);
    }

    public CallInst createGCGetPointerOffset(Value derived, String name) {
        return createUnaryIntrinsic("llvm.experimental.gc.get.pointer.offset", derived, name);
    }


    /** Sets the source location propagated to subsequently created instructions. */
    public void setCurrentDebugLocation(DILocation location) {
        if (location != null) context.requireContext(location.getContext());
        DebugNative.setCurrentDebugLocation(handle(), location == null ? 0 : location.handle());
    }

    /** Returns the current source location, or null if it is unset. */
    public DILocation getCurrentDebugLocation() {
        return (DILocation) Metadata.wrap(context, DebugNative.getCurrentDebugLocation(handle()));
    }
}
