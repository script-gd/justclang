package gd.script.justclang.llvm;

import java.util.List;
import java.util.stream.IntStream;

/** A terminator that branches to an address within its function. */
public final class IndirectBrInst extends Instruction {
    IndirectBrInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Value getAddress() {
        return getOperand(0);
    }

    public void setAddress(Value address) {
        setOperand(0, address);
    }

    public int getNumDestinations() {
        return getNumSuccessors();
    }

    public BasicBlock getDestination(int index) {
        return getSuccessor(index);
    }

    public List<BasicBlock> destinations() {
        return IntStream.range(0, getNumDestinations()).mapToObj(this::getDestination).toList();
    }

    public void addDestination(BasicBlock block) {
        CfgNative.addIndirectDestination(handle(), context().check(block));
    }

    public void removeDestination(int index) {
        CfgNative.removeIndirectDestination(handle(), index);
    }
}
