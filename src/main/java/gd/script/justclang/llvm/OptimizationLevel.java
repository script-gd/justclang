package gd.script.justclang.llvm;

/** LLVM's standard pass pipeline optimization levels. */
public enum OptimizationLevel {
    O0(0),
    O1(1),
    O2(2),
    O3(3),
    Os(4),
    Oz(5);

    final int nativeCode;

    OptimizationLevel(int nativeCode) {
        this.nativeCode = nativeCode;
    }
}
