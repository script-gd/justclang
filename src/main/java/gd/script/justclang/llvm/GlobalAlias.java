package gd.script.justclang.llvm;

import java.util.Objects;

/** An LLVM global alias. */
public final class GlobalAlias extends GlobalValue {
    GlobalAlias(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static GlobalAlias create(Module module, Type valueType, int addressSpace,
                                     Linkage linkage, String name, Constant aliasee) {
        var context = module.context();
        return new GlobalAlias(context, SymbolsNative.createAlias(module.handle(), context.check(valueType),
                addressSpace, Objects.requireNonNull(linkage, "linkage").ordinal(),
                LLVMContext.name(name), context.check(aliasee)));
    }

    public Constant getAliasee() {
        return (Constant) Value.wrap(context(), SymbolsNative.aliasee(handle()));
    }

    public void setAliasee(Constant aliasee) {
        SymbolsNative.setAliasee(handle(), context().check(aliasee));
    }
}
