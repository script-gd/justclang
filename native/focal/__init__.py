# SPDX-License-Identifier: LGPL-3.0-only
"""Ubuntu 20.04 build sysroot and runtime check for the Linux JNI library."""

import os
from pathlib import Path

from build_patched_support import invoke, sha_file

# Packages from focal-updates/main. Keep the bootstrap compiler on the host.
TARGETS = {
    "linux-x64": ("amd64", "x86_64-linux-gnu", "https://archive.ubuntu.com/ubuntu"),
    "linux-arm64": ("arm64", "aarch64-linux-gnu", "https://ports.ubuntu.com/ubuntu-ports"),
}


def prepare(host: str, work: Path) -> Path:
    arch, _, mirror = TARGETS[host]
    sysroot = work / "focal"
    sysroot.mkdir()
    packages = Path(__file__).with_name(arch + ".sha256")
    for line in packages.read_text(encoding="ascii").splitlines():
        digest, path = line.split()
        archive = work / Path(path).name
        invoke(["curl", "-fsSL", "--retry", "3", "-o", archive, f"{mirror}/{path}"])
        if sha_file(archive) != digest:
            raise RuntimeError(f"Ubuntu package checksum mismatch: {archive.name}")
        invoke(["dpkg-deb", "-x", archive, sysroot])

    # Absolute symlinks such as libpthread.so would select the runner's libc.
    for link in sysroot.rglob("*"):
        if link.is_symlink() and (target := link.readlink()).is_absolute():
            link.unlink()
            link.symlink_to(os.path.relpath(sysroot / target.relative_to("/"), link.parent))
    return sysroot


def check_load(host: str, sysroot: Path, toolbin: Path, library: Path) -> None:
    """Resolve every import using Focal's own loader, libc and C++ runtime."""
    _, triple, _ = TARGETS[host]
    probe = sysroot.parent / "check-load"
    invoke([toolbin / "clang", f"--sysroot={sysroot}", f"--gcc-toolchain={sysroot}/usr",
            f"-fuse-ld={toolbin / 'ld.lld'}", Path(__file__).with_name("check_load.c"),
            "-ldl", "-o", probe])
    lib = sysroot / "lib" / triple
    usr_lib = sysroot / "usr/lib" / triple
    invoke([lib / "ld-2.31.so", "--inhibit-cache", "--library-path", f"{lib}:{usr_lib}",
            probe, library])
