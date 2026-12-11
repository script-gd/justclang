package gd.script.justclang.llvm;

/** LLVM transformations that duplicate IR objects. */
public final class Cloning {
    private Cloning() {}

    /** Returns a verified module's independent copy in the same context. */
    public static Module cloneModule(Module module) {
        return new Module(module.context(), CfgNative.cloneModule(module.handle()));
    }

    /** Clones a verified function into its module, assigning a unique name if needed. */
    public static Function cloneFunction(Function function, String name) {
        return (Function) Value.wrap(function.context(),
                CfgNative.cloneFunction(function.handle(), LLVMContext.name(name)));
    }

    public static Function cloneFunction(Function function) {
        return cloneFunction(function, function.getName() + ".clone");
    }
}
