#!/usr/bin/env python3
"""Build just the patched LLVM Support objects, preserving the installed archives.

Linux-only validation shortcut, not a redistributable LLVM build. The versioned
LLVM/Clang/LLD static archives must be from one LLVM 22.1.8 installation.
Never combine the rebuilt Support archive with the shared libLLVM/clang-cpp:
LLVM's ELF shared library uses -Bsymbolic-functions, so interposition would not
reliably redirect calls originating inside libLLVM.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tarfile

VERSION = "22.1.8"
BASE_URL = f"https://github.com/llvm/llvm-project/releases/download/llvmorg-{VERSION}"
# LLVM 22 publishes the source as one monorepo archive. The digest is from
# the upstream release asset metadata.
SOURCE_ROOT = f"llvm-project-{VERSION}.src"
SOURCE_ASSET = f"{SOURCE_ROOT}.tar.xz"
SOURCE_SHA256 = "922f1817a0df7b1489272d18134ee0087a8b068828f87ac63b9861b1a9965888"
SUPPORT_SOURCE_DIRS = ("llvm", "cmake", "third-party")
PATCHES = ("0001-explicit-exit-only.patch", "0002-no-process-signal-hooks.patch")
TU_BY_PATH = {
    "llvm/lib/Support/CrashRecoveryContext.cpp": "CrashRecoveryContext.cpp",
    "llvm/lib/Support/Unix/Signals.inc": "Signals.cpp",
    "llvm/lib/Support/Windows/Signals.inc": "Signals.cpp",
    "llvm/lib/Support/Unix/Process.inc": "Process.cpp",
    "llvm/lib/Support/Windows/Process.inc": "Process.cpp",
}


def invoke(command: list[str | Path], *, cwd: Path | None = None,
           capture: bool = False) -> bytes:
    argv = [str(a) for a in command]
    print("+", shlex.join(argv), flush=True)
    result = subprocess.run(argv, cwd=cwd, check=True,
                            stdout=subprocess.PIPE if capture else None)
    return result.stdout or b""


def answer(command: list[str | Path], *, cwd: Path | None = None) -> str:
    result = invoke(command, cwd=cwd, capture=True).decode("utf-8").strip()
    print(result, flush=True)
    return result


def sha_file(path: Path) -> str:
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def sha_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def fetch_source_archive(directory: Path, curl: str = "curl") -> tuple[Path, dict]:
    archive = directory / SOURCE_ASSET
    url = f"{BASE_URL}/{SOURCE_ASSET}"
    invoke([curl, "--fail", "--location", "--retry", "3", "--output", archive, url])
    actual = sha_file(archive)
    if actual != SOURCE_SHA256:
        raise RuntimeError(f"Source hash mismatch for {archive.name}: {actual} != {SOURCE_SHA256}")
    print(f"Verified {archive.name}: sha256={actual}", flush=True)
    return archive, {"asset": archive.name, "url": url, "sha256": actual,
                     "bytes": archive.stat().st_size}


def extract_support_sources(archive: Path, destination: Path) -> Path:
    with tarfile.open(archive, "r:xz") as tar:
        roots = tuple(f"{SOURCE_ROOT}/{name}" for name in SUPPORT_SOURCE_DIRS)
        prefixes = tuple(root + "/" for root in roots)
        members = (item for item in tar if item.name in roots or item.name.startswith(prefixes))
        tar.extractall(destination, members=members, filter="data")
    return require_support_source(destination)


def require_support_source(destination: Path) -> Path:
    source = destination / SOURCE_ROOT
    if not all((source / name).is_dir() for name in SUPPORT_SOURCE_DIRS):
        raise RuntimeError(f"Unexpected source archive layout: {source}")
    return source


def source_tree(out: Path) -> tuple[Path, list[dict]]:
    downloads = out / "downloads"
    downloads.mkdir()
    archive, record = fetch_source_archive(downloads)
    return extract_support_sources(archive, out / "source"), [record]


def patched_sources(source: Path) -> tuple[list[str], list[dict]]:
    # git apply is run with an independent git root, not the surrounding repo.
    invoke(["git", "init", "--quiet", source])
    units: set[str] = set()
    patch_records = []
    patch_root = Path(__file__).resolve().parent / "llvm-patches"
    for name in PATCHES:
        patch = patch_root / name
        text = patch.read_text(encoding="utf-8")
        changes = re.findall(r"^diff --git a/(\S+) b/(\S+)$", text, re.M)
        if not changes:
            raise RuntimeError(f"Patch contains no changed paths: {name}")
        paths: list[str] = []
        for old, new in changes:
            if old != new or old not in TU_BY_PATH:
                raise RuntimeError(f"Unknown patched path: {old} -> {new}; update TU map")
            units.add(TU_BY_PATH[old])
            paths.append(old)
        invoke(["git", "apply", "--check", patch], cwd=source)
        invoke(["git", "apply", patch], cwd=source)
        patch_records.append({"name": name, "sha256": sha_file(patch), "paths": paths})
    if units != {"CrashRecoveryContext.cpp", "Signals.cpp", "Process.cpp"}:
        raise RuntimeError(f"Unexpected Support translation-unit set: {sorted(units)}")
    return sorted(units), patch_records


def private_config_header(source: Path, out: Path, installed: Path,
                          clang: Path, clangxx: Path, assertions: bool,
                          has_rtti: bool) -> tuple[Path, str]:
    header = installed / "llvm/Config/config.h"
    if header.is_file():
        print(f"Using private config.h provided by the package: {header}", flush=True)
        return installed, "installed"
    # Upstream llvm/CMakeLists.txt excludes this private header at install.
    # Configure (do not build) with the same host, compiler and release tag.
    # Installed public/ABI headers remain first on the actual compile path.
    config = out / "config-only"
    invoke([
        "cmake", "-S", source / "llvm", "-B", config, "-G", "Ninja",
        "-DCMAKE_BUILD_TYPE=Release",
        f"-DCMAKE_C_COMPILER={clang}", f"-DCMAKE_CXX_COMPILER={clangxx}",
        "-DLLVM_TARGETS_TO_BUILD=X86;AArch64", "-DLLVM_ENABLE_PROJECTS=",
        "-DLLVM_ENABLE_RUNTIMES=", "-DLLVM_INCLUDE_TESTS=OFF",
        "-DLLVM_INCLUDE_BENCHMARKS=OFF", "-DLLVM_INCLUDE_EXAMPLES=OFF",
        "-DLLVM_INCLUDE_DOCS=OFF", "-DLLVM_BUILD_TOOLS=OFF",
        "-DLLVM_BUILD_UTILS=OFF", "-DLLVM_ENABLE_BINDINGS=OFF",
        "-DLLVM_ENABLE_LIBPFM=OFF", "-DLLVM_ENABLE_CURL=OFF",
        f"-DLLVM_ENABLE_ASSERTIONS={'ON' if assertions else 'OFF'}",
        f"-DLLVM_ENABLE_RTTI={'ON' if has_rtti else 'OFF'}",
    ])
    include = config / "include"
    if not (include / "llvm/Config/config.h").is_file():
        raise RuntimeError("Configure-only LLVM failed to generate private config.h")
    return include, "same-version configure-only"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--llvm-bin", type=Path, default=Path("/usr/lib/llvm-22/bin"))
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    if sys.platform != "linux":
        raise RuntimeError("This patch validation build is Linux-only")
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    llvm_bin = args.llvm_bin.resolve()
    llvm_config = llvm_bin / "llvm-config"
    if answer([llvm_config, "--version"]) != VERSION:
        raise RuntimeError(f"Expected LLVM {VERSION} exactly")
    clang, clangxx, ar = (llvm_bin / p for p in ("clang", "clang++", "llvm-ar"))
    include = Path(answer([llvm_config, "--includedir"])).resolve(strict=True)
    libdir = Path(answer([llvm_config, "--libdir"])).resolve(strict=True)
    flags = shlex.split(answer([llvm_config, "--cxxflags"]))
    assertions = answer([llvm_config, "--assertion-mode"]).upper() == "ON"
    has_rtti = answer([llvm_config, "--has-rtti"]).upper() == "YES"
    archive = libdir / "libLLVMSupport.a"
    if not archive.is_file():
        raise RuntimeError(f"Missing static LLVM Support archive: {archive}")
    # Reject thin archives: relocating one would invalidate its external refs.
    with archive.open("rb") as handle:
        if handle.read(8) != b"!<arch>\n":
            raise RuntimeError(f"Expected a regular ar archive: {archive}")
    source, source_records = source_tree(out)
    units, patch_records = patched_sources(source)
    config_include, config_origin = private_config_header(source, out, include, clang,
                                                            clangxx, assertions, has_rtti)
    patched_archive = out / "libLLVMSupport.a"
    shutil.copy2(archive, patched_archive)
    members = answer([ar, "t", archive]).splitlines()
    objects = out / "objects"
    objects.mkdir()
    member_records = []
    for unit in units:
        # libLLVMSupport.a is built from CMake objects such as Signals.cpp.o.
        # Bind to the original member's exact basename; no duplicate provider.
        found = [member for member in members
                 if Path(member).name in (unit + ".o", unit + ".obj")]
        if len(found) != 1 or Path(found[0]).name != found[0]:
            raise RuntimeError(f"Cannot identify one original {unit} archive member: {found}")
        member = found[0]
        obj = objects / member
        old = sha_bytes(invoke([ar, "p", archive, member], capture=True))
        invoke([
            clangxx, *flags, "-std=c++17", "-fPIC", "-O2",
            "-UNDEBUG" if assertions else "-DNDEBUG",
            "-DLLVM_GDCC_EMBEDDED=1", f"-I{include}", f"-I{config_include}",
            "-c", source / "llvm/lib/Support" / unit, "-o", obj,
        ])
        new = sha_file(obj)
        if old == new:
            raise RuntimeError(f"Unexpected identical old and patched object for {member}")
        invoke([ar, "d", patched_archive, member])
        invoke([ar, "rcs", patched_archive, obj])
        extracted = sha_bytes(invoke([ar, "p", patched_archive, member], capture=True))
        if extracted != new:
            raise RuntimeError(f"Replaced {member} does not match compiled object")
        print(f"Patched archive verified: {member}: {old} -> {new}", flush=True)
        member_records.append({"translation_unit": unit, "member": member,
                               "original_sha256": old, "patched_sha256": new})
    patched_members = answer([ar, "t", patched_archive]).splitlines()
    if sorted(members) != sorted(patched_members):
        raise RuntimeError("Archive member set changed rather than replacing originals")
    metadata = {
        "llvm_version": VERSION,
        "llvm_bin": str(llvm_bin),
        "assertions": assertions,
        "rtti": has_rtti,
        "llvm_config_cxxflags": flags,
        "private_config_header_origin": config_origin,
        "private_config_header_sha256": sha_file(config_include / "llvm/Config/config.h"),
        "sources": source_records,
        "patches": patch_records,
        "archive_original": str(archive),
        "archive_original_sha256": sha_file(archive),
        "archive_patched": str(patched_archive),
        "archive_patched_sha256": sha_file(patched_archive),
        "replaced_members": member_records,
        "archive_member_count": len(members),
    }
    report = out / "metadata.json"
    report.write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metadata, indent=2), flush=True)
    print(f"Patched LLVM Support archive ready: {patched_archive}", flush=True)


if __name__ == "__main__":
    main()
