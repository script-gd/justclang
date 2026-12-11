package gd.script.justclang.llvm;

import java.util.Objects;

/** A call instruction. */
public final class CallInst extends CallBase {
    CallInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public TailCallKind getTailCallKind() {
        return TailCallKind.values()[AbiNative.getTailCallKind(handle())];
    }

    public void setTailCallKind(TailCallKind kind) {
        AbiNative.setTailCallKind(handle(), Objects.requireNonNull(kind, "kind").ordinal());
    }
}
