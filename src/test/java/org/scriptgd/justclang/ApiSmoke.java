package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.List;

public final class ApiSmoke {
    private ApiSmoke() {}

    public static void main(String[] ignored) {
        var root = Path.of("test sdk 日本語").toAbsolutePath();
        var source = root.resolve("source.c");
        var object = root.resolve("source.o");
        var paths = new Toolchain(root.resolve("clang"), root.resolve("sysroot"),
                List.of(root.resolve("include")), List.of(root.resolve("lib")),
                root.resolve("runtime"), true);
        check(Target.host("Windows 11", "aarch64") == Target.WINDOWS_ARM64,
                "ARM64 on Windows");
        check(Target.host("Mac OS X", "x86_64") == Target.MACOS_X64,
                "macOS x64 on an Intel JVM");
        for (Target target : Target.values()) {
            check(Target.fromId(target.id()) == target, target.id());
            var compile = JustClang.compileArguments(new CompileRequest(target, source, object,
                    paths, List.of("-std=c23", "-O2")), paths);
            check(compile.containsAll(List.of(target.triple(), "-std=c23", "-O2", "-nostdinc",
                    paths.resourceDirectory().resolve("include").toString(),
                    paths.includeDirectories().getFirst().toString(),
                    source.toString(), object.toString())), "compile arguments for " + target);
            var output = root.resolve("out.shared");
            var link = JustClang.linkArguments(new LinkRequest(target, OutputKind.SHARED_LIBRARY,
                    output, List.of(object), paths, List.of()), paths);
            check(link.contains(object.toString()), "explicit object input for " + target);
            switch (target.family()) {
                case LINUX -> check(link.contains("-shared") && link.contains(output.toString()),
                        "ELF shared output");
                case MACOS -> check(link.contains("-dylib") && link.contains(output.toString()),
                        "Mach-O shared output");
                case WINDOWS -> check(link.contains("/dll") && link.contains("/out:" + output),
                        "COFF shared output");
            }
        }
        check(!new ToolResult(0, false, "").succeeded(), "native poison signal");
        expectIllegalArgument(() -> new CompileRequest(Target.LINUX_X64, source, source));
        expectIllegalArgument(() -> new ArchiveRequest(Target.LINUX_X64, object, List.of(object)));
        expectIllegalArgument(() -> Configuration.builder().useBundledNative(false).build());
        System.out.println("JUSTCLANG_API_SMOKE_OK");
    }

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException");
    }

    private static void check(boolean test, String description) {
        if (!test) {
            throw new AssertionError(description);
        }
    }
}
