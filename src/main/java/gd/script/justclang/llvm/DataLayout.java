package gd.script.justclang.llvm;

/** A snapshot of the LLVM data-layout specification used for ABI queries. */
public final class DataLayout {
    private static final int TYPE_SIZE_IN_BITS = 0;
    private static final int TYPE_STORE_SIZE = 1;
    private static final int TYPE_ALLOC_SIZE = 2;
    private static final int POINTER_SIZE = 0;
    private static final int POINTER_BITS = 1;
    private static final int INDEX_BITS = 2;

    private final String specification;

    DataLayout(String specification) {
        this.specification = SymbolsNative.layoutString(LLVMContext.name(specification));
    }

    /** Parses a data-layout string using the given JustClang LLVM context. */
    public static DataLayout parse(LLVMContext context, String specification) {
        context.handle();
        return new DataLayout(specification);
    }

    public String getStringRepresentation() {
        return specification;
    }

    public boolean isLittleEndian() {
        return SymbolsNative.layoutLittleEndian(specification);
    }

    public TypeSize getTypeSizeInBits(Type type) {
        return TypeSize.fromNative(SymbolsNative.layoutTypeSize(specification, type.handle(), TYPE_SIZE_IN_BITS));
    }

    /** Returns the number of bytes touched when storing this type. */
    public TypeSize getTypeStoreSize(Type type) {
        return TypeSize.fromNative(SymbolsNative.layoutTypeSize(specification, type.handle(), TYPE_STORE_SIZE));
    }

    /** Returns the number of bytes between consecutive objects of this type. */
    public TypeSize getTypeAllocSize(Type type) {
        return TypeSize.fromNative(SymbolsNative.layoutTypeSize(specification, type.handle(), TYPE_ALLOC_SIZE));
    }

    /** Returns the ABI alignment in bytes. */
    public long getABITypeAlign(Type type) {
        return SymbolsNative.layoutTypeAlign(specification, type.handle(), false);
    }

    /** Returns the preferred alignment in bytes. */
    public long getPrefTypeAlign(Type type) {
        return SymbolsNative.layoutTypeAlign(specification, type.handle(), true);
    }

    public int getPointerSize(int addressSpace) {
        return SymbolsNative.layoutPointerWidth(specification, addressSpace, POINTER_SIZE);
    }

    public int getPointerSizeInBits(int addressSpace) {
        return SymbolsNative.layoutPointerWidth(specification, addressSpace, POINTER_BITS);
    }

    public int getIndexSizeInBits(int addressSpace) {
        return SymbolsNative.layoutPointerWidth(specification, addressSpace, INDEX_BITS);
    }

    /** Returns the field offset in bytes. */
    public TypeSize getElementOffset(StructType type, int index) {
        return TypeSize.fromNative(SymbolsNative.layoutElementOffset(specification, type.handle(), index));
    }

    @Override
    public String toString() {
        return specification;
    }
}
