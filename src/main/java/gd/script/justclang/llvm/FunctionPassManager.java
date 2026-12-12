package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A reusable description of an LLVM function pass pipeline. */
public final class FunctionPassManager {
    private final Module boundModule;
    private final List<Object> passes = new ArrayList<>();

    /** Creates an empty function pipeline. */
    public FunctionPassManager() {
        this(null);
    }

    FunctionPassManager(Module boundModule) {
        this.boundModule = boundModule;
    }

    /** Appends LLVM's function simplification pipeline. It requires a level other than O0. */
    public FunctionPassManager addSimplificationPipeline(OptimizationLevel level) {
        Objects.requireNonNull(level, "level");
        if (level == OptimizationLevel.O0) {
            throw new IllegalArgumentException("The function simplification pipeline requires optimization");
        }
        passes.add(level);
        return this;
    }

    /** Appends a pass or subpipeline in LLVM pass pipeline syntax. */
    public FunctionPassManager addPass(String pipeline) {
        passes.add(PassBuilder.checkPipeline(pipeline));
        return this;
    }

    /** Appends a Java transformation to the LLVM function pipeline. */
    public FunctionPassManager addPass(FunctionPass pass) {
        passes.add(Objects.requireNonNull(pass, "pass"));
        return this;
    }

    /**
     * Runs this pipeline in place on a function definition. A callback failure stops
     * the pipeline and propagates to the caller. Earlier IR edits remain in place.
     */
    public void run(Function function) {
        long id = Objects.requireNonNull(function, "function").handle();
        PassNative.runFunction(id, boundModule == null ? 0 : boundModule.handle(),
                pipeline(function.context(), List.copyOf(passes)));
    }

    java.util.function.Function<Module, Object> snapshotAdaptor() {
        List<Object> snapshot = List.copyOf(passes);
        Module bound = boundModule;
        return module -> {
            if (bound != null && bound.handle() != module.handle()) {
                throw new IllegalArgumentException("The LLVM function pass manager is bound to another module");
            }
            return pipeline(module.context(), snapshot);
        };
    }

    private static PassNative.Pipeline pipeline(LLVMContext context, List<Object> snapshot) {
        Object[] steps = snapshot.stream().map(step -> step instanceof FunctionPass pass
                ? callback(context, pass)
                : step).toArray();
        return new PassNative.Pipeline(steps);
    }

    private static PassNative.Callback callback(LLVMContext context, FunctionPass pass) {
        return (unit, scope) -> {
            var function = new Function(context, unit);
            var analyses = new FunctionAnalysisManager(function, scope);
            return Objects.requireNonNull(pass.run(function, analyses), "pass result").nativeCode();
        };
    }
}
