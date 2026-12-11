package gd.script.justclang.llvm;

import java.util.Objects;

public abstract class GlobalValue extends Constant {
    public enum Visibility { DEFAULT, HIDDEN, PROTECTED }
    public enum DLLStorageClass { DEFAULT, IMPORT, EXPORT }
    public enum UnnamedAddr { NONE, LOCAL, GLOBAL }

    private static final int VISIBILITY = 0;
    private static final int DLL_STORAGE_CLASS = 1;
    private static final int UNNAMED_ADDR = 2;
    private static final int DSO_LOCAL = 0;
    private static final Linkage[] LINKAGES = Linkage.values();
    private static final Visibility[] VISIBILITIES = Visibility.values();
    private static final DLLStorageClass[] DLL_STORAGE_CLASSES = DLLStorageClass.values();
    private static final UnnamedAddr[] UNNAMED_ADDRS = UnnamedAddr.values();

    GlobalValue(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Linkage getLinkage() {
        return LINKAGES[CoreNative.valueLinkage(handle())];
    }

    public void setLinkage(Linkage linkage) {
        CoreNative.setLinkage(handle(), Objects.requireNonNull(linkage, "linkage").ordinal());
    }

    public Type getValueType() {
        return Type.wrap(context(), CoreNative.globalValueType(handle()));
    }

    public int getAddressSpace() {
        return SymbolsNative.globalAddressSpace(handle());
    }

    public Visibility getVisibility() {
        return VISIBILITIES[SymbolsNative.globalKind(handle(), VISIBILITY)];
    }

    public void setVisibility(Visibility visibility) {
        SymbolsNative.setGlobalKind(handle(), VISIBILITY, Objects.requireNonNull(visibility, "visibility").ordinal());
    }

    public DLLStorageClass getDLLStorageClass() {
        return DLL_STORAGE_CLASSES[SymbolsNative.globalKind(handle(), DLL_STORAGE_CLASS)];
    }

    public void setDLLStorageClass(DLLStorageClass storage) {
        SymbolsNative.setGlobalKind(handle(), DLL_STORAGE_CLASS, Objects.requireNonNull(storage, "storage").ordinal());
    }

    public UnnamedAddr getUnnamedAddr() {
        return UNNAMED_ADDRS[SymbolsNative.globalKind(handle(), UNNAMED_ADDR)];
    }

    public void setUnnamedAddr(UnnamedAddr kind) {
        SymbolsNative.setGlobalKind(handle(), UNNAMED_ADDR, Objects.requireNonNull(kind, "kind").ordinal());
    }

    public boolean isDSOLocal() {
        return SymbolsNative.globalBoolean(handle(), DSO_LOCAL);
    }

    public void setDSOLocal(boolean enabled) {
        SymbolsNative.setGlobalBoolean(handle(), DSO_LOCAL, enabled);
    }
}
