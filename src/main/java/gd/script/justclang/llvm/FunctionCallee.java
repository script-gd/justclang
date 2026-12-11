package gd.script.justclang.llvm;

import java.util.Objects;

/** The explicit function type and callee pointer used by an LLVM call. */
public record FunctionCallee(FunctionType functionType, Value callee) {
    public FunctionCallee {
        Objects.requireNonNull(functionType, "functionType")
                .getContext().requireContext(Objects.requireNonNull(callee, "callee").getContext());
        if (!callee.getType().isPointerTy()) {
            throw new IllegalArgumentException("LLVM callee must be a pointer");
        }
    }

    public FunctionType getFunctionType() {
        return functionType;
    }

    public Value getCallee() {
        return callee;
    }
}
