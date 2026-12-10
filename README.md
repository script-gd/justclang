# JustClang

JustClang 把裁剪后的 Clang、LLVM 和 LLD 封装为 Java 25 库。C 编译、目标文件生成和链接都在 JVM 进程内执行。Linux、Windows 和 macOS 的 x64、ARM64 都是宿主和交叉编译目标。

工具链以 LLVM 20.1.8 和 Zig 0.15.2 为基线。原生库沿用 [probe-env 六平台验证](https://github.com/script-gd/probe-env/actions/runs/48020155547) 的六项 Clang 裁剪、`-Os + ThinLTO` 和显式错误恢复补丁。C17、C23 和 Darwin C blocks 在验证范围内。

## 编译和链接

把 fat JAR 加入 classpath，启动 JVM 时传入 `--enable-native-access=ALL-UNNAMED`。下面的例子在任一支持的宿主上生成 Linux x64 目标文件和共享库。输入文件可以只包含一个普通 C 函数。

```java
import java.nio.file.Path;
import java.util.List;
import org.scriptgd.justclang.*;

var clang = JustClang.open();
var target = Target.LINUX_X64;
var source = Path.of("example.c");
var object = Path.of("example.o");
var shared = Path.of("libexample.so");

var compiled = clang.compile(new CompileRequest(target, source, object,
        List.of("-std=c23", "-O2", "-fPIC")));
if (!compiled.succeeded()) {
    throw new IllegalStateException(compiled.diagnostics());
}

var linked = clang.link(new LinkRequest(target, OutputKind.SHARED_LIBRARY, shared,
        List.of(object)));
if (!linked.succeeded()) {
    throw new IllegalStateException(linked.diagnostics());
}
```

`LinkRequest` 接受 `EXECUTABLE` 或 `SHARED_LIBRARY`，使用目标对应的 ELF、Mach-O 或 COFF 链接器。随包资源提供经过验证的编译和链接参数，其中包括常规 C 可执行文件所需的 CRT 和系统库。通过 `inputs` 可追加目标文件、静态库、导入库或链接器可接受的共享库，并通过 `arguments` 设置导出符号、库名或运行时搜索路径。使用自定义 `Toolchain` 或原始 LLD 接口时，可直接指定入口、启动文件、库以及目标 ABI 对应的链接参数。

`createArchive(new ArchiveRequest(target, archivePath, objectPaths))` 可用 LLVM 在进程内创建带符号索引的静态归档。然后可将归档作为 `LinkRequest` 输入。目标共享库可由应用使用 Java 25 的 FFM API 或目标平台加载器打开。

如果需要构造完整命令行，`runClang(List<String>)` 接收 Clang 参数，`runLinker(LinkerFlavor, List<String>)` 接收对应 LLD 方言参数。两者均以单独字符串接收参数，包括含空格的路径。

## 自定义 JNI 库和目标资源

可以只使用外部资源，也可以为指定目标覆盖随包资源。下面的配置同时指定 JNI 库、Clang resource directory、sysroot、附加头文件和链接库路径。

```java
var sdk = new Toolchain(
        Path.of("/opt/sdk/clang/20"), Path.of("/opt/sdk/linux-root"),
        List.of(Path.of("/opt/sdk/include")),
        List.of(Path.of("/opt/sdk/lib")), Path.of("/opt/sdk/runtime"), true);

var clang = JustClang.open(Configuration.builder()
        .nativeLibrary(Path.of("/opt/justclang/libjustclang.so"))
        .useBundledNative(false)
        .useBundledResources(false)
        .toolchain(Target.LINUX_X64, sdk)
        .cacheDirectory(Path.of("/var/cache/my-app/justclang"))
        .build());
```

`CompileRequest` 和 `LinkRequest` 都可以携带单次调用的 `Toolchain`。调用者可以通过 `toolchain(target)` 查到实际选中的目录。进程内调用按原生库序列化，普通诊断通过 `ToolResult` 返回。显式 LLVM 致命错误恢复后，`canRunAgain()` 为 `false` 时需要重启承载编译的进程。应将不受信任的编译输入交给独立的受限进程。

## 构建和分发

### 通过 JitPack 使用

在使用 Java 25 的项目中加入：

```kotlin
repositories {
    maven("https://jitpack.io") {
        content { includeGroup("com.github.script-gd") }
    }
}

dependencies {
    implementation("com.github.script-gd:justclang:v0.1.0")
}
```

这个坐标直接提供含六个宿主 JNI 库和跨目标资源的 fat JAR。
JitPack 从同版本的 GitHub Release 下载经过 CI 验证的 JAR 并核对 SHA-256。
发布工作流从 `jitpack-release.env` 读取版本、源 CI 和校验值，发布附带的项目和工具链源码。

先准备 Java 25。`./gradlew check` 构建并检查 Java 层，Windows 可使用 `gradlew.bat`。源码、原生构建配方和许可证随 CI 提供。

```sh
./gradlew fatJar -PnativeRoot=native-stage \
  -PresourcesZip=resource-stage/resources-shared.zip

./scripts/trim.sh build/libs/justclang-0.1.0-SNAPSHOT-all.jar \
  linux-x64 build/libs/justclang-linux-x64.jar
```

原生构建和资源生成命令见 [构建说明](BUILD.md)。打包对 JNI 库使用独立的 XZ/LZMA2 压缩流，对六目标共享资源使用一份压缩归档。默认使用极限压缩和 64 MiB 字典，可通过 `-PxzDictionary=128MiB` 改为更大字典。裁剪脚本保留一个宿主的 JNI 库和共享交叉编译资源，保留的压缩流可以直接复制。单宿主 JAR 仍可为其余五个目标生成文件。

JustClang 项目采用 [LGPL-3.0-only](LICENSE)。上游组件和随包资源的条款见 [第三方声明](THIRD_PARTY_NOTICES.md)。
