package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;

public final class Function extends GlobalObject {
    private static final int FUNCTION_ATTRIBUTE = -1;
    private static final int RETURN_ATTRIBUTE = 0;

    Function(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static Function create(FunctionType type, Linkage linkage, String name, Module module) {
        var context = module.context();
        return new Function(context, CoreNative.functionCreate(module.handle(), context.check(type),
                Objects.requireNonNull(linkage, "linkage").ordinal(), LLVMContext.name(name)));
    }

    public FunctionType getFunctionType() {
        return new FunctionType(context(), CoreNative.functionTypeOf(handle()));
    }

    public Type getReturnType() {
        return getFunctionType().getReturnType();
    }

    public Argument getArg(int index) {
        return (Argument) Value.wrap(context(), CoreNative.functionArgument(handle(), index));
    }

    public List<Argument> arguments() {
        return context().values(CoreNative.functionArguments(handle()), Argument.class);
    }

    public List<BasicBlock> basicBlocks() {
        return context().values(CoreNative.functionBlocks(handle()), BasicBlock.class);
    }

    public BasicBlock getEntryBlock() {
        var blocks = CoreNative.functionBlocks(handle());
        if (blocks.length == 0) {
            throw new IllegalStateException("LLVM function has no entry block");
        }
        return (BasicBlock) Value.wrap(context(), blocks[0]);
    }

    public boolean isDeclaration() {
        return CoreNative.functionDeclaration(handle());
    }

    public void addFnAttr(Attribute attribute) {
        Attribute.add(this, FUNCTION_ATTRIBUTE, attribute);
    }

    public Attribute getFnAttr(String name) {
        return Attribute.get(this, FUNCTION_ATTRIBUTE, name);
    }

    public void removeFnAttr(String name) {
        Attribute.remove(this, FUNCTION_ATTRIBUTE, name);
    }

    public void addRetAttr(Attribute attribute) {
        Attribute.add(this, RETURN_ATTRIBUTE, attribute);
    }

    public Attribute getRetAttr(String name) {
        return Attribute.get(this, RETURN_ATTRIBUTE, name);
    }

    public void removeRetAttr(String name) {
        Attribute.remove(this, RETURN_ATTRIBUTE, name);
    }

    public void addParamAttr(int parameter, Attribute attribute) {
        Attribute.add(this, attributeIndex(parameter), attribute);
    }

    public Attribute getParamAttr(int parameter, String name) {
        return Attribute.get(this, attributeIndex(parameter), name);
    }

    public void removeParamAttr(int parameter, String name) {
        Attribute.remove(this, attributeIndex(parameter), name);
    }

    public void setPersonalityFunction(Constant value) {
        BuilderNative.setPersonalityFunction(handle(), value == null ? 0 : context().check(value));
    }

    private static int attributeIndex(int parameter) {
        if (parameter < 0 || parameter == Integer.MAX_VALUE) {
            throw new IndexOutOfBoundsException(parameter);
        }
        return parameter + 1;
    }
}
