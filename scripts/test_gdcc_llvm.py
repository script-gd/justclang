#!/usr/bin/env python3
"""Optimize the pinned GDCC fixture through Java and load its Linux build in Godot."""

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


ROOT = Path(__file__).resolve().parent.parent
PROBE_COMMIT = "0c50d7641fc24b8e030f36ac625aa3115dc84a16"
PROBE_SHA256 = "2a94040e940f3ec977e7ee115272b2d821e06b6c58016c5bc7e5d1b5643d3e9a"
TARGETS = {
    "linux-x64": ("x86_64-linux-gnu.2.17", "so"),
    "linux-arm64": ("aarch64-linux-gnu.2.17", "so"),
    "macos-x64": ("x86_64-macos", "dylib"),
    "macos-arm64": ("aarch64-macos", "dylib"),
    "windows-x64": ("x86_64-windows-gnu", "dll"),
    "windows-arm64": ("aarch64-windows-gnu", "dll"),
}


def verify_sha256(path: Path, expected: str) -> None:
    with path.open("rb") as source:
        actual = hashlib.file_digest(source, "sha256").hexdigest()
    if actual != expected:
        raise ValueError(f"Unexpected SHA-256 for {path}: {actual}")


def prepare_probe(archive: Path | None, work: Path) -> Path:
    if archive is None:
        archive = work / "probe-env.tar.gz"
        url = f"https://codeload.github.com/script-gd/probe-env/tar.gz/{PROBE_COMMIT}"
        subprocess.run(["curl", "--fail", "--location", "--retry", "3", "--connect-timeout", "30",
                        "--max-time", "120", url, "--output", str(archive)], check=True, timeout=550)
    verify_sha256(archive, PROBE_SHA256)
    with tarfile.open(archive) as source:
        source.extractall(work, filter="data")
    probe = work / f"probe-env-{PROBE_COMMIT}"
    # Reuse the fixture's own COFF compatibility copy. The GDCC inputs for the other targets
    # come directly from the pinned generated sources.
    subprocess.run([sys.executable, str(probe / "probes/clang_zig_prepare_win_arm64_fixture.py"),
                    "--fixture", str(probe / "fixture"), "--out", str(work / "windows-arm64-fixture")],
                   check=True, timeout=30)
    return probe


def readobj_path(path: str | None) -> str:
    names = (path,) if path else ("llvm-readobj-22", "llvm-readobj", "llvm-readobj-21",
                                  "llvm-readobj-20", "llvm-readobj-19", "llvm-readobj-18")
    for name in names:
        if executable := shutil.which(name):
            return str(Path(executable).resolve())
    raise ValueError("Install llvm-readobj or select its executable with --llvm-readobj")


def run_logged(command: list[str], log: Path, *, env=None, timeout: int = 180) -> str:
    with log.open("w", encoding="utf-8") as output:
        result = subprocess.run(command, stdout=output, stderr=subprocess.STDOUT,
                                env=env, timeout=timeout, check=False)
    output = log.read_text(encoding="utf-8", errors="replace")
    print(output, end="", flush=True)
    if result.returncode:
        raise ValueError(f"{command[0]} exited with status {result.returncode}; see {log}")
    return output


def verify_libraries(probe: Path, output: Path, readobj: str) -> Path:
    inspector = probe / "probe-zig-clang/verify.py"
    for target, (triple, suffix) in TARGETS.items():
        library = output / target / f"libgdcc_probe.{suffix}"
        report = run_logged([sys.executable, str(inspector), "--library", str(library), "--target", triple,
                             "--symbol", "gdextension_entry", "--llvm-readobj", readobj],
                            library.parent / "verification.log", timeout=75)
        if json.loads(report).get("status") != "passed":
            raise ValueError(f"Unexpected binary verification result for {target}")
        (library.parent / "verification.json").write_text(report, encoding="utf-8")
    return output / "linux-x64/libgdcc_probe.so"


