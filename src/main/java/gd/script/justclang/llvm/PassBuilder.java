package gd.script.justclang.llvm;

import java.util.Objects;

/** Builds pipelines for LLVM's new pass manager. */
public final class PassBuilder {
    static final int NO_DEFAULT_PIPELINE = -1;
    private final Module module;

    public PassBuilder() {
        this.module = null;
    }

    private PassBuilder(Module module) {
        this.module = Objects.requireNonNull(module, "module");
    }

    /** Creates a builder whose managers are bound to this module. */
    public static PassBuilder forModule(Module module) {
        return new PassBuilder(module);
    }

    public ModulePassManager buildPerModuleDefaultPipeline(OptimizationLevel level) {
        return new ModulePassManager(module, Objects.requireNonNull(level, "level").nativeCode);
    }

    public FunctionPassManager buildFunctionSimplificationPipeline(OptimizationLevel level) {
        Objects.requireNonNull(level, "level");
        if (level == OptimizationLevel.O0) {
            throw new IllegalArgumentException("The function simplification pipeline requires optimization");
        }
        return new FunctionPassManager(module, level.nativeCode);
    }

    /** Builds a module manager with a pipeline in LLVM pass pipeline syntax. */
    public ModulePassManager parseModulePassPipeline(String pipeline) {
        return new ModulePassManager(module, NO_DEFAULT_PIPELINE).addPass(pipeline);
    }

    /** Builds a function manager with a pipeline in LLVM pass pipeline syntax. */
    public FunctionPassManager parseFunctionPassPipeline(String pipeline) {
        return new FunctionPassManager(module, NO_DEFAULT_PIPELINE).addPass(pipeline);
    }

    static String checkPipeline(String pipeline) {
        Objects.requireNonNull(pipeline, "pipeline");
        if (pipeline.isBlank() || pipeline.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("A nonempty LLVM pass pipeline without NUL characters is required");
        }
        return pipeline;
    }
}
