package gd.script.justclang.llvm;

import java.util.Objects;

/** An immutable LLVM attribute owned by a context. */
public final class Attribute {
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

    public String getKind() {
        context.handle();
        return MetaNative.attributeName(handle);
    }

    @Override
    public String toString() {
        context.handle();
        return MetaNative.attributePrint(handle);
    }

    static void add(Function function, int index, Attribute attr) {
        function.context().requireContext(Objects.requireNonNull(attr, "attribute").context);
        MetaNative.addAttribute(function.handle(), index, attr.handle);
    }

    static Attribute get(Function function, int index, String name) {
        long id = MetaNative.getAttribute(function.handle(), index, LLVMContext.name(name));
        return id == 0 ? null : new Attribute(function.context(), id);
    }

    static void remove(Function function, int index, String name) {
        MetaNative.removeAttribute(function.handle(), index, LLVMContext.name(name));
    }
}
