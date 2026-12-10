# 构建 JustClang

需要 Java 25、Python 3.13、CMake、Ninja 和目标平台的原生编译环境。打包还需要 XZ Utils。Gradle Wrapper 固定为 9.1.0。

## 原生库

每个宿主在同架构环境中构建。设 `HOST` 为
`linux-x64`、`linux-arm64`、`windows-x64`、`windows-arm64`、
`macos-x64` 或 `macos-arm64`，`LLVM_BIN` 为宿主工具链的 bin 目录。

```sh
python3 native/build.py --host "$HOST" --llvm-bin "$LLVM_BIN" \
  --work native-work --stage "native-stage/$HOST" --jobs 3 --thinlto-jobs 2
```

- Linux 从 LLVM 20 的 Clang、LLD 和 LLVM 工具引导构建。
- Windows 先建立对应架构的 Visual Studio 开发环境。引导工具使用
  Clang/LLD 22.1.8，以满足当前 MSVC STL 对 Clang 的最低版本要求。
  [CI](.github/workflows/ci.yml) 展示了安装方式。
- macOS 使用 LLVM 20.1.8 工具、Xcode SDK 和相应的 libc++ 头文件。
  [CI](.github/workflows/ci.yml) 调用 `native/setup_macos.sh` 设置这些路径。

实际嵌入的编译器、后端和链接器在所有宿主上都来自 [LLVM 20.1.8](https://github.com/llvm/llvm-project/releases/tag/llvmorg-20.1.8)。
构建脚本校验 `llvm-project-20.1.8.src.tar.xz` 的 SHA-256
`6898f963c8e938981e6c4a302e83ec5beb4630147c7311183cf61069af16333d`。
`--source-archive` 允许使用预先下载的同一归档。源代码补丁及其版本记录位于
[`native/vendor`](native/vendor)。三个 LLVM Support 编译单元和 Clang 的六项裁剪在构建时应用。

## 六目标资源

在具有原生 LLVM 20 工具的 Linux x64 环境运行以下命令。

```sh
python3 resources/build.py --llvm-bin /usr/lib/llvm-20/bin --out resource-stage
```

资源生成器使用 [Zig 0.15.2](https://ziglang.org/download/) 的头文件和运行库配方。
Zig 源码的 SHA-256 为
`d9b30c7aa983fcff5eed2084d54ae83eaafe7ff3a84d8fb754d854165a6e521c`。
生成阶段可以运行外部引导工具。JVM 使用成品 JAR 时由 JNI 执行 Clang 和 LLD。

默认资源覆盖验证过的 Linux glibc、Windows MinGW 和 macOS 11+ 目标。
要控制发行环境、系统库版本、部署目标或 CRT，传入自己的 `Toolchain`
和对应链接器参数。资源归档保留原材料的许可证和源码来源。

## 打包与测试

```sh
./gradlew check
./gradlew nativeSmoke -PnativeLibrary="$PWD/native-stage/linux-x64/libjustclang.so"
./gradlew fatJar -PnativeRoot=native-stage \
  -PresourcesZip=resource-stage/resources-shared.zip
./gradlew packageSmoke \
  -PdistributionJar="$PWD/build/libs/justclang-0.1.0-SNAPSHOT-all.jar"
```

在同一 staging 目录下，每个宿主独占一个目录，包含该宿主动态库及
`metadata.json`。胖包构建需要六个宿主都齐备。单宿主包由
`scripts/trim.sh INPUT HOST OUTPUT` 生成。

压缩器默认有两个并行任务，可用 `-PpackWorkers=1` 降低峰值内存。
首次运行会在指定或默认缓存路径中解压当前宿主的 JNI 库。调用跨目标编译
时会按资源索引选择目标文件；每个宿主只需加载同平台、同架构的 JNI 库。

## 对应源码与替换

主分支 CI 产物包含项目源码归档和 Zig 源码归档。上文给出了
LLVM 对应源码的精确版本和校验值。项目源码归档包含 JNI 桥接、所有本地补丁、
编译和打包脚本。重新构建后的兼容动态库可经
`Configuration.Builder.nativeLibrary(Path)` 替换。Java 代码也可从源码重新构建，
再作为应用的普通 classpath 依赖替换。
