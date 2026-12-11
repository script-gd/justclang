package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Post-dominance queries over a function's control-flow graph. */
public final class PostDominatorTree {
    private final Function function;
    private final FunctionAnalysisManager analyses;

    /** Uses a fresh post-dominance result for each query. */
    public PostDominatorTree(Function function) {
        this(function, null);
    }

    PostDominatorTree(Function function, FunctionAnalysisManager analyses) {
        this.function = Objects.requireNonNull(function, "function");
        this.analyses = analyses;
    }

    public boolean dominates(BasicBlock first, BasicBlock second) {
        return AnalysisNative.dominatesBlock(token(), function.handle(), true, id(first), id(second));
    }

    public boolean dominates(Instruction first, Instruction second) {
        return AnalysisNative.postDominatesInstruction(token(), function.handle(), id(first), id(second));
    }

    /** Returns empty when the immediate post-dominator is the virtual exit. */
    public Optional<BasicBlock> getImmediatePostDominator(BasicBlock block) {
        return wrap(AnalysisNative.immediateDominator(token(), function.handle(), true, id(block)));
    }

    public List<BasicBlock> getChildren(BasicBlock block) {
        return function.context().values(AnalysisNative.domTreeChildren(token(), function.handle(), true,
                id(block)), BasicBlock.class);
    }

    /** Returns empty when the nearest common post-dominator is the virtual exit. */
    public Optional<BasicBlock> findNearestCommonPostDominator(BasicBlock first, BasicBlock second) {
        return wrap(AnalysisNative.commonDominator(token(), function.handle(), true, id(first), id(second)));
    }

    private Optional<BasicBlock> wrap(long id) {
        return Optional.ofNullable((BasicBlock) Value.wrap(function.context(), id));
    }

    private long id(Value value) {
        return function.context().check(value);
    }

    private long token() {
        return analyses == null ? 0 : analyses.token();
    }
}
