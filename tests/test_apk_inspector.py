import json
import struct
import zipfile

import pytest

from apksimx.apk_inspector import ApkInspectionError, build_native_dependency_graph, inspect_apk, inspect_elf_header, main


def elf_header(machine: int, elf_class: int = 2) -> bytes:
    data = bytearray(64)
    data[:4] = b"\x7fELF"
    data[4] = elf_class
    data[5] = 1
    struct.pack_into("<H", data, 40 if elf_class == 1 else 52, 52 if elf_class == 1 else 64)
    struct.pack_into("<H", data, 18, machine)
    return bytes(data)


def make_apk(path, entries):
    with zipfile.ZipFile(path, "w") as apk:
        for name, payload in entries.items():
            apk.writestr(name, payload)


def test_elf_header_identifies_aarch64():
    parsed = inspect_elf_header(elf_header(183))
    assert parsed["abi"] == "arm64-v8a"
    assert parsed["class"] == "ELF64"


def test_elf_header_rejects_non_elf():
    with pytest.raises(ValueError, match="not a valid ELF"):
        inspect_elf_header(b"not elf")


def test_arm64_only_apk_is_blocker_for_x86_64(tmp_path):
    apk = tmp_path / "arm64.apk"
    make_apk(apk, {
        "classes.dex": b"dex\n035\0",
        "lib/arm64-v8a/libmmkv.so": elf_header(183),
    })
    report = inspect_apk(str(apk))
    assert report["apk"]["abis"] == ["arm64-v8a"]
    assert report["apk"]["dex_count"] == 1
    assert report["apk"]["mmkv_libraries"] == ["lib/arm64-v8a/libmmkv.so"]
    assert report["findings"][0]["code"] == "native_abi_mismatch"


def test_matching_x86_64_library_has_no_abi_blocker(tmp_path):
    apk = tmp_path / "x64.apk"
    make_apk(apk, {"lib/x86_64/libsample.so": elf_header(62)})
    report = inspect_apk(str(apk))
    assert not any(f["code"] == "native_abi_mismatch" for f in report["findings"])


def test_corrupt_archive_has_actionable_error(tmp_path):
    apk = tmp_path / "bad.apk"
    apk.write_bytes(b"not a zip")
    with pytest.raises(ApkInspectionError):
        inspect_apk(str(apk))


def test_cli_exit_code_for_blocker(tmp_path, capsys):
    apk = tmp_path / "arm.apk"
    make_apk(apk, {"lib/arm64-v8a/libfoo.so": elf_header(183)})
    assert main([str(apk), "--fail-on-blocker"]) == 2
    output = json.loads(capsys.readouterr().out)
    assert output["host_abi"] == "x86_64"


def test_inspector_passes_resources_arsc_to_manifest_parser(tmp_path, monkeypatch):
    import apksimx.apk_inspector as inspector

    apk = tmp_path / "resource-manifest.apk"
    make_apk(apk, {
        "AndroidManifest.xml": b"binary-manifest",
        "resources.arsc": b"compiled-resource-table",
    })
    captured = {}

    def parse_manifest(manifest, resources_arsc=None):
        captured["manifest"] = manifest
        captured["resources_arsc"] = resources_arsc
        return {"process_resolution_complete": True}

    monkeypatch.setattr(inspector, "parse_binary_manifest", parse_manifest)
    report = inspector.inspect_apk(str(apk))
    assert captured == {
        "manifest": b"binary-manifest",
        "resources_arsc": b"compiled-resource-table",
    }
    assert report["manifest"]["process_resolution_complete"] is True


def test_native_dependency_graph_resolves_packaged_libraries_by_abi(tmp_path, monkeypatch):
    import apksimx.apk_inspector as inspector

    apk = tmp_path / "native-deps.apk"
    make_apk(apk, {
        "lib/arm64-v8a/libapp.so": b"app",
        "lib/arm64-v8a/libcodec.so": b"codec",
        "lib/x86_64/libcodec.so": b"x64-codec",
    })

    def fake_inspect_elf(data):
        if data == b"app":
            return {
                "class": "ELF64", "byte_order": "little", "machine": 183,
                "abi": "arm64-v8a", "needed_libraries": ["libcodec.so", "libc.so"],
                "dynamic_dependencies_inspected": True,
            }
        if data == b"codec":
            return {
                "class": "ELF64", "byte_order": "little", "machine": 183,
                "abi": "arm64-v8a", "needed_libraries": [],
                "dynamic_dependencies_inspected": True,
            }
        return {
            "class": "ELF64", "byte_order": "little", "machine": 62,
            "abi": "x86_64", "needed_libraries": [],
            "dynamic_dependencies_inspected": True,
        }

    monkeypatch.setattr(inspector, "inspect_elf", fake_inspect_elf)
    report = inspect_apk(str(apk))
    graph = next(item for item in report["native_dependency_graph"] if item["path"].endswith("libapp.so"))
    assert graph["resolved_packaged_dependencies"] == ["lib/arm64-v8a/libcodec.so"]
    assert graph["external_dependency_candidates"] == ["libc.so"]


