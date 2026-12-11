package gd.script.justclang.llvm;

import java.util.List;

public class User extends Value {
    User(LLVMContext context, long handle) {
        super(context, handle);
    }

    public List<Value> operands() {
        return context().values(CoreNative.userOperands(handle()), Value.class);
    }

    public Value getOperand(int index) {
        return Value.wrap(context(), CoreNative.userOperand(handle(), index));
    }

    public int getNumOperands() {
        return CoreNative.userNumOperands(handle());
    }

    public void setOperand(int index, Value value) {
        CoreNative.setOperand(handle(), index, context().check(value));
    }
}
