package gd.script.justclang.llvm;

import java.util.Arrays;
import java.util.List;

public final class FunctionType extends Type {
    FunctionType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static FunctionType get(Type result, List<? extends Type> parameters, boolean varArg) {
        var context = result.context();
        return new FunctionType(context,
                CoreNative.functionType(result.handle(), context.typeHandles(parameters), varArg));
    }

    public static FunctionType get(Type result, boolean varArg) {
        return get(result, List.of(), varArg);
    }

    public Type getReturnType() {
        return Type.wrap(context(), CoreNative.typeParts(handle())[0]);
    }

    public List<Type> params() {
        long[] types = CoreNative.typeParts(handle());
        return context().types(Arrays.copyOfRange(types, 1, types.length));
    }

    public boolean isVarArg() {
        return CoreNative.typeFlag(handle());
    }
}
