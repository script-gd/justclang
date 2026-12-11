package gd.script.justclang.llvm;

final class DebugNative {
    private DebugNative() {}

    static native long openBuilder(long module, long compileUnit);
    static native void finalizeBuilder(long module, long builder);
    static native void closeBuilder(long module, long builder);
    static native void finalizeSubprogram(long module, long builder, long subprogram);
    static native void enableDwarf(long module, long builder, int version);
    static native long createFile(long module, long builder, String filename, String directory);
    static native long createCompileUnit(long module, long builder, int language, long file,
                                         String producer, boolean optimized, String flags,
                                         int runtimeVersion, int emissionKind);
    static native long createBasicType(long module, long builder, String name, long size,
                                       int encoding, int flags);
    static native long createPointerType(long module, long builder, long pointee, long size,
                                         int align, int addressSpace, String name);
    static native long createQualifiedType(long module, long builder, int tag, long base);
    static native long createSubroutineType(long module, long builder, long[] types,
                                            int flags, int callingConvention);
    static native long createMemberType(long module, long builder, long scope, String name,
                                        long file, int line, long size, int align, long offset,
                                        int flags, long type);
    static native long createStructType(long module, long builder, long scope, String name,
                                        long file, int line, long size, int align, int flags,
                                        long derivedFrom, long[] members, String identifier);
    static native long createArrayType(long module, long builder, long size, int align,
                                       long element, long[] dimensions, boolean vector);
    static native long createFunction(long module, long builder, long scope, String name,
                                      String linkageName, long file, int line, long type,
                                      int scopeLine, int flags, int subprogramFlags);
    static native long createLexicalBlock(long module, long builder, long scope, long file,
                                          int line, int column);
    static native long createLocalVariable(long module, long builder, long scope, String name,
                                            int argument, long file, int line, long type,
                                            boolean alwaysPreserve, int flags, int align);
    static native long createExpression(long module, long builder, long[] words);
    static native long createGlobalVariableExpression(long module, long builder, long scope,
                                                       String name, String linkageName, long file,
                                                       int line, long type, boolean local,
                                                       boolean definition, long expression, int align);
    static native void addGlobalDebugInfo(long module, long builder, long global, long expression);
    static native long createLocation(long context, int line, int column, long scope,
                                      long inlinedAt, boolean implicitCode);
    static native int locationLine(long context, long location);
    static native int locationColumn(long context, long location);
    static native long locationScope(long context, long location);
    static native long locationInlinedAt(long context, long location);
    static native boolean locationImplicit(long context, long location);
    static native String filePath(long context, long file, boolean directory);
    static native long getSubprogram(long function);
    static native void setSubprogram(long function, long subprogram);
    static native void setCurrentDebugLocation(long builder, long location);
    static native long getCurrentDebugLocation(long builder);
    static native void insertVariableRecord(long module, long builder, long value, long variable,
                                             long expression, long location, long position, boolean declare);
}
