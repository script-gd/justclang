package gd.script.justclang.llvm;

import java.util.Objects;

/** An immutable LLVM attribute owned by a context. */
public final class Attribute {
    /** How a function may access an LLVM memory location. */
    public enum MemoryAccess { NONE, READ, WRITE, READ_WRITE }

    static final int FUNCTION_INDEX = -1;
    static final int RETURN_INDEX = 0;

    private final LLVMContext context;
    private final long handle;

    private Attribute(LLVMContext context, long handle) {
        this.context = context;
        this.handle = handle;
    }

    /** Creates an enum attribute such as `noinline` or `nonnull`. */
    public static Attribute get(LLVMContext context, String name) {
        return new Attribute(context, MetaNative.enumAttribute(context.handle(), LLVMContext.name(name)));
    }

    /** Creates a string attribute with the specified key and value. */
    public static Attribute get(LLVMContext context, String name, String value) {
        return new Attribute(context, MetaNative.stringAttribute(context.handle(), LLVMContext.name(name),
                LLVMContext.name(value)));
    }

    /** Creates a type attribute such as `byval` or `sret`. */
    public static Attribute get(LLVMContext context, String name, Type type) {
        return new Attribute(context, MetaNative.typeAttribute(context.handle(), LLVMContext.name(name),
                context.check(type)));
    }

    /** Creates an integer attribute such as `align` or `dereferenceable`. */
    public static Attribute get(LLVMContext context, String name, long value) {
        return new Attribute(context, MetaNative.intAttribute(context.handle(), LLVMContext.name(name), value));
    }

    /** Creates a `memory(...)` attribute with the same effect on all locations. */
    public static Attribute getWithMemoryEffects(LLVMContext context, MemoryAccess access) {
        return getWithMemoryEffects(context, access, access, access);
    }

    /**
     * Creates a memory attribute for argument, inaccessible, and all remaining memory.
     * {@code other} also covers errno and target-specific memory in LLVM 22.
     */
    public static Attribute getWithMemoryEffects(LLVMContext context, MemoryAccess arguments,
                                                 MemoryAccess inaccessible, MemoryAccess other) {
        return new Attribute(context, MetaNative.memoryAttribute(context.handle(),
                Objects.requireNonNull(arguments, "arguments").ordinal(),
                Objects.requireNonNull(inaccessible, "inaccessible").ordinal(),
                Objects.requireNonNull(other, "other").ordinal()));
    }

    /** Creates an LLVM `range` with an inclusive lower and exclusive upper bound. */
    public static Attribute getWithRange(ConstantInt lower, ConstantInt upper) {
        var context = Objects.requireNonNull(lower, "lower").getContext();
        return new Attribute(context, MetaNative.rangeAttribute(lower.handle(), context.check(upper)));
    }

    /** Creates an `allocsize` attribute with a single size parameter. */
    public static Attribute getWithAllocSizeArgs(LLVMContext context, int elementSizeParameter) {
        return new Attribute(context, MetaNative.allocSizeAttribute(context.handle(), elementSizeParameter, -1));
    }

    /** Creates an `allocsize` attribute with size and count parameters. */
    public static Attribute getWithAllocSizeArgs(LLVMContext context, int elementSizeParameter, int elementCountParameter) {
        if (elementCountParameter < 0) {
            throw new IndexOutOfBoundsException(elementCountParameter);
        }
        return new Attribute(context, MetaNative.allocSizeAttribute(context.handle(), elementSizeParameter,
                elementCountParameter));
    }

    /** Creates a `vscale_range` attribute. Zero for maximum denotes an unbounded maximum. */
    public static Attribute getWithVScaleRangeArgs(LLVMContext context, int minimum, int maximum) {
        return new Attribute(context, MetaNative.vscaleRangeAttribute(context.handle(), minimum, maximum));
    }

    public String getKind() {
        context.handle();
        return MetaNative.attributeName(handle);
    }

    /** Returns the bits of an integer-valued attribute. */
    public long getValueAsInt() {
        context.handle();
        return MetaNative.attributeIntValue(handle);
    }

    public String getValueAsString() {
        context.handle();
        return MetaNative.attributeStringValue(handle);
    }

    public Type getValueAsType() {
        context.handle();
        return Type.wrap(context, MetaNative.attributeTypeValue(handle));
    }

    @Override
    public String toString() {
        context.handle();
        return MetaNative.attributePrint(handle);
    }

    static void add(Value owner, int index, Attribute attr) {
        owner.context().requireContext(Objects.requireNonNull(attr, "attribute").context);
        MetaNative.addAttribute(owner.handle(), index, attr.handle);
    }

    static Attribute get(Value owner, int index, String name) {
        long id = MetaNative.getAttribute(owner.handle(), index, LLVMContext.name(name));
        return id == 0 ? null : new Attribute(owner.context(), id);
    }

    static void remove(Value owner, int index, String name) {
        MetaNative.removeAttribute(owner.handle(), index, LLVMContext.name(name));
    }

    static int parameterIndex(int parameter) {
        if (parameter < 0 || parameter == Integer.MAX_VALUE) {
            throw new IndexOutOfBoundsException(parameter);
        }
        return parameter + 1;
    }
}
