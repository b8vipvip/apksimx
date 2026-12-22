"""Minimal ELF dynamic-section reader for APK native libraries."""
from __future__ import annotations

import struct
from typing import Any

MACHINES = {3: "x86", 40: "armeabi-v7a", 62: "x86_64", 183: "arm64-v8a"}


def _inspect_dynamic_symbols(data: bytes, endian: str, is64: bool) -> dict[str, Any]:
    """Read .dynsym through section headers when present.

    Stripped ELF files may omit section headers; in that case the caller gets
    an explicit unavailable result rather than an empty-symbol false negative.
    """
    minimum = 64 if is64 else 52
    if len(data) < minimum:
        raise ValueError("truncated ELF header")
    if is64:
        shoff = struct.unpack(endian + "Q", data[40:48])[0]
        shentsize, shnum = struct.unpack(endian + "HH", data[58:62])
        shfmt, symfmt = endian + "IIQQQQIIQQ", endian + "IBBHQQ"
    else:
        shoff = struct.unpack(endian + "I", data[32:36])[0]
        shentsize, shnum = struct.unpack(endian + "HH", data[46:50])
        shfmt, symfmt = endian + "IIIIIIIIII", endian + "IIIBBH"
    shsize = struct.calcsize(shfmt)
    if shnum == 0 or shoff == 0:
        return {
            "dynamic_symbol_table_present": False,
            "dynamic_symbols_inspected": False,
            "undefined_symbols": [],
            "exported_symbols": [],
        }
    if shentsize < shsize:
        raise ValueError("invalid ELF section header size")
    if shoff > len(data) or shnum > (len(data) - shoff) // shentsize:
        raise ValueError("ELF section header table exceeds file bounds")

    sections = []
    for index in range(shnum):
        pos = shoff + index * shentsize
        values = struct.unpack(shfmt, data[pos:pos + shsize])
        if is64:
            _, sh_type, _, _, sh_offset, sh_size, sh_link, _, _, sh_entsize = values
        else:
            _, sh_type, _, _, sh_offset, sh_size, sh_link, _, _, sh_entsize = values
        sections.append((sh_type, sh_offset, sh_size, sh_link, sh_entsize))

    dynsym = next((item for item in sections if item[0] == 11), None)
    if dynsym is None:
        return {
            "dynamic_symbol_table_present": False,
            "dynamic_symbols_inspected": True,
            "undefined_symbols": [],
            "exported_symbols": [],
        }

    _, sym_offset, sym_size, str_index, sym_entry_size = dynsym
    if str_index >= len(sections):
        raise ValueError("ELF dynamic symbol string-table index is invalid")
    _, str_offset, str_size, _, _ = sections[str_index]
    sym_min = struct.calcsize(symfmt)
    if sym_entry_size < sym_min or sym_entry_size == 0 or sym_size % sym_entry_size:
        raise ValueError("invalid ELF dynamic symbol entry size")
    if sym_offset > len(data) or sym_size > len(data) - sym_offset:
        raise ValueError("ELF dynamic symbol table exceeds file bounds")
    if str_offset > len(data) or str_size > len(data) - str_offset:
        raise ValueError("ELF dynamic symbol string table exceeds file bounds")

    strings = data[str_offset:str_offset + str_size]
    undefined = set()
    exported = set()
    for pos in range(sym_offset, sym_offset + sym_size, sym_entry_size):
        values = struct.unpack(symfmt, data[pos:pos + sym_min])
        if is64:
            name_offset, info, other, section_index, _, _ = values
        else:
            name_offset, _, _, info, other, section_index = values
        binding = info >> 4
        symbol_type = info & 0x0F
        if name_offset == 0 or binding not in (1, 2) or name_offset >= len(strings):
            continue
        end = strings.find(b"\\x00", name_offset)
        if end < 0:
            continue
        name = strings[name_offset:end].decode("utf-8", errors="replace")
        if not name:
            continue
        if section_index == 0:
            undefined.add(name)
        else:
            exported.add(name)

    return {
        "dynamic_symbol_table_present": True,
        "dynamic_symbols_inspected": True,
        "undefined_symbols": sorted(undefined),
        "exported_symbols": sorted(exported),
    }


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

    symbol_report = _inspect_dynamic_symbols(data, endian, is64)
    return {
        "class": "ELF64" if is64 else "ELF32",
        "byte_order": "little" if encoding == 1 else "big",
        "machine": machine,
        "abi": MACHINES.get(machine, "unknown"),
        "needed_libraries": needed,
        "dynamic_dependencies_inspected": has_dynamic,
        **symbol_report,
    }
