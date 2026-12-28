package gd.script.justclang;

import java.util.Objects;

/**
 * LTO information read from a single LLVM bitcode module. The flags come from
 * its serialized summary. The recorded module hash is 40 lowercase hexadecimal
 * characters, or the empty string if unavailable. It is not a file checksum.
 */
public record BitcodeLtoInfo(boolean thinLto, boolean hasSummary, boolean splitLtoUnit,
                             boolean unifiedLto, String moduleHash) {
    public BitcodeLtoInfo {
        Objects.requireNonNull(moduleHash, "moduleHash");
    }
}
