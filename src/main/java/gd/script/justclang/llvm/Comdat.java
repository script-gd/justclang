package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;

/** A borrowed COMDAT identified by its name in the owning module. */
public final class Comdat {
    /** LLVM linker selection rules for matching COMDAT groups. */
    public enum SelectionKind {
        ANY, EXACT_MATCH, LARGEST, NO_DEDUPLICATE, SAME_SIZE
    }

    private static final SelectionKind[] SELECTION_KINDS = SelectionKind.values();
    private final LLVMContext context;
    private final long module;
    private final String name;

    Comdat(LLVMContext context, long module, String name) {
        this.context = context;
        this.module = module;
        this.name = name;
    }

    public String getName() {
        return name;
    }

    public SelectionKind getSelectionKind() {
        return SELECTION_KINDS[SymbolsNative.comdatSelection(moduleHandle(), name)];
    }

    public void setSelectionKind(SelectionKind kind) {
        SymbolsNative.setComdatSelection(moduleHandle(), name, Objects.requireNonNull(kind, "kind").ordinal());
    }

    public List<GlobalObject> users() {
        return context.values(SymbolsNative.comdatUsers(moduleHandle(), name), GlobalObject.class);
    }

    long moduleHandle() {
        context.handle();
        return module;
    }
}
