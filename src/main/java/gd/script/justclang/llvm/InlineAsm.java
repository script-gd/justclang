package gd.script.justclang.llvm;

import java.util.Objects;

/** An LLVM inline assembly callee. */
public final class InlineAsm extends Value {
    public enum Dialect { ATT, INTEL }

    InlineAsm(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static InlineAsm get(FunctionType type, String assembly, String constraints, boolean hasSideEffects) {
        return get(type, assembly, constraints, hasSideEffects, false, Dialect.ATT, false);
    }

    public static InlineAsm get(FunctionType type, String assembly, String constraints, boolean hasSideEffects,
                                boolean alignStack, Dialect dialect, boolean canThrow) {
        var context = Objects.requireNonNull(type, "type").getContext();
        return new InlineAsm(context,
                AbiNative.inlineAsm(type.handle(), LLVMContext.name(assembly), LLVMContext.name(constraints),
                        hasSideEffects, alignStack, Objects.requireNonNull(dialect, "dialect").ordinal(), canThrow));
    }

    public FunctionType getFunctionType() {
        return new FunctionType(context(), AbiNative.inlineAsmType(handle()));
    }

    public String getAsmString() {
        return AbiNative.inlineAsmString(handle());
    }

    public String getConstraintString() {
        return AbiNative.inlineAsmConstraints(handle());
    }

    public boolean hasSideEffects() {
        return (AbiNative.inlineAsmFlags(handle()) & 1) != 0;
    }

    public boolean isAlignStack() {
        return (AbiNative.inlineAsmFlags(handle()) & 2) != 0;
    }

    public Dialect getDialect() {
        return (AbiNative.inlineAsmFlags(handle()) & 4) == 0 ? Dialect.ATT : Dialect.INTEL;
    }

    public boolean canThrow() {
        return (AbiNative.inlineAsmFlags(handle()) & 8) != 0;
    }
}
