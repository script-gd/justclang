package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A call site with a callee, arguments, and optional operand bundles. */
public abstract class CallBase extends Instruction {
    CallBase(LLVMContext context, long handle) {
        super(context, handle);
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

    public Value getCalledOperand() {
        return Value.wrap(context(), AbiNative.getCalledOperand(handle()));
    }

    /** Returns whether this operand edge is the callee of this call. */
    public boolean isCallee(Use use) {
        context().requireContext(use.context());
        return CfgNative.isCallee(handle(), use.expectedHandle(), use.getUser().handle(), use.getOperandNo());
    }

    /** Returns the directly called function, or null for an indirect or inline assembly call. */
    public Function getCalledFunction() {
        return (Function) Value.wrap(context(), AbiNative.getCalledFunction(handle()));
    }

    public FunctionType getFunctionType() {
        return new FunctionType(context(), AbiNative.getCallFunctionType(handle()));
    }

    public Value getArgOperand(int index) {
        return Value.wrap(context(), AbiNative.getArgOperand(handle(), index));
    }

    public List<Value> arguments() {
        return context().values(AbiNative.getCallArguments(handle()), Value.class);
    }

    public List<OperandBundleDef> getOperandBundles() {
        var tags = AbiNative.getBundleTags(handle());
        var operands = AbiNative.getBundleOperands(handle());
        var result = new ArrayList<OperandBundleDef>(tags.length);
        for (int index = 0; index < tags.length; index++) {
            result.add(new OperandBundleDef(tags[index], context().values(operands[index], Value.class)));
        }
        return List.copyOf(result);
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
}
