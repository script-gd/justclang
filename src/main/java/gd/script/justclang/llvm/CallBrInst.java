package gd.script.justclang.llvm;

import java.util.List;
import java.util.stream.IntStream;

/** An inline assembly call with a fallthrough and asm-goto destinations. */
public final class CallBrInst extends CallBase {
    CallBrInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public BasicBlock getDefaultDest() {
        return getSuccessor(0);
    }

    public void setDefaultDest(BasicBlock block) {
        setSuccessor(0, block);
    }

    public int getNumIndirectDests() {
        return getNumSuccessors() - 1;
    }

    public BasicBlock getIndirectDest(int index) {
        return getSuccessor(checkedSuccessorIndex(index));
    }

    public void setIndirectDest(int index, BasicBlock block) {
        setSuccessor(checkedSuccessorIndex(index), block);
    }

    public List<BasicBlock> indirectDests() {
        return IntStream.range(0, getNumIndirectDests()).mapToObj(this::getIndirectDest).toList();
    }

    private int checkedSuccessorIndex(int index) {
        if (index < 0 || index >= getNumIndirectDests()) {
            throw new IndexOutOfBoundsException(index);
        }
        return index + 1;
    }
}
