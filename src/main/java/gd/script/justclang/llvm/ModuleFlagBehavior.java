package gd.script.justclang.llvm;

/** LLVM module flag behavior during IR linking. */
public enum ModuleFlagBehavior {
    ERROR(1),
    WARNING(2),
    REQUIRE(3),
    OVERRIDE(4),
    APPEND(5),
    APPEND_UNIQUE(6),
    MAX(7),
    MIN(8);

    private final int id;

    ModuleFlagBehavior(int id) {
        this.id = id;
    }

    int id() {
        return id;
    }
}
