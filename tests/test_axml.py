import struct

import pytest

from apksimx.axml import AxmlError, parse_binary_manifest


def string_pool(values):
    encoded = bytearray()
    offsets = []
    for value in values:
        raw = value.encode("utf-8")
        offsets.append(len(encoded))
        encoded.extend(bytes((len(value), len(raw))))
        encoded.extend(raw)
        encoded.append(0)
    strings_start = 28 + 4 * len(values)
    size = strings_start + len(encoded)
    chunk = bytearray(size)
    struct.pack_into("<HHI", chunk, 0, 1, 28, size)
    struct.pack_into("<IIIII", chunk, 8, len(values), 0, 0x100, strings_start, 0)
    for i, offset in enumerate(offsets):
        struct.pack_into("<I", chunk, 28 + i * 4, offset)
    chunk[strings_start:] = encoded
    return bytes(chunk)


def start_element(strings, name, attrs):
    # attrs: list of (attribute-name, string-value)
    size = 36 + 20 * len(attrs)
    chunk = bytearray(size)
    struct.pack_into("<HHI", chunk, 0, 0x0102, 16, size)
    struct.pack_into("<II", chunk, 8, 1, 0xFFFFFFFF)
    struct.pack_into("<II", chunk, 16, 0xFFFFFFFF, strings.index(name))
    struct.pack_into("<HHHHHH", chunk, 24, 20, 20, len(attrs), 0, 0, 0)
    for i, item in enumerate(attrs):
        attr_name, value = item[:2]
        pos = 36 + i * 20
        if len(item) == 3 and item[2] == "reference":
            struct.pack_into("<III", chunk, pos, 0xFFFFFFFF, strings.index(attr_name), 0xFFFFFFFF)
            struct.pack_into("<HBBI", chunk, pos + 12, 8, 0, 0x01, value)
        else:
            struct.pack_into("<III", chunk, pos, 0xFFFFFFFF, strings.index(attr_name), strings.index(value))
            struct.pack_into("<HBBI", chunk, pos + 12, 8, 0, 3, strings.index(value))
    return bytes(chunk)


def binary_xml(strings, elements):
    pool = string_pool(strings)
    chunks = [pool] + [start_element(strings, name, attrs) for name, attrs in elements]
    body = b"".join(chunks)
    return struct.pack("<HHI", 3, 8, 8 + len(body)) + body


def test_extracts_package_and_permissions():
    strings = ["manifest", "package", "com.example.app", "uses-permission", "name", "android.permission.INTERNET"]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("uses-permission", [("name", "android.permission.INTERNET")]),
    ])
    result = parse_binary_manifest(data)
    assert result["package"] == "com.example.app"
    assert result["permissions"] == ["android.permission.INTERNET"]
    assert result["element_count"] == 2


def test_rejects_plain_xml():
    with pytest.raises(AxmlError, match="binary XML"):
        parse_binary_manifest(b"<manifest/>")


def test_extracts_component_processes_and_provider_authorities():
    strings = [
        "manifest", "package", "com.example.app",
        "application", "process", ":main",
        "activity", "name", "com.example.MainActivity",
        "service", "com.example.SyncService", ":sync",
        "provider", "com.example.DataProvider", "authorities", "com.example.app.data",
    ]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("application", [("process", ":main")]),
        ("activity", [("name", "com.example.MainActivity")]),
        ("service", [("name", "com.example.SyncService"), ("process", ":sync")]),
        ("provider", [("name", "com.example.DataProvider"), ("authorities", "com.example.app.data")]),
    ])
    result = parse_binary_manifest(data)
    assert result["application"]["resolved_process"] == "com.example.app:main"
    assert result["processes"] == ["com.example.app:main", "com.example.app:sync"]
    assert result["has_multiple_processes"] is True
    assert result["component_count"] == 3
    provider = next(item for item in result["components"] if item["type"] == "provider")
    assert provider["authorities"] == "com.example.app.data"
    assert provider["resolved_process"] == "com.example.app:main"


def test_component_process_defaults_to_manifest_package():
    strings = ["manifest", "package", "com.example.app", "service", "name", "com.example.SyncService"]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("service", [("name", "com.example.SyncService")]),
    ])
    result = parse_binary_manifest(data)
    assert result["processes"] == ["com.example.app"]
    assert result["has_multiple_processes"] is False


def test_reports_unresolved_resource_reference_in_component_process():
    strings = [
        "manifest", "package", "com.example.app",
        "service", "name", "com.example.SyncService", "process",
    ]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("service", [
            ("name", "com.example.SyncService"),
            ("process", 0x7F123456, "reference"),
        ]),
    ])
    result = parse_binary_manifest(data)
    service = next(item for item in result["components"] if item["type"] == "service")
    assert service["process"] == "@0x7f123456"
    assert service["resolved_process"] is None
    assert result["unresolved_process_references"] == ["@0x7f123456"]
    assert result["process_resolution_complete"] is False
