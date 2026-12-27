"""Minimal ELF dynamic-section reader for APK native libraries."""
from __future__ import annotations

import struct
from typing import Any

MACHINES = {3: "x86", 40: "armeabi-v7a", 62: "x86_64", 183: "arm64-v8a"}


def _inspect_dynamic_symbols(data: bytes, endian: str, is64: bool, segments: list[tuple[int, int, int, int]]) -> dict[str, Any]:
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
        return _inspect_dynamic_symbols_from_segments(data, endian, is64, segments)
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
        return _inspect_dynamic_symbols_from_segments(data, endian, is64, segments)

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
        end = strings.find(b"\x00", name_offset)
        if end < 0:
            continue
        name = strings[name_offset:end].decode("utf-8", errors="replace")
        if not name:
            continue
        if section_index == 0:
            undefined.add(name)
        else:
            exported.add(name)

    version_report = _inspect_symbol_versions(data, endian, is64, segments, sym_size // sym_entry_size)
    return {
        "dynamic_symbol_table_present": True,
        "dynamic_symbols_inspected": True,
        "undefined_symbols": sorted(undefined),
        "exported_symbols": sorted(exported),
        **version_report,
    }


def _inspect_dynamic_symbols_from_segments(
    data: bytes, endian: str, is64: bool, segments: list[tuple[int, int, int, int]]
) -> dict[str, Any]:
    """Recover .dynsym from PT_DYNAMIC and DT_GNU_HASH/DT_HASH when section headers are absent."""
    dyn = next((item for item in segments if item[0] == 2), None)
    if dyn is None:
        return {
            "dynamic_symbol_table_present": False,
            "dynamic_symbols_inspected": False,
            "undefined_symbols": [],
            "exported_symbols": [],
        }
    _, dyn_offset, _, dyn_size = dyn
    dynfmt = endian + ("qQ" if is64 else "iI")
    dyn_entry_size = struct.calcsize(dynfmt)
    if dyn_offset > len(data) or dyn_size > len(data) - dyn_offset or dyn_size % dyn_entry_size:
        raise ValueError("ELF dynamic segment exceeds file bounds")
    tags: dict[int, int] = {}
    for pos in range(dyn_offset, dyn_offset + dyn_size, dyn_entry_size):
        tag, value = struct.unpack(dynfmt, data[pos:pos + dyn_entry_size])
        if tag == 0:
            break
        tags.setdefault(tag, value)

    def vaddr_to_offset(address: int, size: int = 1) -> int | None:
        for p_type, p_offset, p_vaddr, p_filesz in segments:
            if p_type == 1 and p_vaddr <= address and address + size <= p_vaddr + p_filesz:
                offset = p_offset + address - p_vaddr
                if offset <= len(data) and size <= len(data) - offset:
                    return offset
        return None

    symtab_addr = tags.get(6)  # DT_SYMTAB
    strtab_addr = tags.get(5)  # DT_STRTAB
    strtab_size = tags.get(10)  # DT_STRSZ
    syment = tags.get(11)  # DT_SYMENT
    if symtab_addr is None or strtab_addr is None or strtab_size is None or syment is None:
        return {
            "dynamic_symbol_table_present": False,
            "dynamic_symbols_inspected": False,
            "undefined_symbols": [],
            "exported_symbols": [],
            "symbol_version_table_present": False,
            "symbol_versions_inspected": False,
            "symbol_versions": [],
        }
    sym_offset = vaddr_to_offset(symtab_addr)
    str_offset = vaddr_to_offset(strtab_addr)
    if sym_offset is None or str_offset is None:
        raise ValueError("ELF dynamic symbol or string table is outside loadable segments")

    symbol_count = None
    hash_addr = tags.get(4)  # DT_HASH (SysV)
    if hash_addr is not None:
        hash_offset = vaddr_to_offset(hash_addr, 8)
        if hash_offset is None:
            raise ValueError("ELF SysV hash table exceeds loadable segment bounds")
        bucket_count, symbol_count = struct.unpack(endian + "II", data[hash_offset:hash_offset + 8])
        hash_size = 8 + bucket_count * 4 + symbol_count * 4
        if vaddr_to_offset(hash_addr, hash_size) is None:
            raise ValueError("ELF SysV hash table exceeds loadable segment bounds")
    else:
        gnu_hash_addr = tags.get(0x6FFFFEF5)  # DT_GNU_HASH
        gnu_hash_offset = vaddr_to_offset(gnu_hash_addr, 16) if gnu_hash_addr is not None else None
        if gnu_hash_offset is not None:
            if gnu_hash_offset + 16 > len(data):
                raise ValueError("ELF GNU hash header exceeds file bounds")
            bucket_count, symbol_offset, bloom_count, _ = struct.unpack(
                endian + "IIII", data[gnu_hash_offset:gnu_hash_offset + 16]
            )
            word_size = 8 if is64 else 4
            buckets_offset = gnu_hash_offset + 16 + bloom_count * word_size
            chains_offset = buckets_offset + bucket_count * 4
            gnu_hash_vaddr = gnu_hash_addr
            if vaddr_to_offset(gnu_hash_vaddr, 16 + bloom_count * word_size + bucket_count * 4) is None:
                raise ValueError("ELF GNU hash buckets exceed loadable segment bounds")
            highest = 0
            for index in range(bucket_count):
                bucket = struct.unpack(endian + "I", data[buckets_offset + index * 4:buckets_offset + index * 4 + 4])[0]
                if bucket < symbol_offset:
                    continue
                symbol_index = bucket
                while True:
                    chain_index = symbol_index - symbol_offset
                    chain_pos = chains_offset + chain_index * 4
                    chain_vaddr = gnu_hash_vaddr + (chain_pos - gnu_hash_offset)
                    if vaddr_to_offset(chain_vaddr, 4) != chain_pos:
                        raise ValueError("ELF GNU hash chain exceeds loadable segment bounds")
                    chain = struct.unpack(endian + "I", data[chain_pos:chain_pos + 4])[0]
                    highest = max(highest, symbol_index)
                    if chain & 1:
                        break
                    symbol_index += 1
            symbol_count = max(symbol_offset, highest + 1)

    if symbol_count is None:
        return {
            "dynamic_symbol_table_present": True,
            "dynamic_symbols_inspected": False,
            "undefined_symbols": [],
            "exported_symbols": [],
            "symbol_version_table_present": False,
            "symbol_versions_inspected": False,
            "symbol_versions": [],
        }
    symfmt = endian + ("IBBHQQ" if is64 else "IIIBBH")
    minimum = struct.calcsize(symfmt)
    if syment < minimum or vaddr_to_offset(symtab_addr, symbol_count * syment) != sym_offset:
        raise ValueError("ELF dynamic symbol table exceeds loadable segment bounds")
    if vaddr_to_offset(strtab_addr, strtab_size) != str_offset:
        raise ValueError("ELF dynamic symbol string table exceeds loadable segment bounds")
    strings = data[str_offset:str_offset + strtab_size]
    undefined, exported = set(), set()
    for pos in range(sym_offset, sym_offset + symbol_count * syment, syment):
        values = struct.unpack(symfmt, data[pos:pos + minimum])
        if is64:
            name_offset, info, other, section_index, _, _ = values
        else:
            name_offset, _, _, info, other, section_index = values
        if name_offset == 0 or info >> 4 not in (1, 2) or name_offset >= len(strings):
            continue
        end = strings.find(bytes((0,)), name_offset)
        if end < 0:
            continue
        name = strings[name_offset:end].decode("utf-8", errors="replace")
        if not name:
            continue
        if section_index == 0:
            undefined.add(name)
        elif other & 0x3 in (0, 3):
            exported.add(name)
    version_report = _inspect_symbol_versions(data, endian, is64, segments, symbol_count)
    return {
        "dynamic_symbol_table_present": True,
        "dynamic_symbols_inspected": True,
        "undefined_symbols": sorted(undefined),
        "exported_symbols": sorted(exported),
        **version_report,
    }



def _inspect_symbol_versions(
    data: bytes, endian: str, is64: bool,
    segments: list[tuple[int, int, int, int]], symbol_count: int,
) -> dict[str, Any]:
    """Resolve DT_VERSYM entries through DT_VERNEED and DT_VERDEF records."""
    dynamic = next((item for item in segments if item[0] == 2), None)
    if dynamic is None:
        return {"symbol_version_table_present": False, "symbol_versions_inspected": False, "symbol_versions": []}
    _, dyn_offset, _, dyn_size = dynamic
    dyn_fmt = endian + ("qQ" if is64 else "iI")
    dyn_size_entry = struct.calcsize(dyn_fmt)
    if dyn_offset > len(data) or dyn_size > len(data) - dyn_offset or dyn_size % dyn_size_entry:
        raise ValueError("ELF dynamic segment exceeds file bounds")
    tags: dict[int, int] = {}
    for pos in range(dyn_offset, dyn_offset + dyn_size, dyn_size_entry):
        tag, value = struct.unpack(dyn_fmt, data[pos:pos + dyn_size_entry])
        if tag == 0:
            break
        tags.setdefault(tag, value)

    versym_addr = tags.get(0x6FFFFFF0)  # DT_VERSYM
    if versym_addr is None:
        return {"symbol_version_table_present": False, "symbol_versions_inspected": False, "symbol_versions": []}

    def vaddr_to_offset(address: int, size: int = 1) -> int:
        for p_type, p_offset, p_vaddr, p_filesz in segments:
            if p_type == 1 and p_vaddr <= address and address + size <= p_vaddr + p_filesz:
                offset = p_offset + address - p_vaddr
                if offset <= len(data) and size <= len(data) - offset:
                    return offset
        raise ValueError("ELF version table is outside loadable segments")

    strtab_addr, strtab_size = tags.get(5), tags.get(10)
    if strtab_addr is None or strtab_size is None:
        raise ValueError("ELF symbol version table has no dynamic string table")
    strtab_offset = vaddr_to_offset(strtab_addr, strtab_size)
    strings = data[strtab_offset:strtab_offset + strtab_size]

    def string_at(offset: int) -> str:
        if offset >= len(strings):
            raise ValueError("ELF version string offset exceeds DT_STRSZ")
        end = strings.find(bytes((0,)), offset)
        if end < 0:
            raise ValueError("ELF version string is not NUL terminated")
        return strings[offset:end].decode("utf-8", errors="replace")

    version_names: dict[int, tuple[str, str]] = {}
    verneed_addr, verneed_count = tags.get(0x6FFFFFFE), tags.get(0x6FFFFFFF)
    if verneed_addr is not None:
        cursor = vaddr_to_offset(verneed_addr, 16)
        for _ in range(verneed_count or 0):
            if cursor + 16 > len(data):
                raise ValueError("ELF version-needed record exceeds file bounds")
            version, count, file_offset, aux_offset, next_offset = struct.unpack(
                endian + "HHIII", data[cursor:cursor + 16]
            )
            library = string_at(file_offset)
            aux = cursor + aux_offset
            for _ in range(count):
                if aux + 16 > len(data):
                    raise ValueError("ELF version-needed auxiliary record exceeds file bounds")
                _, _, other, name_offset, aux_next = struct.unpack(
                    endian + "IHHII", data[aux:aux + 16]
                )
                version_names[other & 0x7FFF] = (string_at(name_offset), library)
                if aux_next == 0:
                    break
                aux += aux_next
            if next_offset == 0:
                break
            cursor += next_offset

    verdef_addr, verdef_count = tags.get(0x6FFFFFFC), tags.get(0x6FFFFFFD)
    if verdef_addr is not None:
        cursor = vaddr_to_offset(verdef_addr, 20)
        for _ in range(verdef_count or 0):
            if cursor + 20 > len(data):
                raise ValueError("ELF version-definition record exceeds file bounds")
            _, _, index, count, _, aux_offset, next_offset = struct.unpack(
                endian + "HHHHIII", data[cursor:cursor + 20]
            )
            aux = cursor + aux_offset
            if count and aux + 8 <= len(data):
                name_offset, _ = struct.unpack(endian + "II", data[aux:aux + 8])
                version_names[index & 0x7FFF] = (string_at(name_offset), "self")
            if next_offset == 0:
                break
            cursor += next_offset

    versym_offset = vaddr_to_offset(versym_addr, symbol_count * 2)
    versym_fmt = endian + "H"
    symtab_addr, syment = tags.get(6), tags.get(11)
    if symtab_addr is None or syment is None:
        raise ValueError("ELF symbol version table has no dynamic symbol table")
    symfmt = endian + ("IBBHQQ" if is64 else "IIIBBH")
    sym_min = struct.calcsize(symfmt)
    symtab_offset = vaddr_to_offset(symtab_addr, symbol_count * syment)
    versions = []
    unresolved = set()
    for index in range(symbol_count):
        version_index = struct.unpack(versym_fmt, data[versym_offset + index * 2:versym_offset + index * 2 + 2])[0] & 0x7FFF
        if version_index <= 1:
            continue
        if version_index not in version_names:
            unresolved.add(version_index)
            continue
        values = struct.unpack(symfmt, data[symtab_offset + index * syment:symtab_offset + index * syment + sym_min])
        name_offset = values[0]
        if name_offset >= len(strings):
            continue
        name = string_at(name_offset)
        version_name, library = version_names[version_index]
        versions.append({
            "symbol_index": index,
            "symbol": name,
            "version_index": version_index,
            "version": version_name,
            "library": library,
        })
    return {
        "symbol_version_table_present": True,
        "symbol_versions_inspected": True,
        "symbol_versions": versions,
        "unresolved_symbol_version_indices": sorted(unresolved),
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
        ehsize = struct.unpack(endian + "H", data[52:54])[0]
        phentsize, phnum = struct.unpack(endian + "HH", data[54:58])
        phfmt, dynfmt = endian + "IIQQQQQQ", endian + "qQ"
    else:
        phoff = struct.unpack(endian + "I", data[28:32])[0]
        ehsize = struct.unpack(endian + "H", data[40:42])[0]
        phentsize, phnum = struct.unpack(endian + "HH", data[42:46])
        phfmt, dynfmt = endian + "IIIIIIII", endian + "iI"
    minimum_header_size = 64 if is64 else 52
    if ehsize < minimum_header_size or ehsize > len(data):
        raise ValueError("invalid ELF header size")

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
            p_type, _, p_offset, p_vaddr, _, p_filesz, p_memsz, p_align = values
        else:
            p_type, p_offset, p_vaddr, _, p_filesz, p_memsz, _, p_align = values
        if p_type in (1, 2):
            if p_filesz > p_memsz:
                raise ValueError("ELF segment file size exceeds memory size")
            if p_offset > len(data) or p_filesz > len(data) - p_offset:
                label = "dynamic" if p_type == 2 else "loadable"
                raise ValueError(f"ELF {label} segment exceeds file bounds")
            if p_align not in (0, 1):
                if p_align & (p_align - 1):
                    raise ValueError("ELF segment alignment is not a power of two")
                if p_offset % p_align != p_vaddr % p_align:
                    raise ValueError("ELF segment offset and virtual address are incongruent")
        segments.append((p_type, p_offset, p_vaddr, p_filesz))

    dynamic_segments = [s for s in segments if s[0] == 2]
    if len(dynamic_segments) > 1:
        raise ValueError("ELF contains multiple PT_DYNAMIC segments")
    dynamic = dynamic_segments[0] if dynamic_segments else None
    needed = []
    soname = None
    rpath = None
    runpath = None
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
        terminated = False
        for pos in range(dyn_offset, stop, entry_size):
            tag, value = struct.unpack(dynfmt, data[pos:pos + entry_size])
            if tag == 0:
                terminated = True
                break
            tags.append((tag, value))
        if not terminated:
            raise ValueError("ELF dynamic segment is missing DT_NULL terminator")

        dynamic_values: dict[int, int] = {}
        for tag, value in tags:
            dynamic_values.setdefault(tag, value)

        strtab_vaddr = dynamic_values.get(5)  # DT_STRTAB
        strtab_size = dynamic_values.get(10)  # DT_STRSZ
        strtab_offset = None
        strtab_limit = 0
        if strtab_vaddr is not None:
            for p_type, p_offset, p_vaddr, p_filesz in segments:
                if p_type != 1 or not (p_vaddr <= strtab_vaddr < p_vaddr + p_filesz):
                    continue
                delta = strtab_vaddr - p_vaddr
                candidate = p_offset + delta
                available = min(p_filesz - delta, len(data) - candidate)
                if strtab_size is not None:
                    if strtab_size > available:
                        raise ValueError("ELF dynamic string table exceeds loadable segment bounds")
                    available = strtab_size
                if candidate < 0 or available < 0 or candidate > len(data):
                    raise ValueError("ELF dynamic string table exceeds file bounds")
                strtab_offset, strtab_limit = candidate, available
                break

        def dynamic_string(offset: int, label: str) -> str:
            if strtab_offset is None or offset < 0 or offset >= strtab_limit:
                raise ValueError(f"ELF {label} string offset exceeds dynamic string table")
            start = strtab_offset + offset
            end = data.find(bytes((0,)), start, strtab_offset + strtab_limit)
            if end < 0:
                raise ValueError(f"ELF {label} string is not null-terminated")
            return data[start:end].decode("utf-8", errors="replace")

        soname = dynamic_string(dynamic_values[14], "SONAME") if 14 in dynamic_values else None
        rpath = dynamic_string(dynamic_values[15], "RPATH") if 15 in dynamic_values else None
        runpath = dynamic_string(dynamic_values[29], "RUNPATH") if 29 in dynamic_values else None
        if strtab_offset is not None:
            for tag, value in tags:
                if tag == 1:  # DT_NEEDED
                    needed.append(dynamic_string(value, "NEEDED"))

    symbol_report = _inspect_dynamic_symbols(data, endian, is64, segments)
    return {
        "class": "ELF64" if is64 else "ELF32",
        "byte_order": "little" if encoding == 1 else "big",
        "machine": machine,
        "abi": MACHINES.get(machine, "unknown"),
        "needed_libraries": needed,
        "soname": soname,
        "rpath": rpath,
        "runpath": runpath,
        "dynamic_dependencies_inspected": has_dynamic,
        **symbol_report,
    }
