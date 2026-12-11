package gd.script.justclang.llvm;

import java.util.Objects;
import java.util.Optional;

/** Loop-nesting queries over a function's current control-flow graph. */
public final class LoopInfo {
    private final Function function;

    public LoopInfo(Function function) {
        this.function = Objects.requireNonNull(function, "function");
    }

    public int getLoopDepth(BasicBlock block) {
        return PassNative.loopDepth(function.handle(), block.handle());
    }

    /** Returns the header of the innermost loop containing the block. */
    public Optional<BasicBlock> getLoopHeader(BasicBlock block) {
        long id = PassNative.loopHeader(function.handle(), block.handle());
        return id == 0 ? Optional.empty()
                : Optional.of((BasicBlock) Value.wrap(function.context(), id));
    }

    public boolean isLoopHeader(BasicBlock block) {
        long id = block.handle();
        return PassNative.loopHeader(function.handle(), id) == id;
    }
}
