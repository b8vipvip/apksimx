import struct

from apksimx.elf import inspect_elf


def make_elf64_with_needed(name=b"libc.so"):
    data = bytearray(768)
    data[:4] = bytes((127, 69, 76, 70))
    data[4:6] = bytes((2, 1))
    struct.pack_into("<H", data, 52, 64)
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 2)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 4, 512, 0x400000, 0, 128, 128, 1)
    struct.pack_into("<IIQQQQQQ", data, 120, 2, 4, 256, 0x3fff80, 0, 48, 48, 8)
    struct.pack_into("<qQ", data, 256, 1, 1)
    struct.pack_into("<qQ", data, 272, 5, 0x400040)
    struct.pack_into("<qQ", data, 288, 0, 0)
    data[576:576 + len(name) + 2] = bytes((0,)) + name + bytes((0,))
    return bytes(data)


def test_extracts_needed_shared_library_names():
    result = inspect_elf(make_elf64_with_needed())
    assert result["abi"] == "arm64-v8a"
    assert result["needed_libraries"] == ["libc.so"]
    assert result["dynamic_dependencies_inspected"] is True


def test_non_elf_is_rejected():
    try:
        inspect_elf(b"not an ELF")
    except ValueError as exc:
        assert "ELF" in str(exc)
    else:
        raise AssertionError("expected ValueError")


import pytest


def test_rejects_program_header_table_outside_file():
    data = bytearray(64)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 52, 64)
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 0x1000)
    struct.pack_into("<HH", data, 54, 56, 1)
    with pytest.raises(ValueError, match="program header table"):
        inspect_elf(bytes(data))


def test_rejects_dynamic_segment_outside_file():
    data = bytearray(256)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 52, 64)
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 1)
    struct.pack_into("<IIQQQQQQ", data, 64, 2, 4, 240, 0x400000, 0, 64, 64, 8)
    with pytest.raises(ValueError, match="dynamic segment"):
        inspect_elf(bytes(data))


def make_elf64_with_dynamic_symbols():
    data = bytearray(768)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 52, 64)
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 40, 512)
    struct.pack_into("<HH", data, 58, 64, 3)
    strings = b"\x00__android_log_print\x00JNI_OnLoad\x00"
    data[256:256 + len(strings)] = strings
    # Three entries: null, undefined imported function, defined exported function.
    struct.pack_into("<IBBHQQ", data, 320, 0, 0, 0, 0, 0, 0)
    struct.pack_into("<IBBHQQ", data, 344, 1, 0x12, 0, 0, 0, 0)
    struct.pack_into("<IBBHQQ", data, 368, 21, 0x12, 0, 1, 0x1000, 16)
    # Section 1: .dynstr; section 2: .dynsym linked to section 1.
    struct.pack_into("<IIQQQQIIQQ", data, 576, 0, 3, 0, 0, 256, len(strings), 0, 0, 1, 0)
    struct.pack_into("<IIQQQQIIQQ", data, 640, 0, 11, 0, 0, 320, 72, 1, 0, 8, 24)
    return bytes(data)


def test_extracts_undefined_and_exported_dynamic_symbols():
    result = inspect_elf(make_elf64_with_dynamic_symbols())
    assert result["dynamic_symbol_table_present"] is True
    assert result["dynamic_symbols_inspected"] is True
    assert result["undefined_symbols"] == ["__android_log_print"]
    assert result["exported_symbols"] == ["JNI_OnLoad"]


def test_reports_dynamic_symbols_unavailable_when_section_headers_are_stripped():
    result = inspect_elf(make_elf64_with_needed())
    assert result["dynamic_symbol_table_present"] is False
    assert result["dynamic_symbols_inspected"] is False
    assert result["undefined_symbols"] == []
    assert result["exported_symbols"] == []


def test_rejects_dynamic_symbol_table_outside_file():
    data = bytearray(make_elf64_with_dynamic_symbols())
    struct.pack_into("<Q", data, 640 + 24, 0x100000)
    with pytest.raises(ValueError, match="dynamic symbol table exceeds"):
        inspect_elf(bytes(data))


