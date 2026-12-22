"""Minimal ELF dynamic-section reader for APK native libraries."""
from __future__ import annotations

import struct
from typing import Any

MACHINES = {3: "x86", 40: "armeabi-v7a", 62: "x86_64", 183: "arm64-v8a"}


def inspect_elf(data: bytes) -> dict[str, Any]:
    """Identify ELF ABI and extract DT_NEEDED names without external packages."""
    if len(data) < 52 or data[:4] != bytes((127, 69, 76, 70)):
        raise ValueError("not a valid ELF header")
    elf_class, encoding = data[4], data[5]
    if elf_class not in (1, 2) or encoding not in (1, 2):
        raise ValueError("unsupported ELF class or byte order")
    endian = "<" if encoding == 1 else ">"
    is64 = elf_class == 2
    machine = struct.unpack(endian + "H", data[18:20])[0]
    if is64:
        phoff = struct.unpack(endian + "Q", data[32:40])[0]
        if len(data) < 58:
            raise ValueError("truncated ELF header")
        phentsize, phnum = struct.unpack(endian + "HH", data[54:58])
        phfmt, dynfmt = endian + "IIQQQQQQ", endian + "qQ"
    else:
        phoff = struct.unpack(endian + "I", data[28:32])[0]
        phentsize, phnum = struct.unpack(endian + "HH", data[42:46])
        phfmt, dynfmt = endian + "IIIIIIII", endian + "iI"

    phsize = struct.calcsize(phfmt)
    if phnum and phentsize < phsize:
        raise ValueError("invalid ELF program header size")
    if phnum and (phoff > len(data) or phnum > (len(data) - phoff) // phentsize):
        raise ValueError("ELF program header table exceeds file bounds")

    segments = []
    for i in range(phnum):
        pos = phoff + i * phentsize
        if pos + phsize > len(data):
            raise ValueError("truncated ELF program header table")
        values = struct.unpack(phfmt, data[pos:pos + phsize])
        if is64:
            p_type, _, p_offset, p_vaddr, _, p_filesz, _, _ = values
        else:
            p_type, p_offset, p_vaddr, _, p_filesz, _, _, _ = values
        segments.append((p_type, p_offset, p_vaddr, p_filesz))

    dynamic = next((s for s in segments if s[0] == 2), None)
    needed = []
    has_dynamic = dynamic is not None
    if dynamic:
        _, dyn_offset, _, dyn_size = dynamic
        entry_size = struct.calcsize(dynfmt)
        if dyn_offset > len(data) or dyn_size > len(data) - dyn_offset:
            raise ValueError("ELF dynamic segment exceeds file bounds")
        if dyn_size % entry_size:
            raise ValueError("ELF dynamic segment has a partial entry")
        tags = []
        stop = dyn_offset + dyn_size
        for pos in range(dyn_offset, stop, entry_size):
            if pos + entry_size > len(data):
                break
            tag, value = struct.unpack(dynfmt, data[pos:pos + entry_size])
            if tag == 0:
                break
            tags.append((tag, value))

        strtab_vaddr = next((v for t, v in tags if t == 5), None)
        if strtab_vaddr is not None:
            strtab_offset = None
            for p_type, p_offset, p_vaddr, p_filesz in segments:
                if p_type == 1 and p_vaddr <= strtab_vaddr < p_vaddr + p_filesz:
                    strtab_offset = p_offset + strtab_vaddr - p_vaddr
                    break
            if strtab_offset is not None:
                for tag, value in tags:
                    if tag != 1:
                        continue
                    start = strtab_offset + value
                    if start >= len(data):
                        continue
                    end = data.find(bytes((0,)), start)
                    if end >= 0:
                        needed.append(data[start:end].decode("utf-8", errors="replace"))

    return {
        "class": "ELF64" if is64 else "ELF32",
        "byte_order": "little" if encoding == 1 else "big",
        "machine": machine,
        "abi": MACHINES.get(machine, "unknown"),
        "needed_libraries": needed,
        "dynamic_dependencies_inspected": has_dynamic,
    }
