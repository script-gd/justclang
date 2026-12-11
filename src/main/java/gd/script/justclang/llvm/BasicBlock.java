package gd.script.justclang.llvm;

import java.util.List;

public final class BasicBlock extends Value {
    BasicBlock(LLVMContext context, long handle) {
        super(context, handle);
    }

    /** Creates a detached block that can be inserted into a function. */
    public static BasicBlock create(LLVMContext context, String name) {
        return create(context, name, null, null);
    }

    public static BasicBlock create(LLVMContext context, String name, Function parent) {
        return create(context, name, parent, null);
    }

    public static BasicBlock create(LLVMContext context, String name, Function parent, BasicBlock before) {
        long parentId = parent == null ? 0 : context.check(parent);
        long beforeId = before == null ? 0 : context.check(before);
        return new BasicBlock(context,
                CoreNative.blockCreate(context.handle(), LLVMContext.name(name), parentId, beforeId));
    }

    /** Returns null for a detached block. */
    public Function getParent() {
        return (Function) Value.wrap(context(), CoreNative.blockParent(handle()));
    }

    public List<Instruction> instructions() {
        return context().values(CoreNative.blockInstructions(handle()), Instruction.class);
    }

    /** Returns null when the block does not have a terminator. */
    public Instruction getTerminator() {
        return (Instruction) Value.wrap(context(), CoreNative.blockTerminator(handle()));
    }

    public void insertInto(Function parent) {
        insertInto(parent, null);
    }

    /** Inserts a detached block, optionally before an existing block in the function. */
    public void insertInto(Function parent, BasicBlock before) {
        CoreNative.blockInsertInto(handle(), context().check(parent),
                before == null ? 0 : context().check(before));
    }

    public void eraseFromParent() {
        CoreNative.blockErase(handle());
    }
}
