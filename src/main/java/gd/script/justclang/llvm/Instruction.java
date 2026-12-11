package gd.script.justclang.llvm;

public class Instruction extends User {
    Instruction(LLVMContext context, long handle) {
        super(context, handle);
    }

    /** Returns null for a detached instruction. */
    public BasicBlock getParent() {
        return (BasicBlock) Value.wrap(context(), CoreNative.instructionParent(handle()));
    }

    public String getOpcodeName() {
        return CoreNative.instructionOpcode(handle());
    }

    /** Returns null when there is no attachment of the given kind. */
    public MDNode getMetadata(String kind) {
        return MDNode.getAttachment(this, kind);
    }

    /** A null node removes the attachment. */
    public void setMetadata(String kind, MDNode node) {
        MDNode.setAttachment(this, kind, node);
    }

    /** Transfers a detached instruction to the owning context until reinserted. */
    public void removeFromParent() {
        CoreNative.instructionRemove(handle());
    }

    /** Erases this instruction and invalidates handles to it. */
    public void eraseFromParent() {
        CoreNative.instructionErase(handle());
    }
}
