package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Dominance queries over a function's current control-flow graph. */
public final class DominatorTree {
    private final Function function;
    private final FunctionAnalysisManager analyses;

    /** Uses a fresh dominance result for each query. */
    public DominatorTree(Function function) {
        this(function, null);
    }

    DominatorTree(Function function, FunctionAnalysisManager analyses) {
        this.function = Objects.requireNonNull(function, "function");
        this.analyses = analyses;
    }

    public boolean dominates(BasicBlock first, BasicBlock second) {
        return AnalysisNative.dominatesBlock(token(), function.handle(), false, id(first), id(second));
    }

    /** Tests whether the definition is available at all operand positions of the user. */
    public boolean dominates(Value definition, Instruction user) {
        return AnalysisNative.dominatesValue(token(), function.handle(), id(definition), id(user));
    }

    /** Tests a specific instruction use, including the incoming edge of a PHI operand. */
    public boolean dominates(Value definition, Use use) {
        function.context().requireContext(Objects.requireNonNull(use, "use").context());
        return AnalysisNative.dominatesUse(token(), function.handle(), id(definition), use.expectedHandle(),
                use.getUser().handle(), use.getOperandNo());
    }

    public boolean isReachableFromEntry(BasicBlock block) {
        return AnalysisNative.reachableFromEntry(token(), function.handle(), id(block));
    }

    public Optional<BasicBlock> getImmediateDominator(BasicBlock block) {
        return wrap(AnalysisNative.immediateDominator(token(), function.handle(), false, id(block)));
    }

    /** Returns an immutable snapshot of the block's children in the dominator tree. */
    public List<BasicBlock> getChildren(BasicBlock block) {
        return function.context().values(AnalysisNative.domTreeChildren(token(), function.handle(), false,
                id(block)), BasicBlock.class);
    }

    /** Returns empty if either block has no node in the dominator tree. */
    public Optional<BasicBlock> findNearestCommonDominator(BasicBlock first, BasicBlock second) {
        return wrap(AnalysisNative.commonDominator(token(), function.handle(), false, id(first), id(second)));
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
