package gd.script.justclang.llvm;

/** A metadata operand containing an LLVM value. */
public final class ValueAsMetadata extends Metadata {
    ValueAsMetadata(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static ValueAsMetadata get(Value value) {
        return new ValueAsMetadata(value.context(), MetaNative.wrapValue(value.handle()));
    }

    public Value getValue() {
        return Value.wrap(getContext(), MetaNative.unwrapValue(handle()));
    }
}
