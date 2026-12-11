package gd.script.justclang.llvm;

import java.util.Objects;

/** An LLVM indirect function with a load-time resolver. */
public final class GlobalIFunc extends GlobalObject {
    GlobalIFunc(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static GlobalIFunc create(Module module, FunctionType type, int addressSpace,
                                     Linkage linkage, String name, Constant resolver) {
        var context = module.context();
        return new GlobalIFunc(context, SymbolsNative.createIFunc(module.handle(), context.check(type),
                addressSpace, Objects.requireNonNull(linkage, "linkage").ordinal(),
                LLVMContext.name(name), context.check(resolver)));
    }

    public Constant getResolver() {
        return (Constant) Value.wrap(context(), SymbolsNative.ifuncResolver(handle()));
    }

    public void setResolver(Constant resolver) {
        SymbolsNative.setIFuncResolver(handle(), context().check(resolver));
    }
}
