"""Dependency-free APK archive and native ABI inspector.

This is a static preflight tool. It does not claim that an APK can run.
"""
from __future__ import annotations

import argparse
import json
import struct
import sys
import zipfile
from collections import Counter
from pathlib import PurePosixPath
from typing import Any

from apksimx.elf import inspect_elf
from apksimx.axml import AxmlError, parse_binary_manifest

ABI_MACHINES = {
    "armeabi-v7a": (40, "ELF32"),
    "arm64-v8a": (183, "ELF64"),
    "x86": (3, "ELF32"),
    "x86_64": (62, "ELF64"),
}
MACHINE_NAMES = {machine: abi for abi, (machine, _) in ABI_MACHINES.items()}


class ApkInspectionError(Exception):
    """Raised when the input is not a readable APK archive."""


def inspect_elf_header(data: bytes) -> dict[str, Any]:
    """Read enough of an ELF header to identify class, byte order and machine."""
    if len(data) < 20 or data[:4] != b"\x7fELF":
        raise ValueError("not a valid ELF header")
    elf_class = data[4]
    encoding = data[5]
    if elf_class not in (1, 2):
        raise ValueError(f"unsupported ELF class: {elf_class}")
    if encoding not in (1, 2):
        raise ValueError(f"unsupported ELF byte order: {encoding}")
    endian = "<" if encoding == 1 else ">"
    machine = struct.unpack(endian + "H", data[18:20])[0]
    return {
        "class": "ELF32" if elf_class == 1 else "ELF64",
        "byte_order": "little" if encoding == 1 else "big",
        "machine": machine,
        "abi": MACHINE_NAMES.get(machine, "unknown"),
    }


