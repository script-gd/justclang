package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;

/** Declarations from the embedded LLVM intrinsic registry. */
public final class Intrinsic {
    private Intrinsic() {}

    /** Returns whether the embedded LLVM recognizes this intrinsic name. */
    public static boolean isIntrinsic(String name) {
        return IntrinsicNative.isIntrinsic(LLVMContext.name(name));
    }

    /** Returns whether the intrinsic needs overload types to form a declaration. */
    public static boolean isOverloaded(String name) {
        return IntrinsicNative.isOverloaded(LLVMContext.name(name));
    }

    /** Looks up or creates the declaration for a non-overloaded intrinsic. */
    public static Function getOrInsertDeclaration(Module module, String name) {
        return getOrInsertDeclaration(module, name, List.of());
    }

    /**
     * Looks up or creates an intrinsic declaration. Supply the intrinsic's
     * overload types in the order used by LLVM's intrinsic registry.
     */
    public static Function getOrInsertDeclaration(Module module, String name, List<? extends Type> overloadTypes) {
        var context = Objects.requireNonNull(module, "module").context();
        return (Function) Value.wrap(context, IntrinsicNative.declare(module.handle(), LLVMContext.name(name),
                context.typeHandles(overloadTypes)));
    }

    static void setGC(Function function, String name) {
        IntrinsicNative.setGC(function.handle(), name == null ? null : LLVMContext.name(name));
    }

    static String getGC(Function function) {
        return IntrinsicNative.getGC(function.handle());
    }
}
