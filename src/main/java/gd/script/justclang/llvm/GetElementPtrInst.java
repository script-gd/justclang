package gd.script.justclang.llvm;

/** A getelementptr instruction. */
public final class GetElementPtrInst extends Instruction {
    GetElementPtrInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}
