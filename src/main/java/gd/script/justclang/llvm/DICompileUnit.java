package gd.script.justclang.llvm;

/** A compilation unit that anchors a module's debug information. */
public final class DICompileUnit extends DIScope {
    public enum EmissionKind {
        NO_DEBUG, FULL_DEBUG, LINE_TABLES_ONLY, DEBUG_DIRECTIVES_ONLY
    }

    DICompileUnit(LLVMContext context, long handle) {
        super(context, handle);
    }
}
