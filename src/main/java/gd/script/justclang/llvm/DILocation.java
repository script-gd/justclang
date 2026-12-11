package gd.script.justclang.llvm;

/** A source location attached to an LLVM instruction or debug record. */
public final class DILocation extends MDNode {
    DILocation(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static DILocation get(LLVMContext context, int line, int column, DILocalScope scope) {
        return get(context, line, column, scope, null, false);
    }

    public static DILocation get(LLVMContext context, int line, int column, DILocalScope scope,
                                 DILocation inlinedAt, boolean implicitCode) {
        context.requireContext(scope.getContext());
        if (inlinedAt != null) context.requireContext(inlinedAt.getContext());
        long handle = DebugNative.createLocation(context.handle(), line, column, scope.handle(),
                inlinedAt == null ? 0 : inlinedAt.handle(), implicitCode);
        return new DILocation(context, handle);
    }

    public int getLine() {
        return DebugNative.locationLine(getContext().handle(), handle());
    }

    public int getColumn() {
        return DebugNative.locationColumn(getContext().handle(), handle());
    }

    public DILocalScope getScope() {
        return (DILocalScope) Metadata.wrap(getContext(), DebugNative.locationScope(getContext().handle(), handle()));
    }

    public DILocation getInlinedAt() {
        return (DILocation) Metadata.wrap(getContext(), DebugNative.locationInlinedAt(getContext().handle(), handle()));
    }

    public boolean isImplicitCode() {
        return DebugNative.locationImplicit(getContext().handle(), handle());
    }
}
