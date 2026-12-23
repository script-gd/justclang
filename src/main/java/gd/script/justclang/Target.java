package gd.script.justclang;

import java.util.Locale;
import java.util.Objects;

/** A supported host or cross-compilation target. */
public enum Target {
    LINUX_X64("linux-x64", "x86_64-unknown-linux-gnu", Family.LINUX),
    LINUX_ARM64("linux-arm64", "aarch64-unknown-linux-gnu", Family.LINUX),
    MACOS_X64("macos-x64", "x86_64-apple-macosx11.0.0", Family.MACOS),
    MACOS_ARM64("macos-arm64", "arm64-apple-macosx11.0.0", Family.MACOS),
    WINDOWS_X64("windows-x64", "x86_64-w64-windows-gnu", Family.WINDOWS),
    WINDOWS_ARM64("windows-arm64", "aarch64-w64-windows-gnu", Family.WINDOWS),
    /** Freestanding wasm32 module without a host OS or a C runtime. */
    WASM32("wasm32", "wasm32-unknown-unknown", Family.WASM),
    /** Browser ABI for linking against an Emscripten host. */
    WASM32_EMSCRIPTEN("wasm32-emscripten", "wasm32-unknown-emscripten", Family.WASM);

    public enum Family { LINUX, MACOS, WINDOWS, WASM }

    private final String id;
    private final String triple;
    private final Family family;

    Target(String id, String triple, Family family) {
        this.id = id;
        this.triple = triple;
        this.family = family;
    }

    public String id() { return id; }

    public String triple() { return triple; }

    public Family family() { return family; }

    /** WebAssembly targets are cross-compilation only. */
    public boolean isWasm() { return family == Family.WASM; }

    public boolean isArm64() {
        return this == LINUX_ARM64 || this == MACOS_ARM64 || this == WINDOWS_ARM64;
    }

    /** Finds a target by its distribution ID, such as {@code linux-arm64}. */
    public static Target fromId(String id) {
        Objects.requireNonNull(id, "id");
        for (Target target : values()) {
            if (target.id.equalsIgnoreCase(id)) {
                return target;
            }
        }
        throw new IllegalArgumentException("Unsupported JustClang target: " + id);
    }

    /** Returns the current JVM target. */
    public static Target host() {
        return host(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    static Target host(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        boolean arm64 = switch (arch) {
            case "arm64", "aarch64" -> true;
            case "amd64", "x86_64", "x64" -> false;
            default -> throw new UnsupportedOperationException(
                    "Unsupported JustClang host architecture: " + osArch);
        };
        if (os.startsWith("linux")) {
            return arm64 ? LINUX_ARM64 : LINUX_X64;
        }
        if (os.startsWith("mac") || os.equals("darwin")) {
            return arm64 ? MACOS_ARM64 : MACOS_X64;
        }
        if (os.startsWith("windows")) {
            return arm64 ? WINDOWS_ARM64 : WINDOWS_X64;
        }
        throw new UnsupportedOperationException("Unsupported JustClang host OS: " + osName);
    }
}
