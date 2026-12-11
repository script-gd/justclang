package gd.script.justclang.llvm;

/** Typed JNI declarations registered by the native IR bridge. */
final class CoreNative {
    private CoreNative() {}

    static native long contextCreate();
    static native void contextDispose(long context);

    static native long moduleCreate(long context, String name);
    static native void moduleDispose(long module);
    static native String moduleName(long module);
    static native long[] moduleFunctions(long module);
    static native long[] moduleGlobals(long module);
    static native long moduleFunction(long module, String name);
    static native long moduleGlobal(long module, String name);

    static native int typeKind(long type);
    static native String typePrint(long type);
    static native long primitiveType(long context, int kind);
    static native long intType(long context, int width);
    static native long pointerType(long context, int addressSpace);
    static native long functionType(long result, long[] parameters, boolean varArg);
    static native long structType(long context, long[] elements, boolean packed);
    static native long namedStruct(long context, String name);
    static native void setStructBody(long type, long[] elements, boolean packed);
    static native long arrayType(long element, long count);
    static native long vectorType(long element, int count, boolean scalable);
    static native long typeSize(long type);
    static native long typeElement(long type);
    static native long[] typeParts(long type);
    static native boolean typeFlag(long type);
    static native String structName(long type);
    static native boolean structOpaque(long type);

    static native int valueKind(long value);
    static native long valueType(long value);
    static native String valueName(long value);
    static native void setValueName(long value, String name);
    static native String valuePrint(long value);
    static native long[] valueUsers(long value);
    static native void replaceAllUsesWith(long value, long replacement);
    static native long[] userOperands(long user);
    static native long userOperand(long user, int index);
    static native int userNumOperands(long user);
    static native void setOperand(long user, int index, long value);

    static native long functionCreate(long module, long type, int linkage, String name);
    static native long functionTypeOf(long function);
    static native long[] functionArguments(long function);
    static native long functionArgument(long function, int index);
    static native long[] functionBlocks(long function);
    static native boolean functionDeclaration(long function);
    static native int valueLinkage(long value);
    static native void setLinkage(long value, int linkage);

    static native long blockCreate(long context, String name, long parent, long before);
    static native long blockParent(long block);
    static native void blockInsertInto(long block, long parent, long before);
    static native long[] blockInstructions(long block);
    static native long blockTerminator(long block);
    static native void blockErase(long block);
    static native long instructionParent(long instruction);
    static native String instructionOpcode(long instruction);
    static native void instructionErase(long instruction);
    static native void instructionRemove(long instruction);

    static native long constantInt(long type, String value);
    static native long constantFP(long type, String value);
    static native long constantNull(long type);
    static native long undefValue(long type);
    static native long poisonValue(long type);
    static native String constantIntValue(long constant, boolean signed);

    static native long globalCreate(long module, long type, boolean constant, int linkage,
                                    long initializer, String name);
    static native long globalValueType(long global);
    static native long globalInitializer(long global);
    static native void setGlobalInitializer(long global, long initializer);
    static native boolean globalIsConstant(long global);
    static native void setGlobalConstant(long global, boolean constant);
}
