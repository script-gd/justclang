package gd.script.justclang.llvm;

import java.util.EnumSet;
import java.util.Set;

public enum GEPNoWrapFlag {
    IN_BOUNDS, NO_UNSIGNED_SIGNED_WRAP, NO_UNSIGNED_WRAP;

    static int mask(Set<GEPNoWrapFlag> flags) {
        int result = 0;
        for (var flag : flags) result |= 1 << flag.ordinal();
        return result;
    }

    static Set<GEPNoWrapFlag> fromMask(int mask) {
        var flags = EnumSet.noneOf(GEPNoWrapFlag.class);
        for (var flag : values()) {
            if ((mask & (1 << flag.ordinal())) != 0) flags.add(flag);
        }
        return Set.copyOf(flags);
    }
}