def test_native_dependency_graph_resolves_soname_and_reports_transitive_cycles():
    libraries = [
        {
            "path": "lib/arm64-v8a/libapp.so", "abi": "arm64-v8a", "soname": "libapp.so",
            "needed_libraries": ["libcodec.so"], "dynamic_dependencies_inspected": True,
        },
        {
            "path": "lib/arm64-v8a/libcodec-v2.so", "abi": "arm64-v8a", "soname": "libcodec.so",
            "needed_libraries": ["libsupport.so"], "dynamic_dependencies_inspected": True,
        },
        {
            "path": "lib/arm64-v8a/libsupport.so", "abi": "arm64-v8a", "soname": "libsupport.so",
            "needed_libraries": ["libcodec.so"], "dynamic_dependencies_inspected": True,
        },
    ]
    graph = build_native_dependency_graph(libraries)
    app = graph[0]
    assert app["resolved_packaged_dependencies"] == ["lib/arm64-v8a/libcodec-v2.so"]
    assert app["transitive_packaged_dependencies"] == [
        "lib/arm64-v8a/libcodec-v2.so", "lib/arm64-v8a/libsupport.so",
    ]
    assert app["dependency_cycles"] == [[
        "lib/arm64-v8a/libcodec-v2.so",
        "lib/arm64-v8a/libsupport.so",
        "lib/arm64-v8a/libcodec-v2.so",
    ]]
    assert app["dependency_resolution"][0]["status"] == "resolved"


def test_native_dependency_graph_does_not_guess_between_duplicate_sonames():
    libraries = [
        {
            "path": "lib/arm64-v8a/libconsumer.so", "abi": "arm64-v8a",
            "needed_libraries": ["libduplicate.so", "libnot-packaged.so"],
            "dynamic_dependencies_inspected": True,
        },
        {"path": "lib/arm64-v8a/libone.so", "abi": "arm64-v8a", "soname": "libduplicate.so", "needed_libraries": []},
        {"path": "lib/arm64-v8a/libtwo.so", "abi": "arm64-v8a", "soname": "libduplicate.so", "needed_libraries": []},
    ]
    consumer = build_native_dependency_graph(libraries)[0]
    assert consumer["resolved_packaged_dependencies"] == []
    assert consumer["ambiguous_packaged_dependencies"] == [{
        "library": "libduplicate.so",
        "matches": ["lib/arm64-v8a/libone.so", "lib/arm64-v8a/libtwo.so"],
    }]
    assert consumer["external_dependency_candidates"] == ["libnot-packaged.so"]


def test_dex_enumeration_requires_root_android_multidex_names(tmp_path):
    apk = tmp_path / "dex-layout.apk"
    make_apk(apk, {
        "classes.dex": b"one",
        "classes2.dex": b"two",
        "classes10.dex": b"ten",
        "classes1.dex": b"invalid suffix",
        "classes02.dex": b"leading zero",
        "classesfoo.dex": b"not multidex",
        "assets/classes3.dex": b"nested asset",
    })
    report = inspect_apk(str(apk))
    assert report["apk"]["dex_files"] == ["classes.dex", "classes10.dex", "classes2.dex"]
    assert report["apk"]["dex_count"] == 3


def test_duplicate_zip_members_are_reported_and_duplicate_native_paths_excluded(tmp_path):
    apk = tmp_path / "duplicate.apk"
    with zipfile.ZipFile(apk, "w") as archive:
        archive.writestr("classes.dex", b"dex")
        archive.writestr("lib/x86_64/libsame.so", elf_header(62))
        archive.writestr("lib/x86_64/libsame.so", b"not-the-same-library")
    report = inspect_apk(str(apk))
    assert report["apk"]["duplicate_zip_entries"] == ["lib/x86_64/libsame.so"]
    assert report["apk"]["ambiguous_native_entries"] == ["lib/x86_64/libsame.so"]
    assert report["apk"]["native_library_count"] == 0
    assert any(item["code"] == "duplicate_zip_entries" for item in report["findings"])


