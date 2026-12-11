package gd.script.justclang.llvm;

public final class ConstantFP extends Constant {
    ConstantFP(LLVMContext context, long handle) {
        super(context, handle);
    }

    /** Parses a decimal or hexadecimal number using the semantics of the given LLVM type. */
    public static ConstantFP get(Type type, String value) {
        return new ConstantFP(type.context(),
                CoreNative.constantFP(type.handle(), LLVMContext.name(value)));
    }
}
