"""Dependency-free APK archive and native ABI inspector.

This is a static preflight tool. It does not claim that an APK can run.
"""
from __future__ import annotations

import argparse
import json
import re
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
DEX_MEMBER_RE = re.compile(r"^classes(?:[2-9]|[1-9][0-9]+)?\.dex$")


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
    """Resolve packaged ELF dependencies by ABI and SONAME, retaining ambiguity.

    A DT_NEEDED name can match either a packaged file's basename or its
    DT_SONAME. Multiple providers are reported as ambiguous rather than
    selecting an arbitrary library. Cycles and transitive packaged edges are
    exposed for diagnostics; external candidates are not called missing.
    """
    by_abi_and_name: dict[tuple[str, str], set[str]] = {}
    by_path = {str(item["path"]): item for item in native_libraries}
    for item in native_libraries:
        abi = str(item.get("abi", "unknown"))
        path = str(item["path"])
        names = {PurePosixPath(path).name}
        soname = item.get("soname")
        if isinstance(soname, str) and soname:
            names.add(soname)
        for name in names:
            by_abi_and_name.setdefault((abi, name), set()).add(path)

    adjacency: dict[str, list[str]] = {}
    direct_records: dict[str, list[dict[str, Any]]] = {}
    for item in native_libraries:
        path = str(item["path"])
        abi = str(item.get("abi", "unknown"))
        resolved: set[str] = set()
        records = []
        for dependency in item.get("needed_libraries", []):
            matches = sorted(by_abi_and_name.get((abi, str(dependency)), set()))
            if len(matches) == 1:
                status = "resolved"
                resolved.add(matches[0])
            elif len(matches) > 1:
                status = "ambiguous"
            else:
                status = "external_candidate"
            records.append({
                "library": str(dependency),
                "status": status,
                "packaged_matches": matches,
            })
        adjacency[path] = sorted(resolved)
        direct_records[path] = records

    def cycle_key(cycle: list[str]) -> tuple[str, ...]:
        ring = cycle[:-1]
        rotations = [tuple(ring[i:] + ring[:i]) for i in range(len(ring))]
        canonical = min(rotations) if rotations else tuple()
        return canonical + ((canonical[0],) if canonical else tuple())

    reports = []
    for item in native_libraries:
        path = str(item["path"])
        reachable: set[str] = set()
        cycles: set[tuple[str, ...]] = set()

        def walk(node: str, stack: list[str], visited: set[str]) -> None:
            for target in adjacency.get(node, []):
                if target in stack:
                    cycle = stack[stack.index(target):] + [target]
                    cycles.add(cycle_key(cycle))
                    continue
                reachable.add(target)
                if target not in visited:
                    visited.add(target)
                    walk(target, stack + [target], visited)

        walk(path, [path], {path})
        records = direct_records[path]
        reports.append({
            "path": path,
            "abi": str(item.get("abi", "unknown")),
            "soname": item.get("soname"),
            "rpath": item.get("rpath"),
            "runpath": item.get("runpath"),
            "needed_libraries": list(item.get("needed_libraries", [])),
            "dependency_resolution": records,
            "resolved_packaged_dependencies": sorted(adjacency[path]),
            "ambiguous_packaged_dependencies": [
                {"library": record["library"], "matches": record["packaged_matches"]}
                for record in records if record["status"] == "ambiguous"
            ],
            "external_dependency_candidates": sorted(
                record["library"] for record in records if record["status"] == "external_candidate"
            ),
            "transitive_packaged_dependencies": sorted(reachable - {path}),
            "dependency_cycles": [list(cycle) for cycle in sorted(cycles)],
            "dynamic_dependencies_inspected": bool(item.get("dynamic_dependencies_inspected")),
        })
    return reports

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
        name_counts = Counter(names)
        duplicate_zip_entries = sorted(name for name, count in name_counts.items() if count > 1)
        unsafe_zip_entries = sorted(
            name for name in names
            if name.startswith("/")
            or "\\" in name
            or "\x00" in name
            or any(part == ".." for part in name.split("/"))
            or bool(re.match(r"^[A-Za-z]:", name))
        )
        # Android multidex members live at the archive root and use the exact
        # classes.dex / classes2.dex / classes3.dex naming convention.
        dex_files = sorted(
            name for name in names
            if "/" not in name and DEX_MEMBER_RE.fullmatch(name)
        )
        all_native_entries = sorted(
            name for name in names
            if name.startswith("lib/") and name.endswith(".so")
        )
        ambiguous_native_entries = sorted(set(all_native_entries) & set(duplicate_zip_entries))
        # Do not pick an arbitrary copy when an APK contains duplicate native paths.
        native_entries = sorted(set(all_native_entries) - set(ambiguous_native_entries))
        abi_counts: Counter[str] = Counter()
        native_libraries: list[dict[str, Any]] = []
        malformed_native: list[str] = []
        malformed_native_paths: list[str] = []
        native_abi_mismatches: list[dict[str, str]] = []
        native_header_anomalies: list[dict[str, str]] = []
        unknown_native_abis: list[str] = []

        for name in native_entries:
            parts = name.split("/")
            if len(parts) != 3 or parts[0] != "lib" or parts[1] not in ABI_MACHINES or not parts[2]:
                malformed_native_paths.append(name)
                continue
            abi = parts[1] if len(parts) >= 3 else "unknown"
            abi_counts[abi] += 1
            try:
                header = inspect_elf(archive.read(name))
                native_libraries.append({"path": name, **header})
                elf_abi = str(header.get("abi", "unknown"))
                expected_class = ABI_MACHINES[abi][1]
                if elf_abi == "unknown":
                    unknown_native_abis.append(name)
                elif elf_abi != abi:
                    native_abi_mismatches.append({
                        "path": name,
                        "directory_abi": abi,
                        "elf_abi": elf_abi,
                    })
                if header.get("class") != expected_class or header.get("byte_order") != "little":
                    native_header_anomalies.append({
                        "path": name,
                        "directory_abi": abi,
                        "elf_class": str(header.get("class", "unknown")),
                        "byte_order": str(header.get("byte_order", "unknown")),
                    })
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
        if duplicate_zip_entries:
            findings.append({
                "severity": "warning",
                "code": "duplicate_zip_entries",
                "message": f"{len(duplicate_zip_entries)} archive member paths occur more than once; duplicate native libraries are excluded from dependency analysis.",
            })
        if unsafe_zip_entries:
            findings.append({
                "severity": "warning",
                "code": "unsafe_zip_paths",
                "message": f"{len(unsafe_zip_entries)} archive member paths contain absolute, parent-traversal, drive-prefix, NUL or backslash forms.",
            })
        if malformed_native_paths:
            findings.append({
                "severity": "warning",
                "code": "malformed_native_paths",
                "message": f"{len(malformed_native_paths)} native library paths do not match lib/<known-abi>/<filename>.so.",
            })
        if native_abi_mismatches:
            findings.append({
                "severity": "warning",
                "code": "native_abi_directory_mismatch",
                "message": f"{len(native_abi_mismatches)} native libraries are stored under an ABI directory that does not match their ELF machine type.",
            })
        if native_header_anomalies:
            findings.append({
                "severity": "warning",
                "code": "native_elf_header_anomaly",
                "message": f"{len(native_header_anomalies)} native libraries have an ELF class or byte order inconsistent with Android ABI expectations.",
            })
        if unknown_native_abis:
            findings.append({
                "severity": "warning",
                "code": "unknown_native_elf_machine",
                "message": f"{len(unknown_native_abis)} native libraries use an ELF machine type not mapped to a supported Android ABI.",
            })
        if not all_native_entries:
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

        if manifest_report and isinstance(manifest_report.get("split"), dict):
            split = manifest_report["split"]
            if not split.get("is_base", True):
                findings.append({
                    "severity": "warning",
                    "code": "split_apk_requires_set",
                    "message": (
                        f"Input is a {split.get('kind', 'unknown')} split APK"
                        f" ({split.get('name')}); inspect the complete base/configuration/feature split set together."
                    ),
                })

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
                "native_archive_entry_count": len(all_native_entries),
                "ambiguous_native_entries": ambiguous_native_entries,
                "malformed_native_paths": malformed_native_paths,
                "native_abi_mismatches": native_abi_mismatches,
                "native_header_anomalies": native_header_anomalies,
                "unknown_native_abis": unknown_native_abis,
                "duplicate_zip_entries": duplicate_zip_entries,
                "unsafe_zip_entries": unsafe_zip_entries,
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
                "DEX enumeration follows root-level Android multidex filenames; split APK sets must be inspected together by the caller.",
                "Duplicate and suspicious ZIP member paths are reported; this tool does not extract APK members to the host filesystem.",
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
