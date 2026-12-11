package gd.script.justclang.llvm;

/** A PHI node with an incoming value for each predecessor. */
public final class PHINode extends Instruction {
    PHINode(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void addIncoming(Value value, BasicBlock block) {
        addIncoming(java.util.List.of(value), java.util.List.of(block));
    }

    public void addIncoming(java.util.List<? extends Value> values, java.util.List<BasicBlock> blocks) {
        if (values.size() != blocks.size()) {
            throw new IllegalArgumentException("PHI values and predecessors must have equal counts");
        }
        BuilderNative.addIncoming(handle(), context().valueHandles(values), context().valueHandles(blocks));
    }
}
