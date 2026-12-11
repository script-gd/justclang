package gd.script.justclang.llvm;

/** An LLVM metadata string. */
public final class MDString extends Metadata {
    MDString(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static MDString get(LLVMContext context, String value) {
        return new MDString(context, MetaNative.getString(context.handle(), LLVMContext.name(value)));
    }

    public String getString() {
        return MetaNative.stringValue(handle());
    }
}
