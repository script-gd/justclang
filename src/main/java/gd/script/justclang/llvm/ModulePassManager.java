package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A reusable description of an LLVM module pass pipeline. */
public final class ModulePassManager {
    private final Module boundModule;
    private final int level;
    private final List<String> pipelines = new ArrayList<>();

    /** Creates an empty module pipeline. */
    public ModulePassManager() {
        this(null, PassBuilder.NO_DEFAULT_PIPELINE);
    }

    ModulePassManager(Module boundModule, int level) {
        this.boundModule = boundModule;
        this.level = level;
    }

    /** Appends a pass or subpipeline in LLVM pass pipeline syntax. */
    public ModulePassManager addPass(String pipeline) {
        pipelines.add(PassBuilder.checkPipeline(pipeline));
        return this;
    }

    /** Runs this pipeline in place, using fresh LLVM analysis managers. */
    public void run(Module module) {
        long id = Objects.requireNonNull(module, "module").handle();
        if (boundModule != null && boundModule.handle() != id) {
            throw new IllegalArgumentException("The LLVM pass manager is bound to another module");
        }
        PassNative.runModule(id, level, pipelines.toArray(String[]::new));
    }

    /** Runs this pipeline on the module supplied to the pass builder. */
    public void run() {
        if (boundModule == null) {
            throw new IllegalStateException("An LLVM module is required");
        }
        run(boundModule);
    }
}
