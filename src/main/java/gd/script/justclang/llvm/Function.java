package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;

public final class Function extends GlobalObject {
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

    public CallingConvention getCallingConv() {
        return new CallingConvention(getCallingConvId());
    }

    public int getCallingConvId() {
        return AbiNative.getCallingConv(handle());
    }

    public void setCallingConv(CallingConvention convention) {
        setCallingConv(Objects.requireNonNull(convention, "convention").id());
    }

    public void setCallingConv(int convention) {
        AbiNative.setCallingConv(handle(), convention);
    }

    public void addFnAttr(Attribute attribute) {
        Attribute.add(this, Attribute.FUNCTION_INDEX, attribute);
    }

    public Attribute getFnAttr(String name) {
        return Attribute.get(this, Attribute.FUNCTION_INDEX, name);
    }

    public void removeFnAttr(String name) {
        Attribute.remove(this, Attribute.FUNCTION_INDEX, name);
    }

    public void addRetAttr(Attribute attribute) {
        Attribute.add(this, Attribute.RETURN_INDEX, attribute);
    }

    public Attribute getRetAttr(String name) {
        return Attribute.get(this, Attribute.RETURN_INDEX, name);
    }

    public void removeRetAttr(String name) {
        Attribute.remove(this, Attribute.RETURN_INDEX, name);
    }

    public void addParamAttr(int parameter, Attribute attribute) {
        Attribute.add(this, Attribute.parameterIndex(parameter), attribute);
    }

    public Attribute getParamAttr(int parameter, String name) {
        return Attribute.get(this, Attribute.parameterIndex(parameter), name);
    }

    public void removeParamAttr(int parameter, String name) {
        Attribute.remove(this, Attribute.parameterIndex(parameter), name);
    }

    public void setPersonalityFunction(Constant value) {
        BuilderNative.setPersonalityFunction(handle(), value == null ? 0 : context().check(value));
    }

    public DISubprogram getSubprogram() {
        return (DISubprogram) Metadata.wrap(context(), DebugNative.getSubprogram(handle()));
    }

    public void setSubprogram(DISubprogram subprogram) {
        if (subprogram != null) {
            context().requireContext(subprogram.getContext());
        }
        DebugNative.setSubprogram(handle(), subprogram == null ? 0 : subprogram.handle());
    }

    /** Returns the garbage-collection strategy, or null when one is unspecified. */
    public String getGC() {
        return Intrinsic.getGC(this);
    }

    /** Selects a garbage-collection strategy. Pass null to clear it. */
    public void setGC(String strategy) {
        Intrinsic.setGC(this, strategy);
    }
}
