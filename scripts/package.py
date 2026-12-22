#!/usr/bin/env python3
"""Package the six source-built JustClang native libraries and the shared resource kit."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import struct
import subprocess
import tempfile
import zipfile


PREFIX = "META-INF/justclang/"
BUNDLE_INDEX = PREFIX + "bundle.index"
RESOURCE_INDEX = PREFIX + "resources.index"
RESOURCE_MANIFEST = PREFIX + "resources.json"
RESOURCE_STREAM = PREFIX + "resources.xz"
RESOURCE_ENTRIES = (RESOURCE_INDEX, RESOURCE_MANIFEST, RESOURCE_STREAM)
NATIVE_PREFIX = PREFIX + "native/"
HOSTS = ("linux-x64", "linux-arm64", "macos-x64", "macos-arm64", "windows-x64", "windows-arm64")
SHA = re.compile(r"[0-9a-f]{64}\Z")
SEGMENT = re.compile(r"[-+.A-Za-z0-9_@]+\Z")
WINDOWS_RESERVED = re.compile(r"(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?\Z")
NATIVE_SUFFIX = {"linux": ".so", "macos": ".dylib", "windows": ".dll"}
BUFFER_SIZE = 1024 * 1024
DICTIONARIES = ("32MiB", "64MiB", "128MiB", "256MiB")


def digest_file(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def portable_path(value):
    if not isinstance(value, str) or not value:
        raise ValueError(f"invalid relative path: {value!r}")
    for part in value.split("/"):
        if not SEGMENT.fullmatch(part) or part.endswith(".") or WINDOWS_RESERVED.fullmatch(part):
            raise ValueError(f"invalid portable path: {value!r}")
    return value


def native_name(host, name):
    if "/" in portable_path(name) or not name.endswith(NATIVE_SUFFIX[host.split("-")[0]]):
        raise ValueError(f"unexpected library name for {host}: {name}")
    return name


def check_native_format(path, host):
    system, arch = host.split("-")
    with path.open("rb") as source:
        header = source.read(64)
        if system == "linux" and header[:6] == b"\x7fELF\x02\x01":
            expected = (3, 62 if arch == "x64" else 183)
            valid = struct.unpack_from("<HH", header, 16) == expected
        elif system == "macos" and header[:4] == b"\xcf\xfa\xed\xfe":
            machine, _, filetype = struct.unpack_from("<III", header, 4)
            valid = filetype == 6 and machine == (0x01000007 if arch == "x64" else 0x0100000C)
        elif system == "windows" and header[:2] == b"MZ":
            source.seek(struct.unpack_from("<I", header, 60)[0])
            pe = source.read(26)
            machine = struct.unpack_from("<H", pe, 4)[0]
            flags, magic = struct.unpack_from("<HH", pe, 22)
            valid = (pe[:4] == b"PE\0\0" and flags & 0x2000 and magic == 0x20B
                     and machine == (0x8664 if arch == "x64" else 0xAA64))
        else:
            valid = False
    if not valid:
        raise ValueError(f"incorrect shared-library format or architecture for {host}: {path}")


def load_native(root, host):
    directory = root / host
    meta = json.loads((directory / "metadata.json").read_text(encoding="utf-8-sig"))
    if meta.get("host") != host or meta.get("status") != "built":
        raise ValueError(f"unexpected build metadata in {directory}")
    if (meta.get("llvm_version"), meta.get("opt"), meta.get("lto")) != ("22.1.8", "Os", "thin"):
        raise ValueError(f"expected LLVM 22.1.8 -Os/ThinLTO native binary for {host}")
    for flag in ("actual_objects_verified", "only_system_dependencies"):
        if meta.get(flag) is not True:
            raise ValueError(f"{host} native artifact lacks {flag} evidence")
    if host.startswith("linux-") and meta.get("ubuntu_20_04_load_verified") is not True:
        raise ValueError(f"{host} native artifact lacks Ubuntu 20.04 load verification")
    file = directory / native_name(host, meta["native_lib"])
    size = file.stat().st_size
    sha = digest_file(file)
    if size != meta.get("stripped_bytes") or sha != meta.get("stripped_sha256"):
        raise ValueError(f"{host} stripped native hash or size does not match the build metadata")
    check_native_format(file, host)
    return file, size, sha


def stage_resources(original, output):
    with zipfile.ZipFile(original) as archive:
        names = set(archive.namelist())
        if len(names) != len(archive.namelist()):
            raise ValueError("duplicate resource ZIP entry")
        manifest = archive.read("manifest.json")
        content = json.loads(manifest)
        if content.get("schema") != 1 or content.get("payload_layout", "files/<sha256>") != "files/<sha256>":
            raise ValueError("unsupported resource manifest schema")
        versions = content["versions"]
        if (versions.get("clang"), versions.get("zig")) != ("22.1.8", "0.15.2"):
            raise ValueError("resources must pin clang 22.1.8 and Zig 0.15.2")
        paths, includes = content["file_map"], content["target_include_directories"]
        if not paths or set(includes) != set(HOSTS):
            raise ValueError("expected a full six-target shared resource kit")
        indexed_targets = {host: set() for host in HOSTS}
        lower_paths = set()
        clang_headers = False
        for path, sha in paths.items():
            portable_path(path)
            if not isinstance(sha, str) or not SHA.fullmatch(sha) or path.lower() in lower_paths:
                raise ValueError(f"invalid resource hash or path collision: {path}")
            lower_paths.add(path.lower())
            if path.startswith("clang/include/"):
                clang_headers = True
                continue
            parts = path.split("/")
            if (len(parts) < 5 or parts[0] != "targets" or parts[1] not in HOSTS
                    or parts[2] != "pack" or parts[3] not in ("include", "runtime")):
                raise ValueError(f"unknown resource path: {path}")
            indexed_targets[parts[1]].add(path)
        if not clang_headers:
            raise ValueError("missing clang builtin headers")
        blobs = sorted(set(paths.values()))
        upstream_licenses = {name.removeprefix("licenses/"): archive.read(name)
                             for name in sorted(names) if name.startswith("licenses/") and not name.endswith("/")}
        if names != {"manifest.json", *("files/" + sha for sha in blobs),
                     *("licenses/" + name for name in upstream_licenses)}:
            raise ValueError("resource ZIP entries do not match the manifest")
        lines = ["justclang-resources\t1"]
        size = 0
        digest = hashlib.sha256()
        with output.open("wb") as dest:
            for sha in blobs:
                name = "files/" + sha
                info = archive.getinfo(name)
                blob_digest = hashlib.sha256()
                with archive.open(info) as source:
                    while data := source.read(BUFFER_SIZE):
                        digest.update(data)
                        blob_digest.update(data)
                        dest.write(data)
                if blob_digest.hexdigest() != sha:
                    raise ValueError(f"resource blob integrity mismatch: {name}")
                lines.append(f"blob\t{sha}\t{info.file_size}")
                size += info.file_size
        lines.extend(f"file\t{path}\t{sha}" for path, sha in sorted(paths.items()))
        for host, directories in sorted(includes.items()):
            if not isinstance(directories, list) or not directories or len(set(directories)) != len(directories):
                raise ValueError(f"invalid include directories for {host}")
            target_paths = indexed_targets[host]
            prefix = f"targets/{host}/"
            if not any(path.startswith(prefix + "pack/runtime/") for path in target_paths):
                raise ValueError(f"missing runtime resources for {host}")
            for directory in directories:
                portable_path(directory)
                if not directory.startswith("pack/include/") or not any(
                        path.startswith(prefix + directory + "/") for path in target_paths):
                    raise ValueError(f"unpopulated include path for {host}: {directory}")
                lines.append(f"include\t{host}\t{directory}")
        append_profiles(lines, content.get("target_profiles"))
    return manifest, ("\n".join(lines) + "\n").encode("utf-8"), size, digest.hexdigest(), upstream_licenses


def append_profiles(lines, profiles):
    if profiles is None:
        return
    if not isinstance(profiles, dict) or set(profiles) != set(HOSTS):
        raise ValueError("target profiles must cover all six resource targets")
    for host, profile in sorted(profiles.items()):
        triple, flavor = profile["clang_target"], profile["linker_flavor"]
        if not SEGMENT.fullmatch(triple) or flavor not in ("gnu", "link", "darwin"):
            raise ValueError(f"invalid target profile for {host}")
        lines.append(f"profile\t{host}\ttriple\t{triple}")
        lines.append(f"profile\t{host}\tflavor\t{flavor}")
        for field, group in (("compile_args", "compile"), ("shared_link_args", "shared"),
                             ("executable_link_args", "executable")):
            flags = profile.get(field, [])
            if not isinstance(flags, list) or (group != "executable" and not flags):
                raise ValueError(f"invalid {field} profile for {host}")
            for flag in flags:
                if not isinstance(flag, str) or not flag or any(c in flag for c in "\0\n\r"):
                    raise ValueError(f"invalid {field} argument for {host}: {flag!r}")
                encoded = base64.b64encode(flag.encode("utf-8")).decode("ascii")
                lines.append(f"profile\t{host}\t{group}\t{encoded}")


@dataclass(frozen=True)
class Payload:
    file: Path
    size: int
    sha256: str
    compressed_size: int
    compressed_sha256: str

    def fields(self):
        return f"{self.size}\t{self.sha256}\t{self.compressed_size}\t{self.compressed_sha256}"


def compress(source, output, size, sha, dictionary, executable):
    env = {k: v for k, v in os.environ.items() if k not in ("XZ_DEFAULTS", "XZ_OPT")}
    with output.open("wb") as dest:
        subprocess.run([executable, "-T1", "--check=crc64", f"--lzma2=preset=9e,dict={dictionary}",
                        "-c", "--", str(source)], stdout=dest, check=True, env=env)
    with subprocess.Popen([executable, "-dc", "--", str(output)], stdout=subprocess.PIPE, env=env) as decoder:
        read_size = 0
        hashed = hashlib.sha256()
        while data := decoder.stdout.read(BUFFER_SIZE):
            hashed.update(data)
            read_size += len(data)
        if decoder.wait() or read_size != size or hashed.hexdigest() != sha:
            raise ValueError(f"XZ round-trip verification failed: {source}")
    result = Payload(output, size, sha, output.stat().st_size, digest_file(output))
    print(f"{source.name}: {size} → {result.compressed_size} bytes", flush=True)
    return result


def write_entry(output, name, *, file=None, data=None, stored=False):
    info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
    info.create_system = 3
    info.external_attr = (stat.S_IFREG | 0o644) << 16
    info.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
    if file is None:
        info.file_size = len(data)
        output.writestr(info, data)
    else:
        info.file_size = file.stat().st_size
        with file.open("rb") as source, output.open(info, "w") as dest:
            shutil.copyfileobj(source, dest, BUFFER_SIZE)


def copy_zip_entry(source, info, archive):
    copy = zipfile.ZipInfo(info.filename, date_time=info.date_time)
    copy.file_size = info.file_size
    copy.compress_type = info.compress_type
    copy.external_attr = info.external_attr
    copy.create_system = info.create_system
    with source.open(info) as reader, archive.open(copy, "w") as dest:
        shutil.copyfileobj(reader, dest, BUFFER_SIZE)


def verify_zip(path):
    with zipfile.ZipFile(path) as archive:
        if len(archive.namelist()) != len(set(archive.namelist())):
            raise ValueError(f"duplicate ZIP entries in {path}")
        if bad := archive.testzip():
            raise ValueError(f"CRC verification failed for {bad} in {path}")


def native_entry(host, name):
    return f"{NATIVE_PREFIX}{host}/{name}.xz"


def bundle_entry(name):
    return name == BUNDLE_INDEX or name in RESOURCE_ENTRIES or name.startswith(NATIVE_PREFIX)


def copy_base(source, output):
    if len(source.namelist()) != len(set(source.namelist())):
        raise ValueError("duplicate entries in base JAR")
    for info in source.infolist():
        if bundle_entry(info.filename):
            raise ValueError(f"base JAR contains a bundle entry: {info.filename}")
        upper = info.filename.upper()
        if upper.startswith("META-INF/") and upper.endswith((".SF", ".RSA", ".DSA", ".EC")):
            raise ValueError("base JAR must be unsigned")
        copy_zip_entry(source, info, output)


def add_licenses(output, inputs, upstream):
    entries = {portable_path(name): data for name, data in upstream.items()}
    for root in inputs:
        files = sorted(p for p in root.rglob("*") if p.is_file()) if root.is_dir() else [root]
        for path in files:
            name = portable_path(path.relative_to(root).as_posix() if root.is_dir() else root.name)
            data = path.read_bytes()
            if name in entries and entries[name] != data:
                raise ValueError(f"conflicting resource license notice: {name}")
            entries[name] = data
    for name, data in sorted(entries.items()):
        full_name = "META-INF/licenses/justclang-resources/" + name
        if full_name in output.namelist():
            raise ValueError(f"base JAR already includes resource license notice: {full_name}")
        write_entry(output, full_name, data=data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-jar", "--jar", type=Path, required=True)
    parser.add_argument("--native-root", type=Path, required=True)
    parser.add_argument("--resources", "--resource-zip", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--replace", action="store_true", help="replace the exact output JAR and its size/checksum records")
    parser.add_argument("--license", type=Path, action="append", default=[])
    parser.add_argument("--xz", default="xz")
    parser.add_argument("--xz-dictionary", choices=DICTIONARIES, default="64MiB")
    parser.add_argument("--workers", type=int, choices=range(1, len(HOSTS) + 2), default=2)
    args = parser.parse_args()

    output = args.out.resolve()
    report_paths = [Path(str(output) + ".summary.json"), Path(str(output) + ".sha256")]
    for path in [output, *report_paths]:
        if path.exists() and not args.replace:
            raise FileExistsError(path)
    output.parent.mkdir(parents=True, exist_ok=True)
    native = {host: load_native(args.native_root, host) for host in HOSTS}
    with tempfile.TemporaryDirectory(prefix=".justclang-pack-", dir=output.parent) as scratch:
        stage = Path(scratch)
        raw_resources = stage / "resources"
        manifest, resource_index, resource_size, resource_sha, upstream_licenses = stage_resources(
            args.resources, raw_resources)
        with ThreadPoolExecutor(max_workers=args.workers) as pool:
            futures = {host: pool.submit(compress, src, stage / (host + ".xz"), size, sha,
                                         args.xz_dictionary, args.xz)
                       for host, (src, size, sha) in native.items()}
            resources = pool.submit(compress, raw_resources, stage / "resources.xz", resource_size,
                                    resource_sha, args.xz_dictionary, args.xz)
            compressed = {host: future.result() for host, future in futures.items()}
            resources = resources.result()
        bundle_lines = ["justclang-bundle\t1"]
        bundle_lines.extend(f"native\t{host}\t{native[host][0].name}\t{obj.fields()}"
                            for host, obj in compressed.items())
        resource_index_sha = hashlib.sha256(resource_index).hexdigest()
        bundle_lines.append(f"resources\t{resources.fields()}\t{resource_index_sha}")
        intermediate = stage / output.name
        with zipfile.ZipFile(args.base_jar) as source, zipfile.ZipFile(intermediate, "w") as archive:
            copy_base(source, archive)
            add_licenses(archive, args.license, upstream_licenses)
            write_entry(archive, BUNDLE_INDEX, data=("\n".join(bundle_lines) + "\n").encode("utf-8"))
            write_entry(archive, RESOURCE_INDEX, data=resource_index)
            write_entry(archive, RESOURCE_MANIFEST, data=manifest)
            write_entry(archive, RESOURCE_STREAM, file=resources.file, stored=True)
            for host, obj in compressed.items():
                write_entry(archive, native_entry(host, native[host][0].name), file=obj.file, stored=True)
        verify_zip(intermediate)
        result = {"bytes": intermediate.stat().st_size, "sha256": digest_file(intermediate),
                  "xz_preset": "9e", "xz_dictionary": args.xz_dictionary, "native": {}, "resources": {}}
        with zipfile.ZipFile(intermediate) as archive:
            for host, obj in [*compressed.items(), ("resources", resources)]:
                name = RESOURCE_STREAM if host == "resources" else native_entry(host, native[host][0].name)
                info = archive.getinfo(name)
                with archive.open(info) as stream:
                    compressed_sha = hashlib.file_digest(stream, "sha256").hexdigest()
                if (info.compress_type != zipfile.ZIP_STORED or info.file_size != obj.compressed_size
                        or compressed_sha != obj.compressed_sha256):
                    raise ValueError(f"JAR XZ entry failed byte verification: {name}")
                details = {"entry": name, "bytes": obj.size, "sha256": obj.sha256,
                           "xz_bytes": obj.compressed_size, "xz_sha256": obj.compressed_sha256}
                if host == "resources":
                    result["resources"] = details
                else:
                    result["native"][host] = details
        if args.replace:
            intermediate.replace(output)
        else:
            intermediate.rename(output)
    report_paths[0].write_text(json.dumps(result, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    report_paths[1].write_text(f"{result['sha256']}  {output.name}\n", encoding="utf-8")
    print(f"{output}: {result['bytes']} bytes ({result['bytes'] / 2**20:.4f} MiB)", flush=True)


if __name__ == "__main__":
    main()
