package gd.script.justclang.llvm;

/** Native LLVM symbol, layout and constant-expression operations. */
final class SymbolsNative {
    private SymbolsNative() {}

    static native String layoutString(String specification);
    static native long[] layoutTypeSize(String specification, long type, int measure);
    static native long layoutTypeAlign(String specification, long type, boolean preferred);
    static native int layoutPointerWidth(String specification, int addressSpace, int kind);
    static native long[] layoutElementOffset(String specification, long type, int index);
    static native boolean layoutLittleEndian(String specification);

    static native long structByName(long context, String name);
    static native long targetExtType(long context, String name, long[] types, long[] integers);
    static native String targetExtName(long type);
    static native long[] targetExtTypes(long type);
    static native long[] targetExtInts(long type);

    static native int globalAddressSpace(long value);
    static native int globalKind(long value, int property);
    static native void setGlobalKind(long value, int property, int kind);
    static native boolean globalBoolean(long value, int property);
    static native void setGlobalBoolean(long value, int property, boolean enabled);
    static native long globalAlignment(long value);
    static native void setGlobalAlignment(long value, long alignment);
    static native String globalSection(long value);
    static native void setGlobalSection(long value, String section);
    static native long createGlobal(long module, long type, boolean constant, int linkage,
                                    long initializer, String name, int addressSpace);
    static native boolean moduleComdat(long module, String name, boolean create);
    static native long globalModule(long value);
    static native String globalComdat(long value);
    static native void setGlobalComdat(long value, long module, String name);
    static native int comdatSelection(long module, String name);
    static native void setComdatSelection(long module, String name, int kind);
    static native long[] comdatUsers(long module, String name);
    static native long createAlias(long module, long type, int addressSpace, int linkage, String name, long target);
    static native long createIFunc(long module, long type, int addressSpace, int linkage, String name, long resolver);
    static native long aliasee(long symbol);
    static native void setAliasee(long symbol, long target);
    static native long ifuncResolver(long symbol);
    static native void setIFuncResolver(long symbol, long resolver);
    static native long namedValue(long module, String name);
    static native long getOrInsertFunction(long module, String name, long type);
    static native long[] moduleSymbols(long module, boolean ifuncs);
    static native String moduleText(long module, int field);
    static native void setModuleText(long module, int field, String value);
    static native void setModuleFlag(long module, int behavior, String name, long metadata, int integer, boolean replace);
    static native long moduleFlag(long module, String name);
    static native long globalMetadata(long value, String kind);
    static native void setGlobalMetadata(long value, String kind, long metadata);
    static native long constantCast(long value, long type, int operation);
    static native long constantGep(long type, long base, long[] indices, int flags);
}
