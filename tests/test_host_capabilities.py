import json
from pathlib import Path

from apksimx.host_capabilities import inspect_host, main, scan_arm64_binfmt


def write_registration(root, name="qemu-aarch64", enabled=True, interpreter="/usr/bin/qemu-aarch64-static"):
    root.mkdir(parents=True, exist_ok=True)
    (root / "status").write_text("enabled\n")
    (root / name).write_text(
        ("enabled" if enabled else "disabled")
        + "\ninterpreter "
        + interpreter
        + "\nflags: F\n"
    )


def test_missing_binfmt_directory_is_not_interpreted_as_translation_support(tmp_path):
    report = inspect_host(
        machine="x86_64",
        binfmt_root=tmp_path / "missing",
        which=lambda name: None,
    )
    assert report["arm64_execution_candidate"] == "no-arm64-execution-path-detected"
    assert report["binfmt_misc_readable"] is False
    assert report["binfmt_misc_status"] == "missing"
    assert report["arm64_execution_verified"] is False


def test_enabled_arm64_registration_is_only_an_unverified_candidate(tmp_path):
    write_registration(tmp_path)
    report = inspect_host(machine="x86_64", binfmt_root=tmp_path, which=lambda name: None)
    assert report["arm64_execution_candidate"] == "binfmt-arm64-registered-unverified"
    assert report["arm64_binfmt_registrations"][0]["flags"] == "F"
    assert report["arm64_binfmt_registrations"][0]["fix_binary"] is True
    assert report["arm64_binfmt_registrations"][0]["enabled"] is True
    assert report["binfmt_misc_status"] == "enabled"
    assert report["arm64_binfmt_registrations"][0]["effective_enabled"] is True
    assert report["arm64_jni_in_x86_64_jvm_verified"] is False
    assert report["arm64_execution_verified"] is False


def test_disabled_binfmt_and_qemu_binary_does_not_mean_auto_translation(tmp_path):
    write_registration(tmp_path, enabled=False)
    report = inspect_host(
        machine="amd64",
        binfmt_root=tmp_path,
        which=lambda name: "/usr/bin/qemu-aarch64" if name == "qemu-aarch64" else None,
    )
    assert report["arm64_execution_candidate"] == "qemu-command-present-unverified"
    assert report["arm64_binfmt_registrations"][0]["enabled"] is False
    assert report["arm64_binfmt_registrations"][0]["effective_enabled"] is False
    assert report["arm64_execution_verified"] is False


def test_big_endian_aarch64_binfmt_does_not_count_for_android_arm64(tmp_path):
    write_registration(tmp_path, name="qemu-aarch64_be")
    report = inspect_host(machine="x86_64", binfmt_root=tmp_path, which=lambda name: None)
    assert report["arm64_binfmt_registrations"] == []
    assert report["arm64_execution_candidate"] == "no-arm64-execution-path-detected"


def test_native_arm64_host_remains_unverified_without_jni_poc(tmp_path):
    report = inspect_host(machine="aarch64", binfmt_root=tmp_path, which=lambda name: None)
    assert report["native_arm64_host"] is True
    assert report["arm64_execution_candidate"] == "native-arm64-host"
    assert report["arm64_execution_verified"] is False
    assert report["arm64_jni_in_x86_64_jvm_verified"] is False


def test_probe_output_is_valid_json_without_external_side_effects(tmp_path, capsys):
    assert main(["--binfmt-root", str(tmp_path), "--pretty"]) == 0
    result = json.loads(capsys.readouterr().out)
    assert result["verification_level"] == "static_detection_only"
    assert result["arm64_execution_verified"] is False
    assert "JNI" in result["limitation"]


def test_binfmt_status_and_register_pseudofiles_are_excluded(tmp_path):
    (tmp_path / "status").write_text("enabled\n")
    (tmp_path / "register").write_text("")
    assert scan_arm64_binfmt(tmp_path) == []


def test_global_disabled_overrides_enabled_registration(tmp_path):
    write_registration(tmp_path)
    (tmp_path / "status").write_text("disabled\n")
    report = inspect_host(machine="x86_64", binfmt_root=tmp_path, which=lambda name: None)
    assert report["binfmt_misc_status"] == "disabled"
    assert report["arm64_binfmt_registrations"][0]["enabled"] is True
    assert report["arm64_binfmt_registrations"][0]["effective_enabled"] is False
    assert report["arm64_execution_candidate"] == "no-arm64-execution-path-detected"


def test_disabled_global_switch_allows_only_explicit_qemu_candidate(tmp_path):
    write_registration(tmp_path)
    (tmp_path / "status").write_text("disabled\n")
    report = inspect_host(
        machine="x86_64",
        binfmt_root=tmp_path,
        which=lambda name: "/bin/qemu-aarch64-static" if name == "qemu-aarch64-static" else None,
    )
    assert report["arm64_execution_candidate"] == "qemu-command-present-unverified"
    assert report["arm64_execution_verified"] is False


def test_unknown_global_status_is_not_enabled(tmp_path):
    write_registration(tmp_path)
    for expected in ("missing", "invalid", "unreadable"):
        status = tmp_path / "status"
        status.unlink(missing_ok=True)
        if expected == "invalid":
            status.write_text("unexpected\n")
        elif expected == "unreadable":
            status.write_bytes(b"\xff")
        report = inspect_host(machine="x86_64", binfmt_root=tmp_path, which=lambda name: None)
        assert report["binfmt_misc_status"] == expected
        assert report["arm64_binfmt_registrations"][0]["effective_enabled"] is None
        assert report["arm64_execution_candidate"] == "no-arm64-execution-path-detected"


def test_missing_or_relative_interpreter_is_not_a_candidate(tmp_path):
    for interpreter in ("", "qemu-aarch64"):
        write_registration(tmp_path, interpreter=interpreter)
        report = inspect_host(machine="x86_64", binfmt_root=tmp_path, which=lambda name: None)
        entry = report["arm64_binfmt_registrations"][0]
        assert entry["enabled"] is True
        assert entry["interpreter_path_absolute"] is False
        assert entry["effective_enabled"] is False
        assert report["arm64_execution_candidate"] == "no-arm64-execution-path-detected"


def test_directory_listing_error_is_reported_as_unreadable(tmp_path, monkeypatch):
    write_registration(tmp_path)
    original = Path.iterdir

    def denied(path):
        if path == tmp_path:
            raise PermissionError("test listing denied")
        return original(path)

    monkeypatch.setattr(Path, "iterdir", denied)
    report = inspect_host(machine="x86_64", binfmt_root=tmp_path, which=lambda name: None)
    assert report["binfmt_misc_readable"] is False
    assert report["arm64_binfmt_registrations"] == []
    assert report["arm64_execution_candidate"] == "no-arm64-execution-path-detected"
