import struct

from apksimx.elf import inspect_elf


def make_elf64_with_needed(name=b"libc.so"):
    data = bytearray(768)
    data[:4] = bytes((127, 69, 76, 70))
    data[4:6] = bytes((2, 1))
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 2)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 4, 512, 0x400000, 0, 128, 128, 4096)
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
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 0x1000)
    struct.pack_into("<HH", data, 54, 56, 1)
    with pytest.raises(ValueError, match="program header table"):
        inspect_elf(bytes(data))


def test_rejects_dynamic_segment_outside_file():
    data = bytearray(256)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 1)
    struct.pack_into("<IIQQQQQQ", data, 64, 2, 4, 240, 0x400000, 0, 64, 64, 8)
    with pytest.raises(ValueError, match="dynamic segment"):
        inspect_elf(bytes(data))


def make_elf64_with_dynamic_symbols():
    data = bytearray(768)
    data[:6] = bytes((127, 69, 76, 70, 2, 1))
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 40, 512)
    struct.pack_into("<HH", data, 58, 64, 3)
    strings = b"\\x00__android_log_print\\x00JNI_OnLoad\\x00"
    data[256:256 + len(strings)] = strings
    # Three entries: null, undefined imported function, defined exported function.
    struct.pack_into("<IBBHQQ", data, 320, 0, 0, 0, 0, 0, 0)
    struct.pack_into("<IBBHQQ", data, 344, 1, 0x12, 0, 0, 0, 0)
    struct.pack_into("<IBBHQQ", data, 368, 22, 0x12, 0, 1, 0x1000, 16)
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