def make_elf64_stripped_with_gnu_hash():
    data = bytearray(1536)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 52, 64)
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 2)
    # PT_LOAD maps virtual addresses starting at 0x400000 to file offset 512.
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 4, 512, 0x400000, 0, 1024, 1024, 1)
    # PT_DYNAMIC is stored at file offset 256.
    struct.pack_into("<IIQQQQQQ", data, 120, 2, 6, 256, 0x3fff00, 0, 96, 96, 8)
    dynamic = [
        (5, 0x400200), (10, 12), (6, 0x400100), (11, 24),
        (0x6FFFFEF5, 0x400300), (0, 0),
    ]
    for index, entry in enumerate(dynamic):
        struct.pack_into("<qQ", data, 256 + index * 16, *entry)
    # .dynsym: null entry and one undefined import.
    struct.pack_into("<IBBHQQ", data, 768, 0, 0, 0, 0, 0, 0)
    struct.pack_into("<IBBHQQ", data, 792, 1, 0x12, 0, 0, 0, 0)
    data[1024:1035] = b"\x00libfoo.so\x00"
    # GNU hash: one bucket, first hashed symbol is index 1, one bloom word, one terminal chain entry.
    struct.pack_into("<IIII", data, 1280, 1, 1, 1, 5)
    struct.pack_into("<Q", data, 1296, 0)
    struct.pack_into("<I", data, 1304, 1)
    struct.pack_into("<I", data, 1308, 1)
    return bytes(data)


def test_reads_dynamic_symbols_from_gnu_hash_when_section_headers_are_absent():
    result = inspect_elf(make_elf64_stripped_with_gnu_hash())
    assert result["dynamic_symbol_table_present"] is True
    assert result["dynamic_symbols_inspected"] is True
    assert result["undefined_symbols"] == ["libfoo.so"]
    assert result["exported_symbols"] == []


def test_reads_dynamic_symbols_from_sysv_hash_when_section_headers_are_absent():
    data = bytearray(make_elf64_stripped_with_gnu_hash())
    struct.pack_into("<qQ", data, 256 + 4 * 16, 4, 0x400300)
    # SysV hash header: one bucket, two dynamic symbols (including STN_UNDEF).
    struct.pack_into("<II", data, 1280, 1, 2)
    struct.pack_into("<I", data, 1288, 1)
    struct.pack_into("<II", data, 1292, 0, 0)
    result = inspect_elf(bytes(data))
    assert result["dynamic_symbol_table_present"] is True
    assert result["dynamic_symbols_inspected"] is True
    assert result["undefined_symbols"] == ["libfoo.so"]


def test_resolves_versioned_undefined_symbol_from_verneed():
    data = bytearray(make_elf64_stripped_with_gnu_hash())
    # Expand PT_DYNAMIC to include DT_VERSYM, DT_VERNEED and DT_VERNEEDNUM.
    struct.pack_into("<Q", data, 120 + 32, 144)
    struct.pack_into("<Q", data, 120 + 40, 144)
    entries = [
        (5, 0x400200), (10, 31), (6, 0x400100), (11, 24),
        (0x6FFFFEF5, 0x400300), (0x6FFFFFF0, 0x400340),
        (0x6FFFFFFE, 0x400360), (0x6FFFFFFF, 1), (0, 0),
    ]
    for index, entry in enumerate(entries):
        struct.pack_into("<qQ", data, 256 + index * 16, *entry)
    strings = b"\x00foo_init\x00libfoo.so\x00LIBFOO_1.0\x00"
    data[1024:1024 + len(strings)] = strings
    struct.pack_into("<IBBHQQ", data, 792, 1, 0x12, 0, 0, 0, 0)
    # Version symbol index 2 for dynsym[1].
    struct.pack_into("<HH", data, 1344, 0, 2)
    # Elf_Verneed: version=1, cnt=1, file=libfoo.so, aux=16, next=0.
    struct.pack_into("<HHIII", data, 1376, 1, 1, 10, 16, 0)
    # Elf_Vernaux: hash=0, flags=0, other=2, name=LIBFOO_1.0, next=0.
    struct.pack_into("<IHHII", data, 1392, 0, 0, 2, 20, 0)
    result = inspect_elf(bytes(data))
    assert result["symbol_version_table_present"] is True
    assert result["symbol_versions_inspected"] is True
    assert result["symbol_versions"] == [{
        "symbol_index": 1,
        "symbol": "foo_init",
        "version_index": 2,
        "version": "LIBFOO_1.0",
        "library": "libfoo.so",
    }]
    assert result["unresolved_symbol_version_indices"] == []


