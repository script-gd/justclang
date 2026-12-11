package gd.script.justclang.llvm;

/** The entry of a Windows exception-handling cleanup. */
public final class CleanupPadInst extends FuncletPadInst {
    CleanupPadInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}
