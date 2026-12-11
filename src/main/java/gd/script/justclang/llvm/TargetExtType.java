package gd.script.justclang.llvm;

import java.util.List;

/** A target extension type with type and unsigned integer parameters. */
public final class TargetExtType extends Type {
    TargetExtType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static TargetExtType get(LLVMContext context, String name, List<? extends Type> types,
                                    long... integerParameters) {
        return new TargetExtType(context, SymbolsNative.targetExtType(context.handle(), LLVMContext.name(name),
                context.typeHandles(types), integerParameters));
    }

    public String getName() {
        return SymbolsNative.targetExtName(handle());
    }

    public List<Type> typeParameters() {
        return context().types(SymbolsNative.targetExtTypes(handle()));
    }

    public long[] integerParameters() {
        return SymbolsNative.targetExtInts(handle());
    }
}
