package gd.script.justclang.llvm;

import java.util.List;

/** A borrowed reference to an LLVM value. The native bridge detects erased values. */
public class Value {
    // Shared with the C++ runtime type dispatcher in ir_core.cpp.
    private enum Kind {
        VALUE, USER, CONSTANT, CONSTANT_INT, CONSTANT_FP, FUNCTION, GLOBAL_VARIABLE,
        ARGUMENT, BASIC_BLOCK, INSTRUCTION, ALLOCA, LOAD, STORE, PHI, CALL, RETURN,
        BRANCH, SWITCH, BINARY, GEP, ICMP, FCMP, SELECT, ATOMIC_RMW, ATOMIC_CMP_XCHG,
        FENCE, INVOKE, LANDING_PAD
    }

    private static final Kind[] KINDS = Kind.values();
    private final LLVMContext context;
    private final long handle;

    Value(LLVMContext context, long handle) {
        this.context = context;
        this.handle = handle;
    }

    static Value wrap(LLVMContext context, long handle) {
        if (handle == 0) {
            return null;
        }
        return switch (KINDS[CoreNative.valueKind(handle)]) {
            case VALUE -> new Value(context, handle);
            case USER -> new User(context, handle);
            case CONSTANT -> new Constant(context, handle);
            case CONSTANT_INT -> new ConstantInt(context, handle);
            case CONSTANT_FP -> new ConstantFP(context, handle);
            case FUNCTION -> new Function(context, handle);
            case GLOBAL_VARIABLE -> new GlobalVariable(context, handle);
            case ARGUMENT -> new Argument(context, handle);
            case BASIC_BLOCK -> new BasicBlock(context, handle);
            case INSTRUCTION -> new Instruction(context, handle);
            case ALLOCA -> new AllocaInst(context, handle);
            case LOAD -> new LoadInst(context, handle);
            case STORE -> new StoreInst(context, handle);
            case PHI -> new PHINode(context, handle);
            case CALL -> new CallInst(context, handle);
            case RETURN -> new ReturnInst(context, handle);
            case BRANCH -> new BranchInst(context, handle);
            case SWITCH -> new SwitchInst(context, handle);
            case BINARY -> new BinaryOperator(context, handle);
            case GEP -> new GetElementPtrInst(context, handle);
            case ICMP -> new ICmpInst(context, handle);
            case FCMP -> new FCmpInst(context, handle);
            case SELECT -> new SelectInst(context, handle);
            case ATOMIC_RMW -> new AtomicRMWInst(context, handle);
            case ATOMIC_CMP_XCHG -> new AtomicCmpXchgInst(context, handle);
            case FENCE -> new FenceInst(context, handle);
            case INVOKE -> new InvokeInst(context, handle);
            case LANDING_PAD -> new LandingPadInst(context, handle);
        };
    }

    public LLVMContext getContext() {
        return context;
    }

    public Type getType() {
        return Type.wrap(context, CoreNative.valueType(handle()));
    }

    public String getName() {
        return CoreNative.valueName(handle());
    }

    public void setName(String name) {
        CoreNative.setValueName(handle(), LLVMContext.name(name));
    }

    /** Returns a snapshot in use-list order, including repeated users. */
    public List<User> users() {
        return context.values(CoreNative.valueUsers(handle()), User.class);
    }

    public void replaceAllUsesWith(Value replacement) {
        CoreNative.replaceAllUsesWith(handle(), context.check(replacement));
    }

    @Override
    public final String toString() {
        return CoreNative.valuePrint(handle());
    }

    @Override
    public final boolean equals(Object other) {
        return other instanceof Value value && context == value.context && handle == value.handle;
    }

    @Override
    public final int hashCode() {
        return 31 * System.identityHashCode(context) + Long.hashCode(handle);
    }

    final LLVMContext context() {
        return context;
    }

    final long handle() {
        context.handle();
        return handle;
    }
}
