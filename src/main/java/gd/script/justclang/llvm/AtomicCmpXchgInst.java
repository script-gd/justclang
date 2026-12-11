package gd.script.justclang.llvm;

/** An atomic compare-and-exchange instruction. */
public final class AtomicCmpXchgInst extends Instruction {
    AtomicCmpXchgInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}
