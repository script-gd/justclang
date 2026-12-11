package gd.script.justclang.llvm;

import java.util.Objects;

public final class GlobalVariable extends GlobalObject {
    GlobalVariable(LLVMContext context, long handle) {
        super(context, handle);
    }

    /** A null initializer creates a declaration. */
    public static GlobalVariable create(Module module, Type valueType, boolean constant,
                                        Linkage linkage, Constant initializer, String name) {
        var context = module.context();
        return new GlobalVariable(context, CoreNative.globalCreate(module.handle(), context.check(valueType),
                constant, Objects.requireNonNull(linkage, "linkage").ordinal(),
                initializer == null ? 0 : context.check(initializer), LLVMContext.name(name)));
    }

    public Type getValueType() {
        return Type.wrap(context(), CoreNative.globalValueType(handle()));
    }

    public Constant getInitializer() {
        return (Constant) Value.wrap(context(), CoreNative.globalInitializer(handle()));
    }

    public void setInitializer(Constant initializer) {
        CoreNative.setGlobalInitializer(handle(), initializer == null ? 0 : context().check(initializer));
    }

    public boolean isConstant() {
        return CoreNative.globalIsConstant(handle());
    }

    public void setConstant(boolean constant) {
        CoreNative.setGlobalConstant(handle(), constant);
    }
}