@pytest.mark.parametrize("member", [
    "../escape.txt",
    "/absolute.txt",
    "C:/drive.txt",
    "assets\\\\windows-path.txt",
    "assets/../escape.txt",
])
def test_suspicious_zip_member_paths_are_reported(tmp_path, member):
    apk = tmp_path / "suspicious.apk"
    make_apk(apk, {member: b"data"})
    report = inspect_apk(str(apk))
    assert member in report["apk"]["unsafe_zip_entries"]
    assert any(item["code"] == "unsafe_zip_paths" for item in report["findings"])


def test_malformed_native_library_layout_is_reported(tmp_path):
    apk = tmp_path / "bad-native-layout.apk"
    make_apk(apk, {
        "lib/unknown/libsample.so": elf_header(62),
        "lib/x86_64/nested/libsample.so": elf_header(62),
    })
    report = inspect_apk(str(apk))
    assert report["apk"]["malformed_native_paths"] == [
        "lib/unknown/libsample.so",
        "lib/x86_64/nested/libsample.so",
    ]
    assert any(item["code"] == "malformed_native_paths" for item in report["findings"])


def test_non_base_manifest_adds_split_set_warning(tmp_path, monkeypatch):
    import apksimx.apk_inspector as inspector

    apk = tmp_path / "feature-split.apk"
    make_apk(apk, {
        "AndroidManifest.xml": b"binary-manifest",
    })
    monkeypatch.setattr(
        inspector,
        "parse_binary_manifest",
        lambda manifest, resources_arsc=None: {
            "split": {
                "name": "feature_chat",
                "kind": "feature",
                "is_base": False,
                "uses_splits": ["feature_core"],
            }
        },
    )
    report = inspector.inspect_apk(str(apk))
    finding = next(item for item in report["findings"] if item["code"] == "split_apk_requires_set")
    assert "feature_chat" in finding["message"]
    assert "complete" in finding["message"]


def test_native_elf_machine_must_match_abi_directory(tmp_path, monkeypatch):
    import apksimx.apk_inspector as inspector

    apk = tmp_path / "abi-directory-mismatch.apk"
    make_apk(apk, {"lib/arm64-v8a/libwrong.so": b"wrong-machine"})
    monkeypatch.setattr(inspector, "inspect_elf", lambda data: {
        "class": "ELF64",
        "byte_order": "little",
        "machine": 62,
        "abi": "x86_64",
        "needed_libraries": [],
        "dynamic_dependencies_inspected": True,
    })
    report = inspector.inspect_apk(str(apk))
    assert report["apk"]["native_abi_mismatches"] == [{
        "path": "lib/arm64-v8a/libwrong.so",
        "directory_abi": "arm64-v8a",
        "elf_abi": "x86_64",
    }]
    assert any(item["code"] == "native_abi_directory_mismatch" for item in report["findings"])


def test_native_elf_class_and_endianness_must_match_android_abi(tmp_path, monkeypatch):
    import apksimx.apk_inspector as inspector

    apk = tmp_path / "bad-elf-header.apk"
    make_apk(apk, {"lib/arm64-v8a/libbad.so": b"bad-header"})
    monkeypatch.setattr(inspector, "inspect_elf", lambda data: {
        "class": "ELF32",
        "byte_order": "big",
        "machine": 183,
        "abi": "arm64-v8a",
        "needed_libraries": [],
        "dynamic_dependencies_inspected": True,
    })
    report = inspector.inspect_apk(str(apk))
    assert report["apk"]["native_header_anomalies"] == [{
        "path": "lib/arm64-v8a/libbad.so",
        "directory_abi": "arm64-v8a",
        "elf_class": "ELF32",
        "byte_order": "big",
    }]
    assert any(item["code"] == "native_elf_header_anomaly" for item in report["findings"])


def test_unknown_elf_machine_is_reported_separately_from_invalid_elf(tmp_path, monkeypatch):
    import apksimx.apk_inspector as inspector

    apk = tmp_path / "unknown-machine.apk"
    make_apk(apk, {"lib/x86_64/libunknown.so": b"unknown-machine"})
    monkeypatch.setattr(inspector, "inspect_elf", lambda data: {
        "class": "ELF64",
        "byte_order": "little",
        "machine": 0xFFFF,
        "abi": "unknown",
        "needed_libraries": [],
        "dynamic_dependencies_inspected": True,
    })
    report = inspector.inspect_apk(str(apk))
    assert report["apk"]["unknown_native_abis"] == ["lib/x86_64/libunknown.so"]
    assert report["apk"]["malformed_native_libraries"] == []
    assert any(item["code"] == "unknown_native_elf_machine" for item in report["findings"])
