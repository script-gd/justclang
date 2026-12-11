package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A reusable description of an LLVM function pass pipeline. */
public final class FunctionPassManager {
    private final Module boundModule;
    private final int level;
    private final List<String> pipelines = new ArrayList<>();

    /** Creates an empty function pipeline. */
    public FunctionPassManager() {
        this(null, PassBuilder.NO_DEFAULT_PIPELINE);
    }

    FunctionPassManager(Module boundModule, int level) {
        this.boundModule = boundModule;
        this.level = level;
    }

    /** Appends a pass or subpipeline in LLVM pass pipeline syntax. */
    public FunctionPassManager addPass(String pipeline) {
        pipelines.add(PassBuilder.checkPipeline(pipeline));
        return this;
    }

    /** Runs this pipeline in place on a function definition. */
    public void run(Function function) {
        long id = Objects.requireNonNull(function, "function").handle();
        PassNative.runFunction(id, boundModule == null ? 0 : boundModule.handle(),
                level, pipelines.toArray(String[]::new));
    }
}
