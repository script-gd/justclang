package gd.script.justclang.llvm;

/** A constant address of a non-entry block in an attached function. */
public final class BlockAddress extends Constant {
    BlockAddress(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static BlockAddress get(BasicBlock block) {
        return (BlockAddress) Value.wrap(block.context(), CfgNative.blockAddress(block.handle(), 0, false));
    }

    public static BlockAddress get(Function function, BasicBlock block) {
        var context = function.context();
        return (BlockAddress) Value.wrap(context,
                CfgNative.blockAddress(context.check(block), function.handle(), false));
    }

    /** Returns the existing address constant, or null if the block has no address constant. */
    public static BlockAddress lookup(BasicBlock block) {
        return (BlockAddress) Value.wrap(block.context(), CfgNative.blockAddress(block.handle(), 0, true));
    }

    public BasicBlock getBasicBlock() {
        return (BasicBlock) Value.wrap(context(), CfgNative.blockAddressBlock(handle()));
    }

    public Function getFunction() {
        return (Function) Value.wrap(context(), CfgNative.blockAddressFunction(handle()));
    }
}
