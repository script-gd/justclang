package gd.script.justclang.llvm;

import java.util.EnumSet;
import java.util.Set;

public enum FastMathFlag {
    REASSOC, NO_NANS, NO_INFS, NO_SIGNED_ZEROS, ALLOW_RECIPROCAL, ALLOW_CONTRACT, APPROX_FUNC;

    static int mask(Set<FastMathFlag> flags) {
        int result = 0;
        for (var flag : flags) result |= 1 << flag.ordinal();
        return result;
    }

    static Set<FastMathFlag> fromMask(int mask) {
        var flags = EnumSet.noneOf(FastMathFlag.class);
        for (var flag : values()) {
            if ((mask & (1 << flag.ordinal())) != 0) flags.add(flag);
        }
        return Set.copyOf(flags);
    }
}
