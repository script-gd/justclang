package gd.script.justclang.llvm;

/** Debug information for a function declaration or definition. */
public final class DISubprogram extends DILocalScope {
    DISubprogram(LLVMContext context, long handle) {
        super(context, handle);
    }
}
