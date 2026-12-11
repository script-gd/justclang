package gd.script.justclang.llvm;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

public class Constant extends User {
    Constant(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static Constant getNullValue(Type type) {
        return (Constant) Value.wrap(type.context(), CoreNative.constantNull(type.handle()));
    }

    public static Constant getUndef(Type type) {
        return (Constant) Value.wrap(type.context(), CoreNative.undefValue(type.handle()));
    }

    public static Constant getPoison(Type type) {
        return (Constant) Value.wrap(type.context(), CoreNative.poisonValue(type.handle()));
    }

    public static Constant getArray(ArrayType type, List<? extends Constant> values) {
        var context = type.context();
        return (Constant) Value.wrap(context,
                ConstantNative.array(type.handle(), context.valueHandles(values)));
    }

    public static Constant getStruct(StructType type, List<? extends Constant> values) {
        var context = type.context();
        return (Constant) Value.wrap(context,
                ConstantNative.structure(type.handle(), context.valueHandles(values)));
    }

    public static Constant getVector(List<? extends Constant> values) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("A constant vector needs at least one element");
        }
        var context = values.getFirst().context();
        return (Constant) Value.wrap(context, ConstantNative.vector(context.valueHandles(values)));
    }

    public static Constant getSplat(int count, boolean scalable, Constant value) {
        return (Constant) Value.wrap(value.context(), ConstantNative.splat(count, scalable, value.handle()));
    }

    /** Creates an i8 array containing UTF-8 bytes. */
    public static Constant getString(LLVMContext context, String text, boolean addTerminator) {
        return getString(context, Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8),
                addTerminator);
    }

    /** Creates an i8 array containing the supplied bytes, optionally followed by a zero byte. */
    public static Constant getString(LLVMContext context, byte[] bytes, boolean addTerminator) {
        return (Constant) Value.wrap(context, ConstantNative.string(context.handle(),
                Objects.requireNonNull(bytes, "bytes"), addTerminator));
    }

    /** Returns null when there is no constant element at the specified index. */
    public Constant getAggregateElement(int index) {
        return (Constant) Value.wrap(context(), ConstantNative.aggregateElement(handle(), index));
    }

    /** Copies the bytes of an i8 array containing only concrete integer constants. */
    public byte[] getStringBytes() {
        return ConstantNative.stringBytes(handle());
    }
}
