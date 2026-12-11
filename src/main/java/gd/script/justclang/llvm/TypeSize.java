package gd.script.justclang.llvm;

/** An LLVM size or offset. A scalable value is the known minimum multiplied by vscale. */
public record TypeSize(long knownMinValue, boolean scalable) {
    public TypeSize {
        if (knownMinValue < 0) {
            throw new IllegalArgumentException("LLVM size cannot be negative");
        }
    }

    public long getKnownMinValue() {
        return knownMinValue;
    }

    public boolean isScalable() {
        return scalable;
    }

    public long getFixedValue() {
        if (scalable) throw new IllegalStateException("LLVM size depends on vscale");
        return knownMinValue;
    }

    static TypeSize fromNative(long[] values) {
        return new TypeSize(values[0], values[1] != 0);
    }
}
