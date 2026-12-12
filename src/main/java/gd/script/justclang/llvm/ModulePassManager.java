package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** A reusable description of an LLVM module pass pipeline. */
public final class ModulePassManager {
    private final Module boundModule;
    private final List<Function<Module, Object>> passes = new ArrayList<>();

    /** Creates an empty module pipeline. */
    public ModulePassManager() {
        this(null);
    }

    ModulePassManager(Module boundModule) {
        this.boundModule = boundModule;
    }

    /** Appends LLVM's default module pipeline here, after any previously added passes. */
    public ModulePassManager addDefaultPipeline(OptimizationLevel level) {
        Objects.requireNonNull(level, "level");
        passes.add(module -> level);
        return this;
    }

    /** Appends a pass or subpipeline in LLVM pass pipeline syntax. */
    public ModulePassManager addPass(String pipeline) {
        String step = PassBuilder.checkPipeline(pipeline);
        passes.add(module -> step);
        return this;
    }

    /** Appends a Java transformation to the LLVM module pipeline. */
    public ModulePassManager addPass(ModulePass pass) {
        Objects.requireNonNull(pass, "pass");
        passes.add(module -> {
            PassNative.Callback callback = (unit, scope) ->
                    Objects.requireNonNull(pass.run(module, new ModuleAnalysisManager(module, scope)),
                            "pass result").nativeCode();
            return callback;
        });
        return this;
    }

    /**
     * Appends an LLVM module-to-function adaptor for a snapshot of the function pipeline.
     * The adaptor visits each definition in the module when this stage runs.
     */
    public ModulePassManager addPass(FunctionPassManager manager) {
        passes.add(Objects.requireNonNull(manager, "manager").snapshotAdaptor());
        return this;
    }

    /** Runs one Java function pass on each definition present at this point in the pipeline. */
    public ModulePassManager addFunctionPass(FunctionPass pass) {
        return addPass(new FunctionPassManager().addPass(pass));
    }

    /**
     * Runs this pipeline in place, using fresh LLVM analysis managers. A callback failure
     * stops the pipeline and propagates to the caller. Earlier IR edits remain in place.
     */
    public void run(Module module) {
        long id = Objects.requireNonNull(module, "module").handle();
        if (boundModule != null && boundModule.handle() != id) {
            throw new IllegalArgumentException("The LLVM pass manager is bound to another module");
        }
        Object[] steps = List.copyOf(passes).stream().map(pass -> pass.apply(module)).toArray();
        PassNative.runModule(id, new PassNative.Pipeline(steps));
    }

    /** Runs this pipeline on its bound module. */
    public void run() {
        if (boundModule == null) {
            throw new IllegalStateException("An LLVM module is required");
        }
        run(boundModule);
    }
}
