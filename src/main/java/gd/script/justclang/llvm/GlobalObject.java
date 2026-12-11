package gd.script.justclang.llvm;

/** A named global value with storage in an LLVM module. */
public abstract class GlobalObject extends GlobalValue {
    GlobalObject(LLVMContext context, long handle) {
        super(context, handle);
    }
}
