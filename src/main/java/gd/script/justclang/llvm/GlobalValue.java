package gd.script.justclang.llvm;

import java.util.Objects;

public abstract class GlobalValue extends Constant {
    private static final Linkage[] LINKAGES = Linkage.values();

    GlobalValue(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Linkage getLinkage() {
        return LINKAGES[CoreNative.valueLinkage(handle())];
    }

    public void setLinkage(Linkage linkage) {
        CoreNative.setLinkage(handle(), Objects.requireNonNull(linkage, "linkage").ordinal());
    }
}
