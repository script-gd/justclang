package gd.script.justclang.llvm;

final class MetaNative {
    private MetaNative() {}

    static native int kind(long metadata);
    static native long getString(long context, String text);
    static native String stringValue(long metadata);
    static native long getNode(long context, long[] operands, boolean distinct);
    static native long[] nodeOperands(long metadata);
    static native long wrapValue(long value);
    static native long unwrapValue(long metadata);
    static native long metadataAsValue(long context, long metadata);
    static native long unwrapMetadata(long value);
    static native long getAttachment(long instruction, String kind);
    static native void setAttachment(long instruction, String kind, long node);

    static native boolean namedLookup(long module, String name, boolean create);
    static native void namedAddOperand(long module, String name, long node);
    static native long[] namedOperands(long module, String name);

    static native long enumAttribute(long context, String name);
    static native long stringAttribute(long context, String name, String value);
    static native long typeAttribute(long context, String name, long type);
    static native long intAttribute(long context, String name, long value);
    static native long memoryAttribute(long context, int arguments, int inaccessible, int other);
    static native long rangeAttribute(long lower, long upper);
    static native long allocSizeAttribute(long context, int elementSizeParameter, int elementCountParameter);
    static native long vscaleRangeAttribute(long context, int minimum, int maximum);
    static native String attributeName(long attribute);
    static native String attributePrint(long attribute);
    static native long attributeIntValue(long attribute);
    static native String attributeStringValue(long attribute);
    static native long attributeTypeValue(long attribute);
    static native void addAttribute(long function, int index, long attribute);
    static native long getAttribute(long function, int index, String name);
    static native void removeAttribute(long function, int index, String name);
}
