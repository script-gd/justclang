package gd.script.justclang.llvm;

/** A source file described by LLVM debug metadata. */
public final class DIFile extends DIScope {
    DIFile(LLVMContext context, long handle) {
        super(context, handle);
    }

    public String getFilename() {
        return DebugNative.filePath(getContext().handle(), handle(), false);
    }

    public String getDirectory() {
        return DebugNative.filePath(getContext().handle(), handle(), true);
    }
}
