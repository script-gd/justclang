package gd.script.justclang.llvm;

/** LLVM metadata used as an operand of an instruction or intrinsic. */
public final class MetadataAsValue extends Value {
    MetadataAsValue(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static MetadataAsValue get(LLVMContext context, Metadata metadata) {
        context.requireContext(metadata.getContext());
        return new MetadataAsValue(context, MetaNative.metadataAsValue(context.handle(), metadata.handle()));
    }

    public Metadata getMetadata() {
        return Metadata.wrap(context(), MetaNative.unwrapMetadata(handle()));
    }
}
