package gd.script.justclang.llvm;

/** Debug information for a lexical block. */
public final class DILexicalBlock extends DILocalScope {
    DILexicalBlock(LLVMContext context, long handle) {
        super(context, handle);
    }
}
