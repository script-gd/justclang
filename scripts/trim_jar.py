#!/usr/bin/env python3
"""Keep one host's native stream in a JustClang distribution JAR."""

import argparse
import hashlib
import json
from pathlib import Path
import tempfile
import zipfile

from package import (
    BUNDLE_INDEX, HOSTS, RESOURCE_ENTRIES, RESOURCE_INDEX, RESOURCE_STREAM,
    SHA, bundle_entry, copy_zip_entry, digest_file, native_entry, native_name, verify_zip, write_entry,
)


def checked_record(fields, offset):
    size, sha, compressed_size, compressed_sha = fields[offset:offset + 4]
    if (not size.isascii() or not size.isdecimal() or not compressed_size.isascii()
            or not compressed_size.isdecimal() or int(compressed_size) <= 0
            or not SHA.fullmatch(sha) or not SHA.fullmatch(compressed_sha)):
        raise ValueError(f"invalid bundle stream record: {fields}")


def read_index(archive):
    lines = archive.read(BUNDLE_INDEX).decode("utf-8").splitlines()
    if not lines or lines[0] != "justclang-bundle\t1":
        raise ValueError("unsupported JustClang bundle schema")
    natives = {}
    resource = None
    for line in lines[1:]:
        fields = line.split("\t")
        if fields[0] == "native" and len(fields) == 7:
            host, name = fields[1:3]
            if host not in HOSTS or host in natives:
                raise ValueError(f"unknown or repeated JustClang host: {host}")
            native_name(host, name)
            checked_record(fields, 3)
            natives[host] = fields
        elif fields[0] == "resources" and len(fields) == 6 and resource is None:
            checked_record(fields, 1)
            if not SHA.fullmatch(fields[5]):
                raise ValueError("invalid JustClang resource index hash")
            resource = fields
        else:
            raise ValueError(f"invalid JustClang bundle index: {line!r}")
    if not natives:
        raise ValueError("bundle index names no host natives")
    expected_entries = {BUNDLE_INDEX, *(native_entry(host, fields[2]) for host, fields in natives.items())}
    if resource:
        expected_entries.update(RESOURCE_ENTRIES)
    actual_entries = {entry for entry in archive.namelist() if bundle_entry(entry)}
    if expected_entries != actual_entries:
        raise ValueError("bundle entries and index differ")
    return natives, resource


def verify_stream(archive, entry, size, sha):
    info = archive.getinfo(entry)
    with archive.open(info) as stream:
        hashed = hashlib.file_digest(stream, "sha256").hexdigest()
    if info.compress_type != zipfile.ZIP_STORED or info.file_size != int(size) or hashed != sha:
        raise ValueError(f"stored XZ stream failed verification: {entry}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--host", choices=HOSTS)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--list", action="store_true", help="print the hosts and resource status without trimming")
    parser.add_argument("--without-resources", action="store_true",
                        help="omit the shared six-target kit for callers supplying external headers and libraries")
    args = parser.parse_args()
    if args.list:
        if args.host or args.out or args.without_resources:
            parser.error("--list accepts only --jar")
    elif not args.host or not args.out:
        parser.error("specify --host and --out, or --list")

    with zipfile.ZipFile(args.jar) as source:
        if len(source.namelist()) != len(set(source.namelist())):
            raise ValueError("duplicate entries in source JAR")
        natives, resource = read_index(source)
        if args.list:
            print(json.dumps({"hosts": sorted(natives), "cross_resources": resource is not None}))
            return
        host = args.host
        if host not in natives:
            raise ValueError(f"input JAR does not contain a native library for {host}")
        output = args.out.resolve()
        if output.exists():
            raise FileExistsError(output)
        output.parent.mkdir(parents=True, exist_ok=True)
        kept = natives[host]
        native = native_entry(host, kept[2])
        keep_resources = resource is not None and not args.without_resources
        retain = {native}
        index = ["justclang-bundle\t1", "\t".join(kept)]
        if keep_resources:
            retain.update(RESOURCE_ENTRIES)
            index.append("\t".join(resource))

        with tempfile.TemporaryDirectory(prefix=".justclang-trim-", dir=output.parent) as scratch:
            temporary = Path(scratch) / output.name
            with zipfile.ZipFile(temporary, "w") as dest:
                for info in source.infolist():
                    if info.filename == BUNDLE_INDEX:
                        write_entry(dest, BUNDLE_INDEX, data=("\n".join(index) + "\n").encode("utf-8"))
                    elif not bundle_entry(info.filename) or info.filename in retain:
                        copy_zip_entry(source, info, dest)
            verify_zip(temporary)
            with zipfile.ZipFile(temporary) as dest:
                new_native, new_resource = read_index(dest)
                if new_native != {host: kept} or new_resource != (resource if keep_resources else None):
                    raise ValueError("trimmed bundle index differs from requested entries")
                verify_stream(dest, native, kept[5], kept[6])
                if keep_resources:
                    verify_stream(dest, RESOURCE_STREAM, resource[3], resource[4])
                    if hashlib.sha256(dest.read(RESOURCE_INDEX)).hexdigest() != resource[5]:
                        raise ValueError("trimmed resource index hash mismatch")
            temporary.rename(output)
    print(f"{output}: {output.stat().st_size} bytes, sha256 {digest_file(output)}", flush=True)


if __name__ == "__main__":
    main()
