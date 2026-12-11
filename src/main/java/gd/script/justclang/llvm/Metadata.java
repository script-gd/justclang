package gd.script.justclang.llvm;

/** A borrowed LLVM metadata object associated with a context. */
public class Metadata {
    private final LLVMContext context;
    private final long handle;

    Metadata(LLVMContext context, long handle) {
        this.context = context;
        this.handle = handle;
    }

    public final LLVMContext getContext() {
        return context;
    }

    final long handle() {
        context.handle();
        return handle;
    }

    static Metadata wrap(LLVMContext context, long handle) {
        if (handle == 0) return null;
        int kind = MetaNative.kind(handle);
        return switch (kind) {
            case 1 -> new MDString(context, handle);
            case 2 -> new MDNode(context, handle);
            case 3 -> new ValueAsMetadata(context, handle);
            case 0 -> new Metadata(context, handle);
            default -> DINode.wrapDebug(context, handle, kind);
        };
    }
}
