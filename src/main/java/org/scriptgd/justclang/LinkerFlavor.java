package org.scriptgd.justclang;

/** Native LLD driver dialect. */
public enum LinkerFlavor {
    ELF("ld.lld"),
    COFF("lld-link"),
    MACH_O("ld64.lld");

    private final String executable;

    LinkerFlavor(String executable) {
        this.executable = executable;
    }

    public String executable() { return executable; }
}
