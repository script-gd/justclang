package gd.script.justclang.llvm;

/** A transformation of a module in LLVM's new pass manager. */
@FunctionalInterface
public interface ModulePass {
    /**
     * Transforms the supplied module and returns the analyses preserved by the transformation.
     * The callback runs synchronously on the thread executing the pipeline. Use the supplied
     * analysis manager only during this call. Leave the module in a state that passes LLVM
     * verification, with its target triple and data layout intact.
     *
     * <p>The module and context must remain open. Finish JustClang work on the calling
     * thread and defer other pipelines, compiler calls and linker calls until this
     * pipeline returns.
     */
    PreservedAnalyses run(Module module, ModuleAnalysisManager analyses);
}
