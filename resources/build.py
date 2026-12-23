#!/usr/bin/env python3
"""Generate the portable Clang/Zig resources consumed by justclang."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
VENDOR = HERE.parent / "native" / "vendor"
sys.path.insert(0, str(VENDOR / "probe-zig-clang"))
import extract_and_link as probe
import setup_matrix_tools as tools


PROBE_REVISION = "0c50d7641fc24b8e030f36ac625aa3115dc84a16"
ZIG_SOURCE_SHA256 = "d9b30c7aa983fcff5eed2084d54ae83eaafe7ff3a84d8fb754d854165a6e521c"
ZIG_SOURCE_NAME = f"zig-{tools.ZIG_VERSION}.tar.xz"
ZIG_RELEASE = f"https://ziglang.org/download/{tools.ZIG_VERSION}"
EMSCRIPTEN_VERSION = "4.0.10"
EMSCRIPTEN_URL = f"https://codeload.github.com/emscripten-core/emscripten/tar.gz/refs/tags/{EMSCRIPTEN_VERSION}"
EMSCRIPTEN_SHA256 = "dc1493ccc207bf6743f9cc97163c4b7671fbd9e22bec9f79fdc000a0edc774fe"
ZIG_BINARY_SHA256 = {
    "linux-x64": "02aa270f183da276e5b5920b1dac44a63f1a49e55050ebde3aecc9eb82f93239",
    "linux-arm64": "958ed7d1e00d0ea76590d27666efbf7a932281b3d7ba0c6b01b0ff26498f667f",
    "macos-x64": "375b6909fc1495d16fc2c7db9538f707456bfc3373b14ee83fdd3e22b3d43f7f",
    "macos-arm64": "3cc2bab367e185cdfb27501c4b30b1b0653c28d9f73df8dc91488e66ece5fa6b",
    "windows-x64": "3a0ed1e8799a2f8ce2a6e6290a9ff22e6906f8227865911fb7ddedc3cc14cb0c",
    "windows-arm64": "b926465f8872bf983422257cd9ec248bb2b270996fbe8d57872cca13b56fc370",
}


def json_bytes(value: object) -> bytes:
    return (json.dumps(value, indent=2, sort_keys=True) + "\n").encode("utf-8")


def host_id() -> str:
    system = {"Darwin": "macos", "Linux": "linux", "Windows": "windows"}.get(platform.system())
    arch = tools.ARCH.get(platform.machine().lower())
    if system is None or arch is None:
        raise RuntimeError(f"unsupported resource build host: {platform.system()} {platform.machine()}")
    return f"{system}-{arch}"


def target_id(target: probe.Target) -> str:
    return f"{target.os}-{'x64' if target.arch == 'x86_64' else 'arm64'}"


def zig_executable(override: Path | None, work: Path, host: str) -> Path:
    if override is None:
        os_name, arch = host.split("-")
        name = f"zig-{tools.ZIG_ARCH[arch]}-{os_name}-{tools.ZIG_VERSION}"
        extension = ".zip" if os_name == "windows" else ".tar.xz"
        archive = work / (name + extension)
        tools.fetch(f"{ZIG_RELEASE}/{archive.name}", archive, ZIG_BINARY_SHA256[host])
        installation = work / name
        if not installation.exists():
            with tempfile.TemporaryDirectory(prefix="zig-", dir=work) as staging:
                if extension == ".zip":
                    with zipfile.ZipFile(archive) as source:
                        for member in source.infolist():
                            if not (Path(staging) / member.filename).resolve().is_relative_to(staging):
                                raise RuntimeError(f"unsafe Zig archive member: {member.filename}")
                        source.extractall(staging)
                else:
                    with tarfile.open(archive, "r:xz") as source:
                        source.extractall(staging, filter="data")
                (Path(staging) / name).rename(installation)
        zig = installation / ("zig.exe" if os_name == "windows" else "zig")
    else:
        zig = probe.executable(str(override))
    tools.native_binary(zig, host)
    if tools.command([str(zig), "version"]) != tools.ZIG_VERSION:
        raise RuntimeError(f"Zig {tools.ZIG_VERSION} required: {zig}")
    probe.safe_trace_path(zig)
    return zig


def compiler_prefix(triple: str, policy: list[str], includes: list[str]) -> list[str]:
    result = ["--no-default-config", "-target", triple, "-resource-dir", "{resource_dir}",
              "-nostdinc", "-isystem", "{resource_dir}/include"]
    for directory in includes:
        suffix = Path(directory).relative_to("pack").as_posix()
        result.extend(["-isystem", "{target_root}/" + suffix])
    return [*result, *policy]


def link_template(args: list[str], out: Path, output: Path, objects: list[Path]) -> list[str]:
    root = str(out / "pack")
    templates = []
    object_arguments = list(map(str, objects))
    for index, argument in enumerate(args):
        if argument in object_arguments:
            if not templates or templates[-1] != "{objects}":
                templates.append("{objects}")
            continue
        if argument == str(output):
            templates.append("{output}")
        elif argument == "-OUT:" + str(output):
            templates.append("-OUT:{output}")
        elif argument == "-IMPLIB:" + str(output.with_suffix(".lib")):
            templates.append("-IMPLIB:{import_library}")
        elif argument == "@rpath/" + output.name:
            templates.append("@rpath/{output_name}")
        elif argument == output.name:
            templates.append("{output_name}")
        elif argument.endswith("=" + output.name) and argument.startswith(("--soname=", "-soname=")):
            templates.append(argument.rsplit("=", 1)[0] + "={output_name}")
        elif argument == root or root + os.sep in argument:
            templates.append(argument.replace(root, "{target_root}").replace(os.sep, "/"))
        else:
            if probe.references_path(argument, out):
                raise RuntimeError(f"unhandled build path in linker profile: {argument}")
            if argument.startswith(("/", "\\")) and (
                index == 0 or args[index - 1] not in ("-dynamic-linker", "--dynamic-linker")
            ):
                raise RuntimeError(f"unexpected absolute linker argument: {argument}")
            templates.append(argument)
    if templates.count("{objects}") != 1 or not any("{output}" in arg for arg in templates):
        raise RuntimeError("linker profile has no unique input list or output")
    return templates


def executable_trace(trace: str, target: probe.Target, seed_object: Path,
                     output: Path, stage: Path) -> list[str]:
    candidates = []
    for line in trace.splitlines():
        words = line.split()
        if not words:
            continue
        if target.os == "macos":
            if list(map(probe.tool_name, words[:2])) != ["zig", "ld"]:
                continue
            args = words[2:]
        else:
            if probe.tool_name(words[0]) != target.driver:
                continue
            args = words[1:]
        if not any(probe.trace_path(arg, stage) == seed_object for arg in args):
            continue
        if target.os == "windows":
            outputs = [arg.split(":", 1)[1] for arg in args if arg.upper().startswith(("-OUT:", "/OUT:"))]
        else:
            outputs = args[args.index("-o") + 1:args.index("-o") + 2] if "-o" in args else []
        if len(outputs) == 1 and probe.at_path(outputs[0], stage) == output:
            candidates.append(args)
    if len(candidates) != 1:
        raise RuntimeError(f"expected one Zig {target_id(target)} executable linker trace, found {len(candidates)}")
    return candidates[0]


def expand_args(template: list[str], values: dict[str, str], objects: list[str] | None = None) -> list[str]:
    args = []
    for argument in template:
        if argument == "{objects}" and objects is not None:
            args.extend(objects)
        else:
            args.append(argument.format_map(values))
    return args


def independent_compile(clang: Path, resource_dir: Path, prefix: list[str],
                        source: Path, obj: Path, out: Path, env: dict[str, str],
                        flags: list[str]) -> None:
    args = expand_args(prefix, {"resource_dir": str(resource_dir), "target_root": str(out / "pack")})
    probe.run([str(clang), *args, "-std=c23", "-O2", "-fno-stack-protector", *flags,
               "-c", str(source), "-o", str(obj)], out, env)


def build_executable(target: probe.Target, target_dir: Path, zig: Path, clang: Path,
                     llvm_bin: Path, resource_dir: Path, source: Path,
                     triple: str, policy: list[str], prefix: list[str], host: str) -> list[str]:
    suffix = ".exe" if target.os == "windows" else ""
    object_suffix = ".obj" if target.os == "windows" else ".o"
    output = target_dir / ("justclang-test" + suffix)
    obj = target_dir / ("executable-test" + object_suffix)
    log_path = target_dir / "zig-executable.log"
    with tempfile.TemporaryDirectory(prefix="exe-", dir=target_dir) as staging:
        stage = Path(staging)
        stage_source = stage / "seed.c"
        shutil.copyfile(source, stage_source)
        env = probe.environment(stage)
        common = [str(zig), "cc", "-target", target.zig, "-mcpu=baseline", "-O2",
                  "-fno-lto", "-fno-sanitize=all", "-fno-stack-protector", "-s"]
        seed_object = stage / ("seed" + object_suffix)
        seed_output = stage / ("seed" + suffix)
        compiled = probe.run([*common, "-std=c23", "-DJUSTCLANG_EXECUTABLE=1",
                              "-c", str(stage_source), "-lc", "-o", str(seed_object)], stage, env)
        traced_policy = probe.compile_policy(probe.source_command(compiled.stderr, stage_source, stage), target)
        if traced_policy != (triple, policy):
            raise RuntimeError(f"shared and executable flag policies differ for {target.zig}")
        linked = probe.run([*common, str(seed_object), "-lc", "-o", str(seed_output)], stage, env, log_path)
        observed = executable_trace(linked.stderr, target, seed_object, seed_output, stage)
        zig_lib = zig.resolve().parent / "lib"
        pack = probe.Pack(target_dir / "pack", [zig_lib, stage / "global-cache", stage / "local-cache"])
        if target.os == "macos":
            args = probe.build_macho_args(observed, target, stage, zig_lib, seed_object, obj, output, pack)
            start = args.index("-dylib")
            del args[start:start + 3]
        else:
            args = probe.replay_elf_coff(observed, target, stage, seed_object, obj, output, pack)
        if any(probe.references_path(arg, stage) for arg in args):
            raise RuntimeError("executable link profile references Zig staging")
    template = link_template(args, target_dir, output, [obj])
    env = {key: value for key, value in env.items() if not key.startswith("ZIG_")}
    independent_compile(clang, resource_dir, prefix, source, obj, target_dir, env, ["-DJUSTCLANG_EXECUTABLE=1"])
    values = {"target_root": str(target_dir / "pack"), "output": str(output),
              "output_name": output.name, "import_library": str(output.with_suffix(".lib"))}
    probe.run([*probe.lld_command(str(llvm_bin), target), *expand_args(template, values, [str(obj)])],
              target_dir, env, target_dir / "independent-executable.log")
    tools.native_binary(output, target_id(target))
    if target_id(target) == host:
        subprocess.run([str(output)], cwd=target_dir, check=True, timeout=60)
    return template


def prepare_sources(out: Path, override: Path | None) -> tuple[Path, dict]:
    source_dir = out / "sources"
    source_dir.mkdir(parents=True, exist_ok=True)
    archive = source_dir / ZIG_SOURCE_NAME
    if override is None:
        tools.fetch(f"{ZIG_RELEASE}/{ZIG_SOURCE_NAME}", archive, ZIG_SOURCE_SHA256)
    else:
        if tools.sha256(override) != ZIG_SOURCE_SHA256:
            raise RuntimeError(f"unexpected SHA-256 for Zig source: {override}")
        if override != archive:
            shutil.copyfile(override, archive)
    manifest = {
        "zig": {"file": ZIG_SOURCE_NAME, "sha256": ZIG_SOURCE_SHA256,
                "url": f"{ZIG_RELEASE}/{ZIG_SOURCE_NAME}", "version": tools.ZIG_VERSION},
        "emscripten": {"version": EMSCRIPTEN_VERSION, "sha256": EMSCRIPTEN_SHA256,
                       "url": EMSCRIPTEN_URL},
        "clang": {"version": tools.LLVM_VERSION, "url": tools.LLVM_RELEASE},
        "resource_builder": {
            "instructions": "resources/README.md",
            "probe_revision": PROBE_REVISION,
            "probe_url": f"https://github.com/script-gd/probe-env/tree/{PROBE_REVISION}",
        },
    }
    (source_dir / "SOURCES.json").write_bytes(json_bytes(manifest))
    return archive, manifest


def prepare_notices(archive: Path) -> dict[str, bytes]:
    licenses = VENDOR / "probe-env" / "distribution-native" / "licenses"
    result = {path.name: path.read_bytes() for path in licenses.iterdir() if path.is_file()}
    result.update({path.name: path.read_bytes() for path in (HERE / "licenses").iterdir() if path.is_file()})
    libc_sources = ("lib/libc/glibc/", "lib/libc/mingw/", "lib/libc/darwin/")
    with tarfile.open(archive, "r:xz") as source:
        for member in source:
            name = member.name.removeprefix("./").split("/", 1)[-1]
            basename = Path(name).name.upper()
            if (member.isfile() and name.startswith(libc_sources) and
                basename.startswith(("COPYING", "LICENSE", "COPYRIGHT", "NOTICE"))):
                result["Zig-" + name.replace("/", "-")] = source.extractfile(member).read()
    return result


def wasm_headers(stage: Path, notices: dict[str, bytes]) -> Path:
    """Only declarations for browser side modules. The host supplies the runtime."""
    archive = stage / "emscripten.tar.gz"
    tools.fetch(EMSCRIPTEN_URL, archive, EMSCRIPTEN_SHA256)
    root = stage / "wasm-include"
    musl = "system/lib/libc/musl/"
    headers = {f"{musl}include/{name}.h": f"{name}.h" for name in (
        "alloca", "assert", "features", "math", "stdarg", "stdbool", "stddef", "stdint",
        "stdio", "stdlib", "string", "strings", "wchar")}
    for name in ("alltypes", "stdint"):
        headers[f"{musl}arch/emscripten/bits/{name}.h"] = f"bits/{name}.h"
    headers["system/include/wasi/api.h"] = "wasi/api.h"
    base = f"emscripten-{EMSCRIPTEN_VERSION}/"
    with tarfile.open(archive, "r:gz") as source:
        for name, relative in headers.items():
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(source.extractfile(base + name).read())
        notices["Emscripten-LICENSE"] = source.extractfile(base + "LICENSE").read()
        notices["Emscripten-musl-COPYRIGHT"] = source.extractfile(base + musl + "COPYRIGHT").read()
    return root


def archive_resources(archive: Path, resource_dir: Path, wasm_include: Path, target_dirs: dict[str, Path],
                      target_includes: dict[str, list[str]], profiles: dict[str, dict],
                      notices: dict[str, bytes], sources: dict) -> tuple[dict, dict]:
    file_map = {}
    blobs = {}
    inventories = {}
    roots = {"clang/include": resource_dir / "include",
             "clang/include/justclang/emscripten": wasm_include}
    roots.update({f"targets/{name}/pack": directory / "pack" for name, directory in target_dirs.items()})
    for prefix, root in roots.items():
        count = size = 0
        for path in sorted(root.rglob("*")):
            if not path.is_file():
                continue
            if not path.resolve().is_relative_to(root.resolve()):
                raise RuntimeError(f"resource escapes {root}: {path}")
            size += path.stat().st_size
            count += 1
            digest = tools.sha256(path)
            blobs.setdefault(digest, path)
            file_map[f"{prefix}/{path.relative_to(root).as_posix()}"] = digest
        if not count:
            raise RuntimeError(f"empty resource tree: {root}")
        inventories[prefix] = {"files": count, "bytes": size}
    manifest = {
        "schema": 1,
        "payload_layout": "files/<sha256>",
        "versions": {"clang": tools.LLVM_VERSION, "zig": tools.ZIG_VERSION},
        "file_map": file_map,
        "target_include_directories": target_includes,
        "target_profiles": profiles,
        "licenses": sorted(notices),
        "sources": sources,
    }
    with tempfile.NamedTemporaryFile(dir=archive.parent, suffix=".zip", delete=False) as staging:
        temp = Path(staging.name)
    try:
        with zipfile.ZipFile(temp, mode="w") as z:
            def add(name: str, data: bytes) -> None:
                entry = zipfile.ZipInfo(name)
                entry.create_system = 3
                entry.external_attr = 0o100644 << 16
                z.writestr(entry, data, zipfile.ZIP_DEFLATED, compresslevel=9)

            add("manifest.json", json_bytes(manifest))
            for digest, path in sorted(blobs.items()):
                add(f"files/{digest}", path.read_bytes())
            for name, data in sorted(notices.items()):
                add(f"licenses/{name}", data)
        temp.replace(archive)
    finally:
        temp.unlink(missing_ok=True)
    summary = {
        "bytes": archive.stat().st_size,
        "sha256": tools.sha256(archive),
        "resource_tree": inventories,
        "mapped_files": len(file_map),
        "unique_payloads": len(blobs),
        "unique_payload_bytes": sum(path.stat().st_size for path in blobs.values()),
        "targets": {name: {"shared": True, "executable": "executable_link_args" in profile}
                    for name, profile in profiles.items()},
    }
    return manifest, summary


def build(args: argparse.Namespace, stage: Path) -> None:
    host = host_id()
    tools.host_check(host)
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    zig = zig_executable(args.zig, stage, host)
    llvm_bin = args.llvm_bin.resolve()
    clang, readobj, _ = tools.inspect_llvm(llvm_bin, host)
    stock_resource_dir = Path(tools.command([str(clang), "-print-resource-dir"])).resolve()
    resource_dir = args.resource_dir.resolve() if args.resource_dir is not None else stock_resource_dir
    if not (resource_dir / "include" / "stddef.h").is_file():
        raise RuntimeError(f"missing Clang resource headers: {resource_dir}")
    archive, sources = prepare_sources(out, args.zig_source.resolve() if args.zig_source else None)
    notices = prepare_notices(archive)
    seed = stage / "seed.c"
    shutil.copyfile(HERE / "seed.c", seed)
    target_dirs = {}
    target_includes = {}
    profiles = {}
    for name, target in probe.TARGETS.items():
        key = target_id(target)
        directory = stage / "targets" / key
        subprocess.run([sys.executable, str(Path(probe.__file__)), "--zig", str(zig),
                        "--clang", str(clang), "--lld", str(llvm_bin), "--target", name,
                        "--source", str(seed), "--out", str(directory)], check=True)
        summary = json.loads((directory / "summary.json").read_text(encoding="utf-8"))
        includes = summary["include_directories"]
        triple = summary["clang_target"]
        policy = summary["compile_policy"]
        prefix = compiler_prefix(triple, policy, includes)
        output = directory / summary["artifact"]
        objects = [directory / path for path in summary["objects"]]
        shared = link_template(summary["independent_link_args"], directory, output, objects)
        target_dirs[key] = directory
        target_includes[key] = includes
        profiles[key] = {"clang_target": triple, "zig_target": target.zig, "compile_args": prefix,
                         "linker_flavor": target.flavor, "shared_link_args": shared}
        if resource_dir != stock_resource_dir:
            env = probe.environment(directory)
            env = {k: v for k, v in env.items() if not k.startswith("ZIG_")}
            independent_compile(clang, resource_dir, prefix, seed, objects[0], directory, env,
                                [] if target.os == "windows" else ["-fPIC"])
            probe.run([*probe.lld_command(str(llvm_bin), target), *summary["independent_link_args"]],
                      directory, env, directory / "custom-resource-link.log")
        tools.native_binary(output, key)
        # This also checks that llvm-readobj recognizes the output as an object file.
        tools.command([str(readobj), "--file-headers", str(output)])
        if not args.shared_only:
            profiles[key]["executable_link_args"] = build_executable(
                target, directory, zig, clang, llvm_bin, resource_dir, seed, triple, policy, prefix, host)
        if key == "windows-arm64":
            # Zig 0.15.2's compiler_rt.lib lacks Clang's __clear_cache libcall.
            # A separate archive lets a caller supply its own definition.
            obj = directory / "clear_cache.obj"
            lib = directory / "pack/runtime/justclang-builtins.lib"
            independent_compile(clang, resource_dir, prefix, HERE / "windows_arm64_clear_cache.c",
                                obj, directory, os.environ.copy(), [])
            subprocess.run([llvm_bin / "llvm-lib", f"/out:{lib}", obj.name], cwd=directory, check=True)
            for kind in ("shared_link_args", "executable_link_args"):
                if kind in profiles[key]:
                    profiles[key][kind].append("{target_root}/runtime/" + lib.name)
    wasm_include = wasm_headers(stage, notices)
    published_notices = out / "licenses"
    published_notices.mkdir(exist_ok=True)
    for name, content in notices.items():
        (published_notices / name).write_bytes(content)
    manifest, summary = archive_resources(out / "resources-shared.zip", resource_dir, wasm_include, target_dirs,
                                          target_includes, profiles, notices, sources)
    (out / "resource-manifest.json").write_bytes(json_bytes(manifest))
    (out / "resource-summary.json").write_bytes(json_bytes(summary))
    print(json_bytes(summary).decode(), end="")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--llvm-bin", type=Path, required=True, help="Native LLVM 22.1.8 tools directory")
    parser.add_argument("--out", type=Path, required=True, help="Destination for resources, sources and licenses")
    parser.add_argument("--work", type=Path, default=Path.cwd(), help="Parent for temporary Zig trace work")
    parser.add_argument("--zig", type=Path, help="Use this native Zig 0.15.2 executable instead of downloading")
    parser.add_argument("--zig-source", type=Path, help="Use this verified Zig 0.15.2 source archive")
    parser.add_argument("--resource-dir", type=Path, help="Override the matching Clang resource directory")
    parser.add_argument("--shared-only", action="store_true", help="Omit executable startup files and profiles")
    args = parser.parse_args()
    args.work = args.work.resolve()
    args.work.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="justclang-resources-", dir=args.work) as staging:
        stage = Path(staging).resolve()
        probe.safe_trace_path(stage)
        temp = stage / "tmp"
        temp.mkdir()
        # Clang creates temporary files while assembling Zig's ELF startup
        # objects. Keep that scratch outside the per-link discovery caches.
        os.environ.update(TMPDIR=str(temp), TMP=str(temp), TEMP=str(temp))
        build(args, stage)


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        print(f"error: {error}", file=sys.stderr)
        raise SystemExit(1)
