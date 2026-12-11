package gd.script.justclang.llvm;

import java.util.Objects;

/** LLVM analyses accessible while a Java module pass callback is running. */
public final class ModuleAnalysisManager {
    private final Module module;
    private final long scope;
    private final Thread thread = Thread.currentThread();

    ModuleAnalysisManager(Module module, long scope) {
        this.module = module;
        this.scope = scope;
    }

    /** Binds function analysis queries to a definition in the current module. */
    public FunctionAnalysisManager getFunctionAnalysisManager(Function function) {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("LLVM function analyses belong to the active pass thread");
        }
        module.context().requireContext(Objects.requireNonNull(function, "function").context());
        AnalysisNative.requireFunction(scope, function.handle());
        return new FunctionAnalysisManager(function, scope);
    }
}
