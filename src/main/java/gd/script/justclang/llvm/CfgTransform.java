package gd.script.justclang.llvm;

import java.util.Objects;

/**
 * LLVM control-flow transforms for a verified function definition.
 * Invalidate cached CFG analyses with {@link FunctionAnalysisManager#invalidate()}
 * before querying them again after a transform.
 */
public final class CfgTransform {
    private CfgTransform() {}

    /**
     * Inserts a block on the unique edge from a branch or switch to a
     * non-exception destination. LLVM maintains the affected PHI nodes.
     */
    public static BasicBlock splitEdge(BasicBlock from, BasicBlock to, String name) {
        var context = Objects.requireNonNull(from, "from").context();
        return (BasicBlock) Value.wrap(context,
                CfgTransformNative.splitEdge(from.handle(), context.check(to), LLVMContext.name(name)));
    }

    /**
     * Splits one indexed edge of a branch or switch to a non-exception
     * destination. Returns null if the specified edge is not critical.
     */
    public static BasicBlock splitCriticalEdge(Instruction terminator, int successorIndex, String name) {
        var context = Objects.requireNonNull(terminator, "terminator").context();
        return (BasicBlock) Value.wrap(context,
                CfgTransformNative.splitCriticalEdge(terminator.handle(), successorIndex, LLVMContext.name(name)));
    }

    /**
     * Merges this block into its unique predecessor when LLVM can do so,
     * maintaining successor PHI nodes. A successful merge erases the block.
     */
    public static boolean mergeBlockIntoPredecessor(BasicBlock block) {
        return CfgTransformNative.mergeBlockIntoPredecessor(Objects.requireNonNull(block, "block").handle());
    }

    /**
     * Removes unreachable blocks and folds branches with known destinations
     * as LLVM discovers them. Returns whether the function changed.
     */
    public static boolean removeUnreachableBlocks(Function function) {
        return CfgTransformNative.removeUnreachableBlocks(Objects.requireNonNull(function, "function").handle());
    }
}
