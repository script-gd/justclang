# Build JustClang

Use JDK 25, Python 3.13, Git, curl, CMake, Ninja, and XZ Utils. Set `JAVA_HOME` and run commands from the repository root. Use `gradlew.bat` on Windows.

## Build the native libraries

Build each library on its matching OS and architecture. Host IDs are `linux-x64`, `linux-arm64`, `macos-x64`, `macos-arm64`, `windows-x64`, and `windows-arm64`. Every build embeds LLVM 22.1.8 with X86, AArch64 and WebAssembly backends.
The native build downloads a SHA-256-pinned Binaryen 125 archive, selects only the
Asyncify pipeline and builds it into the same JNI library. It resets lldWasm's LTO
state between links. The resource build fetches the pinned Emscripten 4.0.10
archive for a subset of headers. Use fresh build directories.

**Linux.** Install Clang, LLD, and LLVM tools 22.1.8, plus `dpkg-deb`. The build downloads SHA-256-pinned Ubuntu 20.04 packages into a private sysroot for LLVM and JNI. It checks the finished library’s symbol versions and loads it with the Ubuntu 20.04 dynamic loader before staging it for packaging.

```sh
host=linux-x64
llvm_bin=/usr/lib/llvm-22/bin
python3 native/build.py --host "$host" --llvm-bin "$llvm_bin" \
  --work native-work --stage "native-stage/$host"
```

**Windows.** Open a Visual Studio Developer PowerShell for the target architecture with the C++ tools and Windows SDK. The bootstrap script installs Clang and LLD 22.1.8.

```powershell
$hostId = "windows-x64"
python native/vendor/probe-env/distribution-native/setup_windows.py --host $hostId --work llvm-build-toolchain --out windows-bootstrap.json
$llvmBin = (Get-Content -Raw windows-bootstrap.json | ConvertFrom-Json).bin
python native/build.py --host $hostId --llvm-bin $llvmBin --work native-work --stage "native-stage/$hostId"
```

**macOS.** Install Xcode and activate the LLVM 22.1.8 Conda environment used by CI. Run `bash native/setup_macos.sh macos-arm64` or `bash native/setup_macos.sh macos-x64`. [Toolchain setup](.github/workflows/ci.yml)

Test the native library on its build host. On Linux x64, run the following command.

```sh
./gradlew nativeSmoke -PnativeLibrary="$PWD/native-stage/linux-x64/libjustclang.so"
```

## Build the cross-compilation resources

On Linux x64 with LLVM 22.1.8, generate one archive for all six targets.

```sh
python3 resources/build.py --llvm-bin /usr/lib/llvm-22/bin --out resource-stage
```

The script downloads Zig 0.15.2. Use `--work` to select an ASCII path without spaces for its temporary files. [Resource build options](resources/README.md)

## Package and test

Gather all six host directories under `native-stage/`. Keep each library and its `metadata.json` together.

```sh
./gradlew check fatJar -PnativeRoot=native-stage \
  -PresourcesZip=resource-stage/resources-shared.zip

jar=build/libs/justclang-0.2.2-all.jar
./gradlew packageSmoke -PdistributionJar="$PWD/$jar"
```

Trim the JAR to one host library while keeping cross-compilation resources for all six targets.

```sh
bash scripts/trim.sh "$jar" linux-x64 build/libs/justclang-linux-x64.jar
```

On Linux x64, use the fat JAR and LLVM tools to optimize the GDCC fixture for all six targets and run the Linux extension in Godot.

```sh
python3 scripts/test_gdcc_llvm.py --jar "$jar" --work build/gdcc-llvm \
  --llvm-readobj /usr/lib/llvm-22/bin/llvm-readobj
```
