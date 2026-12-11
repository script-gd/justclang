package gd.script.justclang.llvm;

import java.util.Set;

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

    public Set<FastMathFlag> getFastMathFlags() {
        return FastMathFlag.fromMask(BuilderNative.getInstructionFastMathFlags(handle()));
    }

    public void setFastMathFlags(Set<FastMathFlag> flags) {
        BuilderNative.setInstructionFastMathFlags(handle(), FastMathFlag.mask(flags));
    }

    public boolean isTerminator() {
        return CfgNative.isTerminator(handle());
    }

    public int getNumSuccessors() {
        return CfgNative.numSuccessors(handle());
    }

    public BasicBlock getSuccessor(int index) {
        return (BasicBlock) Value.wrap(context(), CfgNative.successor(handle(), index));
    }

    /** Changes this successor. Adjust the affected PHI nodes before verifying. */
    public void setSuccessor(int index, BasicBlock successor) {
        CfgNative.setSuccessor(handle(), index, context().check(successor));
    }

    /** Returns null when there is no attachment of the given kind. */
    public MDNode getMetadata(String kind) {
        return MDNode.getAttachment(this, kind);
    }

    /** A null node removes the attachment. */
    public void setMetadata(String kind, MDNode node) {
        MDNode.setAttachment(this, kind, node);
    }

    public DILocation getDebugLoc() {
        return (DILocation) getMetadata("dbg");
    }

    public void setDebugLoc(DILocation location) {
        setMetadata("dbg", location);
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
