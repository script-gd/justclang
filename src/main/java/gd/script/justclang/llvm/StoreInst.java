package gd.script.justclang.llvm;

/** A store to memory. */
public final class StoreInst extends Instruction {
    StoreInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void setAtomic(AtomicOrdering ordering, SyncScope scope) {
        setAtomic(ordering, scope.nativeName());
    }

    public void setAtomic(AtomicOrdering ordering, String scope) {
        BuilderNative.setMemoryOrdering(handle(), ordering.ordinal(), LLVMContext.name(scope));
    }
}
