package gd.script.justclang.llvm;

/** A typed LLVM debug metadata node. */
public class DINode extends MDNode {
    DINode(LLVMContext context, long handle) {
        super(context, handle);
    }

    static Metadata wrapDebug(LLVMContext context, long handle, int kind) {
        return switch (kind) {
            case 4 -> new DIFile(context, handle);
            case 5 -> new DICompileUnit(context, handle);
            case 6 -> new DISubprogram(context, handle);
            case 7 -> new DILexicalBlock(context, handle);
            case 8 -> new DIBasicType(context, handle);
            case 9 -> new DIDerivedType(context, handle);
            case 10 -> new DICompositeType(context, handle);
            case 11 -> new DISubroutineType(context, handle);
            case 12 -> new DILocalVariable(context, handle);
            case 13 -> new DIExpression(context, handle);
            case 14 -> new DILocation(context, handle);
            case 15 -> new DINode(context, handle);
            case 16 -> new DIScope(context, handle);
            case 17 -> new DILocalScope(context, handle);
            case 18 -> new DIType(context, handle);
            case 19 -> new DIGlobalVariableExpression(context, handle);
            default -> throw new IllegalStateException("Unknown LLVM debug metadata type " + kind);
        };
    }
}
