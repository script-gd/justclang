package gd.script.justclang.llvm;

/** An integer or floating-point binary instruction. */
public final class BinaryOperator extends Instruction {
    BinaryOperator(LLVMContext context, long handle) {
        super(context, handle);
    }
}
