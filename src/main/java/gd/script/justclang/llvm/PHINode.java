package gd.script.justclang.llvm;

import java.util.List;
import java.util.stream.IntStream;

/** A PHI node with an incoming value for each predecessor. */
public final class PHINode extends Instruction {
    public record Incoming(Value value, BasicBlock block) {}

    PHINode(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void addIncoming(Value value, BasicBlock block) {
        addIncoming(List.of(value), List.of(block));
    }

    public void addIncoming(List<? extends Value> values, List<BasicBlock> blocks) {
        if (values.size() != blocks.size()) {
            throw new IllegalArgumentException("PHI values and predecessors must have equal counts");
        }
        BuilderNative.addIncoming(handle(), context().valueHandles(values), context().valueHandles(blocks));
    }

    public int getNumIncomingValues() {
        return CfgNative.numIncoming(handle());
    }

    public Value getIncomingValue(int index) {
        return Value.wrap(context(), CfgNative.incomingValue(handle(), index));
    }

    public BasicBlock getIncomingBlock(int index) {
        return (BasicBlock) Value.wrap(context(), CfgNative.incomingBlock(handle(), index));
    }

    /** Returns the first incoming index for the block, or -1. */
    public int getBasicBlockIndex(BasicBlock block) {
        return CfgNative.incomingBlockIndex(handle(), context().check(block));
    }

    public List<Incoming> incoming() {
        return IntStream.range(0, getNumIncomingValues())
                .mapToObj(index -> new Incoming(getIncomingValue(index), getIncomingBlock(index))).toList();
    }

    public void setIncomingValue(int index, Value value) {
        CfgNative.setIncomingValue(handle(), index, context().check(value));
    }

    public void setIncomingBlock(int index, BasicBlock block) {
        CfgNative.setIncomingBlock(handle(), index, context().check(block));
    }

    /** Removes an incoming edge and returns its value. The PHI itself stays in the block. */
    public Value removeIncomingValue(int index) {
        return Value.wrap(context(), CfgNative.removeIncomingValue(handle(), index));
    }
}
