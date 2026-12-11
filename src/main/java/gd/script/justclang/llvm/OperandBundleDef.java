package gd.script.justclang.llvm;

import java.util.List;

/** A tag and operand snapshot for an LLVM call-site operand bundle. */
public record OperandBundleDef(String tag, List<? extends Value> operands) {
    public OperandBundleDef {
        tag = LLVMContext.name(tag);
        operands = List.copyOf(operands);
    }

    static String[] tags(List<OperandBundleDef> bundles) {
        return bundles.stream().map(OperandBundleDef::tag).toArray(String[]::new);
    }

    static long[][] handles(LLVMContext context, List<OperandBundleDef> bundles) {
        return bundles.stream().map(bundle -> context.valueHandles(bundle.operands())).toArray(long[][]::new);
    }
}