def build_native_dependency_graph(native_libraries: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Resolve DT_NEEDED edges against libraries packaged for the same APK ABI.

    Dependencies not packaged in the APK are reported as external candidates;
    they may be Android system libraries and are not automatically classified
    as missing.
    """
    by_abi_and_name: dict[tuple[str, str], list[str]] = {}
    for item in native_libraries:
        key = (str(item.get("abi", "unknown")), PurePosixPath(str(item["path"])).name)
        by_abi_and_name.setdefault(key, []).append(str(item["path"]))

    graph = []
    for item in native_libraries:
        abi = str(item.get("abi", "unknown"))
        resolved = []
        external = []
        for dependency in item.get("needed_libraries", []):
            matches = by_abi_and_name.get((abi, dependency), [])
            if matches:
                resolved.extend(matches)
            else:
                external.append(dependency)
        graph.append({
            "path": item["path"],
            "abi": abi,
            "needed_libraries": list(item.get("needed_libraries", [])),
            "resolved_packaged_dependencies": sorted(set(resolved)),
            "external_dependency_candidates": sorted(set(external)),
            "dynamic_dependencies_inspected": bool(item.get("dynamic_dependencies_inspected")),
        })
    return graph


def inspect_apk(path: str, host_abi: str = "x86_64") -> dict[str, Any]:
    """Inspect APK ZIP structure, DEX count, native ABI and selected native libs."""
    if host_abi not in ABI_MACHINES:
        raise ValueError(f"unsupported host ABI: {host_abi}")

    try:
        archive = zipfile.ZipFile(path)
    except (OSError, zipfile.BadZipFile) as exc:
        raise ApkInspectionError(f"cannot read APK ZIP: {exc}") from exc

    with archive:
        bad_member = archive.testzip()
        if bad_member:
            raise ApkInspectionError(f"corrupt ZIP member: {bad_member}")

        names = archive.namelist()
        dex_files = sorted(
            name for name in names
            if PurePosixPath(name).name.startswith("classes")
            and PurePosixPath(name).suffix == ".dex"
        )
        native_entries = sorted(
            name for name in names
            if name.startswith("lib/") and name.endswith(".so")
        )
        abi_counts: Counter[str] = Counter()
        native_libraries: list[dict[str, Any]] = []
        malformed_native: list[str] = []

        for name in native_entries:
            parts = name.split("/")
            abi = parts[1] if len(parts) >= 3 else "unknown"
            abi_counts[abi] += 1
            try:
                header = inspect_elf(archive.read(name))
                native_libraries.append({"path": name, **header})
            except (ValueError, OSError, struct.error, IndexError):
                malformed_native.append(name)

        present_abis = sorted(abi_counts)
        host_machine, host_class = ABI_MACHINES[host_abi]
        host_native_count = sum(
            1 for item in native_libraries
            if item["machine"] == host_machine and item["class"] == host_class
        )

        findings: list[dict[str, str]] = []
        if native_entries and host_native_count == 0:
            findings.append({
                "severity": "likely_blocker",
                "code": "native_abi_mismatch",
                "message": (
                    f"No valid {host_abi} native libraries were found; "
                    f"APK contains: {', '.join(present_abis) or 'unidentified ABI'}."
                ),
            })
        if malformed_native:
            findings.append({
                "severity": "warning",
                "code": "invalid_elf",
                "message": f"{len(malformed_native)} native library entries have invalid ELF headers.",
            })
        if not native_entries:
            findings.append({
                "severity": "info",
                "code": "no_native_libraries",
                "message": "No packaged .so files were found; dynamic downloads or splits may still exist.",
            })

        mmkv = [n for n in native_entries if "mmkv" in PurePosixPath(n).name.lower()]
        tinker = [n for n in native_entries if "tinker" in n.lower()]

        manifest_report = None
        manifest_errors = []
        if "AndroidManifest.xml" in names:
            try:
                resources_arsc = archive.read("resources.arsc") if "resources.arsc" in names else None
                manifest_report = parse_binary_manifest(
                    archive.read("AndroidManifest.xml"),
                    resources_arsc=resources_arsc,
                )
            except (AxmlError, UnicodeError) as exc:
                manifest_errors.append(str(exc))
        else:
            manifest_errors.append("AndroidManifest.xml is missing")

        native_dependency_graph = build_native_dependency_graph(native_libraries)

        return {
            "schema_version": 1,
            "input": path,
            "host_abi": host_abi,
            "apk": {
                "size_bytes": __import__("os").path.getsize(path),
                "dex_count": len(dex_files),
                "dex_files": dex_files,
                "native_library_count": len(native_entries),
                "abis": present_abis,
                "abi_library_counts": dict(sorted(abi_counts.items())),
                "native_libraries": native_libraries,
                "malformed_native_libraries": malformed_native,
                "mmkv_libraries": mmkv,
                "tinker_related_libraries": tinker,
            },
            "native_dependency_graph": native_dependency_graph,
            "manifest": manifest_report,
            "manifest_errors": manifest_errors,
            "findings": findings,
            "limitations": [
                "Static inspection does not prove runtime compatibility.",
                "Manifest metadata is extracted from Android binary XML; unsupported chunk types are ignored.",
                "String-valued process references are resolved from resources.arsc when present; complex, sparse and offset16 resource entries are not resolved.",
                "DT_NEEDED dependencies, JNI calls, dynamic loading and split delivery are not fully resolved.",
                "An ABI match does not imply Android framework or device-service compatibility.",
            ],
        }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Static APK ABI and native-library preflight")
    parser.add_argument("apk", help="path to APK file")
    parser.add_argument("--host-abi", default="x86_64", choices=sorted(ABI_MACHINES))
    parser.add_argument("--json", action="store_true", help="emit JSON (default)")
    parser.add_argument("--fail-on-blocker", action="store_true", help="exit 2 for likely blockers")
    args = parser.parse_args(argv)
    try:
        result = inspect_apk(args.apk, args.host_abi)
    except (ApkInspectionError, ValueError) as exc:
        print(json.dumps({"error": str(exc)}, ensure_ascii=False), file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.fail_on_blocker and any(f["severity"] == "likely_blocker" for f in result["findings"]):
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
