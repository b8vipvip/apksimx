"""Static host capability probe for ARM64 user-space experiments.

This deliberately does NOT execute untrusted APK libraries or claim that QEMU
makes ARM64 JNI shared objects loadable in an x86_64 JVM.
"""

from __future__ import annotations

import argparse
import json
import platform
import shutil
from pathlib import Path
from typing import Callable


def _list_binfmt(root: Path) -> list[Path] | None:
    try:
        return sorted(root.iterdir())
    except OSError:
        return None


def _read_binfmt_status(root: Path) -> str:
    """Distinguish the global kernel switch from per-registration state."""
    try:
        status = (root / "status").read_text(encoding="utf-8").strip()
    except FileNotFoundError:
        return "missing"
    except (OSError, UnicodeError):
        return "unreadable"
    return status if status in {"enabled", "disabled"} else "invalid"


def scan_arm64_binfmt(root: Path) -> list[dict[str, object]]:
    """Read the Linux binfmt_misc ARM64 registrations without requiring root."""
    return _scan_registrations(_list_binfmt(root) or [])


def _scan_registrations(children: list[Path]) -> list[dict[str, object]]:
    entries: list[dict[str, object]] = []
    for entry in children:
        if entry.name in {"register", "status"}:
            continue
        try:
            if not entry.is_file():
                continue
            lines = entry.read_text(encoding="utf-8").splitlines()
        except (OSError, UnicodeError):
            continue
        settings: dict[str, str] = {}
        for line in lines[1:]:
            key, sep, value = line.partition(" ")
            if sep:
                settings[key.rstrip(":").lower()] = value.strip()
        interpreter = settings.get("interpreter", "")
        name = entry.name.lower()
        # qemu-aarch64_be targets a different (big-endian) ABI, not Android arm64-v8a.
        arm64 = ("aarch64" in name or "arm64" in name or "aarch64" in interpreter.lower())
        if not arm64 or "aarch64_be" in name or "aarch64_be" in interpreter.lower():
            continue
        flags = settings.get("flags", "")
        entries.append(
            {
                "name": entry.name,
                "enabled": bool(lines and lines[0].strip() == "enabled"),
                "interpreter": interpreter,
                "interpreter_path_absolute": interpreter.startswith("/"),
                "flags": flags,
                "fix_binary": "F" in flags,
            }
        )
    return entries


def inspect_host(
    *,
    machine: str | None = None,
    binfmt_root: Path = Path("/proc/sys/fs/binfmt_misc"),
    which: Callable[[str], str | None] = shutil.which,
) -> dict[str, object]:
    """Classify *candidates*, not proof of working ARM64/JNI execution."""
    arch = (machine if machine is not None else platform.machine()).strip().lower()
    children = _list_binfmt(binfmt_root)
    status = _read_binfmt_status(binfmt_root)
    entries = _scan_registrations(children or [])
    # A registered interpreter may still be globally disabled, and an
    # unreadable/malformed status is not evidence that automatic execution works.
    for entry in entries:
        if not entry["enabled"] or not entry["interpreter_path_absolute"] or status == "disabled":
            entry["effective_enabled"] = False
        elif status == "enabled":
            entry["effective_enabled"] = True
        else:
            entry["effective_enabled"] = None
    enabled = [entry for entry in entries if entry["effective_enabled"] is True]
    qemu = which("qemu-aarch64") or which("qemu-aarch64-static")
    native = arch in {"aarch64", "arm64"}
    if native:
        candidate = "native-arm64-host"
    elif enabled:
        candidate = "binfmt-arm64-registered-unverified"
    elif qemu:
        candidate = "qemu-command-present-unverified"
    else:
        candidate = "no-arm64-execution-path-detected"

    return {
        "host_arch": arch,
        "native_arm64_host": native,
        "binfmt_misc_readable": children is not None,
        "binfmt_misc_status": status,
        "arm64_binfmt_registrations": entries,
        "qemu_aarch64_command": qemu,
        "arm64_execution_candidate": candidate,
        "arm64_execution_verified": False,
        "arm64_jni_in_x86_64_jvm_verified": False,
        "verification_level": "static_detection_only",
        "limitation": (
            "Binfmt or QEMU presence does not prove execution, dynamic linking, JNI, "
            "Android Bionic compatibility, or loading ARM64 .so into an x86_64 JVM. "
            "Run an independent legal ARM64 ELF and JNI/MMKV test before claiming support."
        ),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="静态检查 Linux 主机 ARM64 执行候选环境（不验证 JNI）")
    parser.add_argument(
        "--binfmt-root",
        type=Path,
        default=Path("/proc/sys/fs/binfmt_misc"),
        help="binfmt_misc 目录（测试和容器诊断可覆盖）",
    )
    parser.add_argument("--pretty", action="store_true", help="缩进 JSON 输出")
    args = parser.parse_args(argv)
    report = inspect_host(binfmt_root=args.binfmt_root)
    print(json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2 if args.pretty else None))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