def test_reports_missing_symbol_version_table_explicitly():
    result = inspect_elf(make_elf64_stripped_with_gnu_hash())
    assert result["symbol_version_table_present"] is False
    assert result["symbol_versions_inspected"] is False
    assert result["symbol_versions"] == []


def test_resolves_versioned_export_from_verdef():
    data = bytearray(make_elf64_stripped_with_gnu_hash())
    struct.pack_into("<Q", data, 120 + 32, 144)
    struct.pack_into("<Q", data, 120 + 40, 144)
    entries = [
        (5, 0x400200), (10, 26), (6, 0x400100), (11, 24),
        (0x6FFFFEF5, 0x400300), (0x6FFFFFF0, 0x400340),
        (0x6FFFFFFC, 0x400360), (0x6FFFFFFD, 1), (0, 0),
    ]
    for index, entry in enumerate(entries):
        struct.pack_into("<qQ", data, 256 + index * 16, *entry)
    strings = b"\x00foo_export\x00LIBAPKSIM_1.0\x00"
    data[1024:1024 + len(strings)] = strings
    struct.pack_into("<IBBHQQ", data, 792, 1, 0x12, 0, 1, 0x1000, 16)
    struct.pack_into("<HH", data, 1344, 0, 2)
    # Elf_Verdef with one Verdaux entry.
    struct.pack_into("<HHHHIII", data, 1376, 1, 0, 2, 1, 0, 20, 0)
    struct.pack_into("<II", data, 1396, 12, 0)
    result = inspect_elf(bytes(data))
    assert result["symbol_versions"] == [{
        "symbol_index": 1,
        "symbol": "foo_export",
        "version_index": 2,
        "version": "LIBAPKSIM_1.0",
        "library": "self",
    }]


def test_rejects_version_table_outside_loadable_segment():
    data = bytearray(make_elf64_stripped_with_gnu_hash())
    struct.pack_into("<Q", data, 120 + 32, 128)
    struct.pack_into("<Q", data, 120 + 40, 128)
    entries = [
        (5, 0x400200), (10, 12), (6, 0x400100), (11, 24),
        (0x6FFFFEF5, 0x400300), (0x6FFFFFF0, 0x500000), (0, 0),
    ]
    for index, entry in enumerate(entries):
        struct.pack_into("<qQ", data, 256 + index * 16, *entry)
    with pytest.raises(ValueError, match="version table is outside loadable segments"):
        inspect_elf(bytes(data))


def make_elf64_with_dynamic_metadata():
    data = bytearray(1024)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 52, 64)
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 2)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 4, 512, 0x400000, 0, 512, 512, 1)
    struct.pack_into("<IIQQQQQQ", data, 120, 2, 4, 256, 0x3fff80, 0, 112, 112, 8)
    strings = b"\x00libcodec.so\x00libapp.so\x00$ORIGIN/lib\x00$ORIGIN/../lib\x00"
    data[576:576 + len(strings)] = strings
    entries = [
        (1, strings.index(b"libcodec.so")),
        (5, 0x400040),
        (10, len(strings)),
        (14, strings.index(b"libapp.so")),
        (15, strings.index(b"$ORIGIN/lib")),
        (29, strings.index(b"$ORIGIN/../lib")),
        (0, 0),
    ]
    for index, entry in enumerate(entries):
        struct.pack_into("<qQ", data, 256 + index * 16, *entry)
    return bytes(data)


def test_extracts_elf_soname_rpath_and_runpath_with_bounded_strings():
    result = inspect_elf(make_elf64_with_dynamic_metadata())
    assert result["needed_libraries"] == ["libcodec.so"]
    assert result["soname"] == "libapp.so"
    assert result["rpath"] == "$ORIGIN/lib"
    assert result["runpath"] == "$ORIGIN/../lib"


def test_rejects_dynamic_string_table_outside_loadable_segment():
    data = bytearray(make_elf64_with_dynamic_metadata())
    struct.pack_into("<Q", data, 256 + 2 * 16 + 8, 0x1000)
    with pytest.raises(ValueError, match="dynamic string table exceeds loadable segment"):
        inspect_elf(bytes(data))
