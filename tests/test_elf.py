import struct

from apksimx.elf import inspect_elf


def make_elf64_with_needed(name=b"libc.so"):
    data = bytearray(768)
    data[:4] = bytes((127, 69, 76, 70))
    data[4:6] = bytes((2, 1))
    struct.pack_into("<H", data, 18, 183)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 2)
    # PT_LOAD maps file offset 512 to virtual address 0x400000.
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 4, 512, 0x400000, 0, 128, 128, 4096)
    # PT_DYNAMIC lives at file offset 256, separate from the program header table.
    struct.pack_into("<IIQQQQQQ", data, 120, 2, 4, 256, 0x3fff80, 0, 48, 48, 8)
    struct.pack_into("<qQ", data, 256, 1, 1)          # DT_NEEDED, string offset 1
    struct.pack_into("<qQ", data, 272, 5, 0x400040)  # DT_STRTAB
    struct.pack_into("<qQ", data, 288, 0, 0)         # DT_NULL
    data[576:576 + len(name) + 2] = b"\\0" + name + b"\\0"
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
