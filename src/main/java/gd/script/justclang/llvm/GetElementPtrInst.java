package gd.script.justclang.llvm;

import java.util.Set;

/** A getelementptr instruction. */
public final class GetElementPtrInst extends Instruction {
    GetElementPtrInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Set<GEPNoWrapFlag> getNoWrapFlags() {
        return GEPNoWrapFlag.fromMask(BuilderNative.getGEPFlags(handle()));
    }

    public void setNoWrapFlags(Set<GEPNoWrapFlag> flags) {
        BuilderNative.setGEPFlags(handle(), GEPNoWrapFlag.mask(flags));
    }
}
