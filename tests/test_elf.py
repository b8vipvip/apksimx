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
