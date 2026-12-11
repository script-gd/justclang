package gd.script.justclang.llvm;

/** A landing pad for Itanium-style exception handling. */
public final class LandingPadInst extends Instruction {
    LandingPadInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void setCleanup(boolean value) {
        BuilderNative.setLandingPadCleanup(handle(), value);
    }

    public void addClause(Constant clause) {
        BuilderNative.addLandingPadClause(handle(), context().check(clause));
    }
}
