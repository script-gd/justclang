package gd.script.justclang.llvm;

import java.util.List;

/** A constant expression that can be built without an instruction insertion point. */
public final class ConstantExpr extends Constant {
    ConstantExpr(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static Constant getBitCast(Constant value, Type type) {
        return cast(value, type, 0);
    }

    public static Constant getPtrToInt(Constant value, Type type) {
        return cast(value, type, 1);
    }

    public static Constant getIntToPtr(Constant value, Type type) {
        return cast(value, type, 2);
    }

    public static Constant getAddrSpaceCast(Constant value, Type type) {
        return cast(value, type, 3);
    }

    public static Constant getTrunc(Constant value, Type type) {
        return cast(value, type, 4);
    }

    public static Constant getGetElementPtr(Type sourceElement, Constant base, List<? extends Constant> indices) {
        return getGetElementPtr(sourceElement, base, indices, false);
    }

    public static Constant getGetElementPtr(Type sourceElement, Constant base, List<? extends Constant> indices,
                                            boolean inBounds) {
        return getGetElementPtr(sourceElement, base, indices, inBounds, false, false);
    }

    public static Constant getGetElementPtr(Type sourceElement, Constant base, List<? extends Constant> indices,
                                            boolean inBounds, boolean noUnsignedSignedWrap, boolean noUnsignedWrap) {
        var context = sourceElement.context();
        int flags = (inBounds ? 1 : 0) | (noUnsignedSignedWrap ? 2 : 0) | (noUnsignedWrap ? 4 : 0);
        return (Constant) Value.wrap(context, SymbolsNative.constantGep(
                sourceElement.handle(), context.check(base), context.valueHandles(indices), flags));
    }

    private static Constant cast(Constant value, Type type, int operation) {
        var context = value.context();
        return (Constant) Value.wrap(context,
                SymbolsNative.constantCast(value.handle(), context.check(type), operation));
    }
}
