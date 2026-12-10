# JustClang

Compile C, create static archives, and link native libraries and executables in a Java 25 process. JustClang embeds Clang and LLD. Linux, macOS, and Windows are supported on x64 and ARM64, with cross-compilation between all six targets.

## Install

Use JitPack or download the fat JAR. [0.1.1 release](https://github.com/script-gd/justclang/releases/tag/0.1.1)

```kotlin
repositories {
    maven("https://jitpack.io") {
        content { includeGroup("com.github.script-gd") }
    }
}

dependencies {
    implementation("com.github.script-gd:justclang:e262d4bdc098")
}
```

Use `--enable-native-access=ALL-UNNAMED` when running on the classpath.

## Compile and link

This example produces a Linux x64 shared library from `example.c`.

```java
import java.nio.file.Path;
import java.util.List;
import org.scriptgd.justclang.*;

var clang = JustClang.open();
var target = Target.LINUX_X64;
var object = Path.of("example.o");

var compile = clang.compile(new CompileRequest(
        target, Path.of("example.c"), object, List.of("-std=c23", "-O2", "-fPIC")));
if (!compile.succeeded()) {
    throw new IllegalStateException(compile.diagnostics());
}

var link = clang.link(new LinkRequest(
        target, OutputKind.SHARED_LIBRARY, Path.of("libexample.so"), List.of(object)));
if (!link.succeeded()) {
    throw new IllegalStateException(link.diagnostics());
}
```

Use `createArchive` for static libraries and `OutputKind.EXECUTABLE` for executables. Requests accept compiler and linker options. `Configuration` selects the JNI library and extraction cache, and `Toolchain` sets target headers, sysroots, and library paths.

[Build from source](BUILD.md)
