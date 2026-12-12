package gd.script.justclang.llvm;

/** A named global value with storage in an LLVM module. */
public abstract class GlobalObject extends GlobalValue {
    GlobalObject(LLVMContext context, long handle) {
        super(context, handle);
    }

    /** Returns the explicit byte alignment of a function or variable, or zero when unspecified. */
    public long getAlignment() {
        return SymbolsNative.globalAlignment(handle());
    }

    /** Sets the explicit byte alignment of a function or variable. Zero clears it. */
    public void setAlignment(long alignment) {
        SymbolsNative.setGlobalAlignment(handle(), alignment);
    }

    public String getSection() {
        return SymbolsNative.globalSection(handle());
    }

    public void setSection(String section) {
        SymbolsNative.setGlobalSection(handle(), LLVMContext.name(section));
    }

    /** Returns the assigned COMDAT, or null. */
    public Comdat getComdat() {
        var name = SymbolsNative.globalComdat(handle());
        return name == null ? null : new Comdat(context(), SymbolsNative.globalModule(handle()), name);
    }

    public void setComdat(Comdat comdat) {
        SymbolsNative.setGlobalComdat(handle(), comdat == null ? 0 : comdat.moduleHandle(),
                comdat == null ? null : comdat.getName());
    }

    public MDNode getMetadata(String kind) {
        return (MDNode) Metadata.wrap(context(), SymbolsNative.globalMetadata(handle(), LLVMContext.name(kind)));
    }

    public void setMetadata(String kind, MDNode node) {
        if (node != null) context().requireContext(node.getContext());
        SymbolsNative.setGlobalMetadata(handle(), LLVMContext.name(kind), node == null ? 0 : node.handle());
    }
}
