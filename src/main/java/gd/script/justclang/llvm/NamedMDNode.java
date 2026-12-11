package gd.script.justclang.llvm;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Named metadata owned by an LLVM module. */
public final class NamedMDNode {
    private final Module module;
    private final String name;

    private NamedMDNode(Module module, String name) {
        this.module = module;
        this.name = name;
    }

    static NamedMDNode get(Module module, String name) {
        return MetaNative.namedLookup(module.handle(), LLVMContext.name(name), false)
                ? new NamedMDNode(module, name) : null;
    }

    static NamedMDNode getOrInsert(Module module, String name) {
        MetaNative.namedLookup(module.handle(), LLVMContext.name(name), true);
        return new NamedMDNode(module, name);
    }

    public String getName() {
        module.handle();
        return name;
    }

    public void addOperand(MDNode node) {
        module.context().requireContext(Objects.requireNonNull(node, "node").getContext());
        MetaNative.namedAddOperand(module.handle(), name, node.handle());
    }

    public List<MDNode> operands() {
        return Arrays.stream(MetaNative.namedOperands(module.handle(), name))
                .mapToObj(id -> (MDNode) Metadata.wrap(module.context(), id)).toList();
    }
}
