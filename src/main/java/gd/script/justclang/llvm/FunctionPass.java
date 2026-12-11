package gd.script.justclang.llvm;

/** A transformation of a function definition in LLVM's new pass manager. */
@FunctionalInterface
public interface FunctionPass {
    /**
     * Transforms the supplied function and returns the analyses preserved by the transformation.
     * The callback runs synchronously on the thread executing the pipeline. Use the supplied
     * analysis manager only during this call. Limit IR changes to the supplied function and
     * leave it in a state that passes LLVM verification.
     *
     * <p>The module and context must remain open. Finish JustClang work on the calling
     * thread and defer other pipelines, compiler calls and linker calls until this
     * pipeline returns.
     */
    PreservedAnalyses run(Function function, FunctionAnalysisManager analyses);
}
