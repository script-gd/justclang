package gd.script.justclang.llvm;

import java.util.Objects;

/** A type belonging to an LLVM context. LLVM uniques types within a context. */
public class Type {
    public enum Kind {
        VOID, HALF, BFLOAT, FLOAT, DOUBLE, X86_FP80, FP128, PPC_FP128,
        LABEL, METADATA, TOKEN, INTEGER, POINTER, FUNCTION, STRUCT, ARRAY,
        FIXED_VECTOR, SCALABLE_VECTOR, OTHER, TARGET_EXT
    }

    private static final Kind[] KINDS = Kind.values();
    private final LLVMContext context;
    private final long handle;

    Type(LLVMContext context, long handle) {
        this.context = context;
        this.handle = handle;
    }

    static Type wrap(LLVMContext context, long handle) {
        if (handle == 0) {
            return null;
        }
        return switch (kind(handle)) {
            case INTEGER -> new IntegerType(context, handle);
            case POINTER -> new PointerType(context, handle);
            case FUNCTION -> new FunctionType(context, handle);
            case STRUCT -> new StructType(context, handle);
            case ARRAY -> new ArrayType(context, handle);
            case FIXED_VECTOR, SCALABLE_VECTOR -> new VectorType(context, handle);
            case TARGET_EXT -> new TargetExtType(context, handle);
            default -> new Type(context, handle);
        };
    }

    public static Type getVoidTy(LLVMContext context) { return primitive(context, Kind.VOID); }
    public static Type getHalfTy(LLVMContext context) { return primitive(context, Kind.HALF); }
    public static Type getBFloatTy(LLVMContext context) { return primitive(context, Kind.BFLOAT); }
    public static Type getFloatTy(LLVMContext context) { return primitive(context, Kind.FLOAT); }
    public static Type getDoubleTy(LLVMContext context) { return primitive(context, Kind.DOUBLE); }
    public static Type getX86FP80Ty(LLVMContext context) { return primitive(context, Kind.X86_FP80); }
    public static Type getFP128Ty(LLVMContext context) { return primitive(context, Kind.FP128); }
    public static Type getPPCFP128Ty(LLVMContext context) { return primitive(context, Kind.PPC_FP128); }
    public static Type getLabelTy(LLVMContext context) { return primitive(context, Kind.LABEL); }
    public static Type getMetadataTy(LLVMContext context) { return primitive(context, Kind.METADATA); }
    public static Type getTokenTy(LLVMContext context) { return primitive(context, Kind.TOKEN); }
    public static IntegerType getInt1Ty(LLVMContext context) { return IntegerType.get(context, 1); }
    public static IntegerType getInt8Ty(LLVMContext context) { return IntegerType.get(context, 8); }
    public static IntegerType getInt16Ty(LLVMContext context) { return IntegerType.get(context, 16); }
    public static IntegerType getInt32Ty(LLVMContext context) { return IntegerType.get(context, 32); }
    public static IntegerType getInt64Ty(LLVMContext context) { return IntegerType.get(context, 64); }
    public static IntegerType getInt128Ty(LLVMContext context) { return IntegerType.get(context, 128); }

    public LLVMContext getContext() {
        return context;
    }

    public Kind getKind() {
        return kind(handle());
    }

    public boolean isVoidTy() { return getKind() == Kind.VOID; }
    public boolean isIntegerTy() { return this instanceof IntegerType; }
    public boolean isPointerTy() { return this instanceof PointerType; }

    @Override
    public final String toString() {
        return CoreNative.typePrint(handle());
    }

    @Override
    public final boolean equals(Object other) {
        return other instanceof Type type && context == type.context && handle == type.handle;
    }

    @Override
    public final int hashCode() {
        return 31 * System.identityHashCode(context) + Long.hashCode(handle);
    }

    final LLVMContext context() {
        return context;
    }

    final long handle() {
        context.handle();
        return handle;
    }

    private static Type primitive(LLVMContext context, Kind kind) {
        Objects.requireNonNull(context, "context");
        return new Type(context, CoreNative.primitiveType(context.handle(), kind.ordinal()));
    }

    private static Kind kind(long handle) {
        return KINDS[CoreNative.typeKind(handle)];
    }
}