def verify_godot(probe: Path, library: Path, work: Path, archive: Path | None) -> None:
    sys.path.insert(0, str(probe / "probe-zig-clang"))
    import run_godot as fixture

    work.mkdir()
    project = fixture.prepare_project(probe / "godot", library, work, "linux")
    if archive is None:
        engine = fixture.get_godot("linux", "x86_64", work)
    else:
        filename, expected = fixture.ASSETS[("linux", "x86_64")]
        verify_sha256(archive, expected)
        engine = work / filename.removesuffix(".zip")
        with zipfile.ZipFile(archive) as payload, payload.open(engine.name) as source, engine.open("wb") as binary:
            shutil.copyfileobj(source, binary)
        engine.chmod(0o755)

    env = os.environ.copy()
    for variable, directory in (("XDG_DATA_HOME", "data"), ("XDG_CACHE_HOME", "cache"),
                                ("XDG_CONFIG_HOME", "config"), ("TMPDIR", "tmp")):
        path = work / directory
        path.mkdir()
        env[variable] = str(path)
    version = run_logged([str(engine), "--version"], work / "version.log", env=env, timeout=30).strip()
    if "4.5.2.stable" not in version:
        raise ValueError(f"Unexpected Godot version: {version}")
    report = run_logged([str(engine), "--headless", "--path", str(project), "--script", "run.gd"],
                        work / "godot.log", env=env)
    missing = set(fixture.EXPECTED) - {line.strip() for line in report.splitlines()}
    if missing:
        raise ValueError(f"Missing GDCC runtime markers: {', '.join(sorted(missing))}")
    (work / "result.json").write_text(json.dumps({"godot": version, "library": str(library),
                                                   "markers": fixture.EXPECTED}, indent=2) + "\n",
                                      encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="Built JustClang fat JAR")
    parser.add_argument("--work", type=Path, required=True, help="Directory for per-run evidence")
    parser.add_argument("--llvm-readobj", help="Path to a cross-format llvm-readobj executable")
    parser.add_argument("--java", default="java", help="Java 25 executable")
    parser.add_argument("--probe-archive", type=Path, help="Use the pinned probe-env archive already on disk")
    parser.add_argument("--godot-archive", type=Path, help="Use the pinned Godot asset already on disk")
    parser.add_argument("--classes", type=Path, help="Use local Java classes ahead of the resource JAR")
    parser.add_argument("--native-library", type=Path, help="Use a locally built JNI library in place of the bundled one")
    args = parser.parse_args()
    if platform.system() != "Linux" or platform.machine().lower() not in ("x86_64", "amd64"):
        parser.error("This suite runs the GDCC fixture in Godot on a Linux x64 host")

    readobj = readobj_path(args.llvm_readobj)
    args.work.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=args.work.resolve()))
    print(f"GDCC LLVM test evidence: {work}", flush=True)
    probe = prepare_probe(args.probe_archive, work)
    output = work / "output"
    jar = args.jar.resolve(strict=True)
    classpath = str(jar) if args.classes is None else os.pathsep.join((str(args.classes.resolve(strict=True)), str(jar)))
    java_tmp = work / "java-tmp"
    java_tmp.mkdir()
    command = [args.java, "--enable-native-access=ALL-UNNAMED", f"-Djava.io.tmpdir={java_tmp}", "--class-path", classpath,
               str(ROOT / "src/integrationTest/java/GdccLlvmE2e.java"), str(probe), str(work)]
    if args.native_library is not None:
        command.append(str(args.native_library.resolve(strict=True)))
    run_logged(command, work / "compile.log", timeout=1200)
    library = verify_libraries(probe, output, readobj)
    marker = run_logged([str(output / "linux-x64/gdcc-ir-check")], work / "standalone.log", timeout=60)
    if "GDCC_IR_EXEC_PASS::value=42" not in marker.splitlines():
        raise ValueError("Missing standalone GDCC LLVM execution marker")
    verify_godot(probe, library, work / "godot", args.godot_archive)
    print("GDCC LLVM E2E passed for six binaries and Linux x64 runtime", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        raise SystemExit(f"GDCC LLVM E2E failed: {error}") from error
