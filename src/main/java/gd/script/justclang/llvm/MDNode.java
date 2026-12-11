package gd.script.justclang.llvm;

import java.util.Arrays;
import java.util.List;

/** An LLVM metadata tuple or specialized metadata node. */
public class MDNode extends Metadata {
    MDNode(LLVMContext context, long handle) {
        super(context, handle);
    }

    /** Returns a uniqued tuple. Null entries are allowed as metadata operands. */
    public static MDNode get(LLVMContext context, List<? extends Metadata> operands) {
        return create(context, operands, false);
    }

    /** Creates a distinct tuple, whose identity is independent of its operands. */
    public static MDNode getDistinct(LLVMContext context, List<? extends Metadata> operands) {
        return create(context, operands, true);
    }

    private static MDNode create(LLVMContext context, List<? extends Metadata> operands, boolean distinct) {
        long[] handles = operands.stream().mapToLong(operand -> {
            if (operand == null) return 0;
            context.requireContext(operand.getContext());
            return operand.handle();
        }).toArray();
        return new MDNode(context, MetaNative.getNode(context.handle(), handles, distinct));
    }

    /** Returns a snapshot of the operands. Null entries denote absent operands. */
    public List<Metadata> operands() {
        return Arrays.stream(MetaNative.nodeOperands(handle())).mapToObj(id -> wrap(getContext(), id)).toList();
    }

    static MDNode getAttachment(Instruction instruction, String kind) {
        return (MDNode) wrap(instruction.context(),
                MetaNative.getAttachment(instruction.handle(), LLVMContext.name(kind)));
    }

    static void setAttachment(Instruction instruction, String kind, MDNode node) {
        if (node != null) instruction.context().requireContext(node.getContext());
        MetaNative.setAttachment(instruction.handle(), LLVMContext.name(kind), node == null ? 0 : node.handle());
    }
}
