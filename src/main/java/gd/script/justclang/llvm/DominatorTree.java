package gd.script.justclang.llvm;

import java.util.Objects;
import java.util.Optional;

/** Dominance queries over a function's current control-flow graph. */
public final class DominatorTree {
    private final Function function;

    public DominatorTree(Function function) {
        this.function = Objects.requireNonNull(function, "function");
    }

    public boolean dominates(BasicBlock first, BasicBlock second) {
        return PassNative.dominates(function.handle(), first.handle(), second.handle());
    }

    public Optional<BasicBlock> getImmediateDominator(BasicBlock block) {
        long id = PassNative.immediateDominator(function.handle(), block.handle());
        return id == 0 ? Optional.empty()
                : Optional.of((BasicBlock) Value.wrap(function.context(), id));
    }
}
