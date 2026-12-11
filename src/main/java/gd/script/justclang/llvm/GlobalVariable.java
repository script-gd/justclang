package gd.script.justclang.llvm;

import java.util.Objects;

public final class GlobalVariable extends GlobalObject {
    public enum ThreadLocalMode {
        NOT_THREAD_LOCAL, GENERAL_DYNAMIC, LOCAL_DYNAMIC, INITIAL_EXEC, LOCAL_EXEC
    }

    private static final int THREAD_LOCAL_MODE = 3;
    private static final int EXTERNALLY_INITIALIZED = 1;
    private static final ThreadLocalMode[] TLS_MODELS = ThreadLocalMode.values();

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

    /** Creates a global in the specified address space. A null initializer creates a declaration. */
    public static GlobalVariable create(Module module, Type valueType, boolean constant,
                                        Linkage linkage, Constant initializer, String name, int addressSpace) {
        var context = module.context();
        return new GlobalVariable(context, SymbolsNative.createGlobal(module.handle(), context.check(valueType),
                constant, Objects.requireNonNull(linkage, "linkage").ordinal(),
                initializer == null ? 0 : context.check(initializer), LLVMContext.name(name), addressSpace));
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

    public ThreadLocalMode getThreadLocalMode() {
        return TLS_MODELS[SymbolsNative.globalKind(handle(), THREAD_LOCAL_MODE)];
    }

    public void setThreadLocalMode(ThreadLocalMode model) {
        SymbolsNative.setGlobalKind(handle(), THREAD_LOCAL_MODE, Objects.requireNonNull(model, "model").ordinal());
    }

    public boolean isThreadLocal() {
        return getThreadLocalMode() != ThreadLocalMode.NOT_THREAD_LOCAL;
    }

    public boolean isExternallyInitialized() {
        return SymbolsNative.globalBoolean(handle(), EXTERNALLY_INITIALIZED);
    }

    public void setExternallyInitialized(boolean enabled) {
        SymbolsNative.setGlobalBoolean(handle(), EXTERNALLY_INITIALIZED, enabled);
    }
}
