import struct

import pytest

from apksimx.axml import AxmlError, parse_binary_manifest, parse_resource_table_string_values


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
        if len(item) >= 3 and item[2] == "reference":
            raw_index = strings.index(item[3]) if len(item) >= 4 else 0xFFFFFFFF
            struct.pack_into("<III", chunk, pos, 0xFFFFFFFF, strings.index(attr_name), raw_index)
            struct.pack_into("<HBBI", chunk, pos + 12, 8, 0, 0x01, value)
        elif len(item) >= 3 and item[2] == "boolean":
            struct.pack_into("<III", chunk, pos, 0xFFFFFFFF, strings.index(attr_name), 0xFFFFFFFF)
            struct.pack_into("<HBBI", chunk, pos + 12, 8, 0, 0x12, int(bool(value)))
        else:
            struct.pack_into("<III", chunk, pos, 0xFFFFFFFF, strings.index(attr_name), strings.index(value))
            struct.pack_into("<HBBI", chunk, pos + 12, 8, 0, 3, strings.index(value))
    return bytes(chunk)


def binary_xml(strings, elements):
    pool = string_pool(strings)
    chunks = [pool] + [start_element(strings, name, attrs) for name, attrs in elements]
    body = b"".join(chunks)
    return struct.pack("<HHI", 3, 8, 8 + len(body)) + body



def resource_table_string(resource_id, value, layout="dense", entry_index=0):
    global_pool = string_pool([value])
    type_pool = string_pool(["string"])
    key_pool = string_pool(["app_process"])

    type_chunk = bytearray(40)
    struct.pack_into("<HHI", type_chunk, 0, 0x0201, 20, 40)
    flags = {"dense": 0, "sparse": 0x01, "offset16": 0x02}[layout]
    struct.pack_into("<BBHII", type_chunk, 8, (resource_id >> 16) & 0xFF, flags, 0, 1, 24)
    if layout == "sparse":
        struct.pack_into("<HH", type_chunk, 20, entry_index, 0)
    elif layout == "offset16":
        struct.pack_into("<H", type_chunk, 20, 0)
    else:
        struct.pack_into("<I", type_chunk, 20, 0)
    struct.pack_into("<HHI", type_chunk, 24, 8, 0, 0)
    struct.pack_into("<HBBI", type_chunk, 32, 8, 0, 3, 0)

    package_size = 288 + len(type_pool) + len(key_pool) + len(type_chunk)
    package = bytearray(package_size)
    struct.pack_into("<HHI", package, 0, 0x0200, 288, package_size)
    struct.pack_into("<I", package, 8, (resource_id >> 24) & 0xFF)
    package_name = "com.example.app".encode("utf-16le")
    package[12:12 + len(package_name)] = package_name
    type_offset = 288
    key_offset = type_offset + len(type_pool)
    struct.pack_into("<I", package, 268, type_offset)
    struct.pack_into("<I", package, 276, key_offset)
    struct.pack_into("<I", package, 284, 0)
    package[type_offset:type_offset + len(type_pool)] = type_pool
    package[key_offset:key_offset + len(key_pool)] = key_pool
    cursor = key_offset + len(key_pool)
    package[cursor:cursor + len(type_chunk)] = type_chunk

    body = global_pool + bytes(package)
    table = struct.pack("<HHII", 0x0002, 12, 12 + len(body), 1) + body
    return table



def resource_table_string_with_variant(resource_id, default_value, variant_value):
    values = [variant_value] if default_value is None else [default_value, variant_value]
    global_pool = string_pool(values)
    type_pool = string_pool(["string"])
    key_pool = string_pool(["app_process"])

    def type_chunk(value_index, localized=False):
        header_size = 84 if localized else 20
        entries_start = header_size + 4
        chunk_size = entries_start + 16
        chunk = bytearray(chunk_size)
        struct.pack_into("<HHI", chunk, 0, 0x0201, header_size, chunk_size)
        struct.pack_into("<BBHII", chunk, 8, (resource_id >> 16) & 0xFF, 0, 0, 1, entries_start)
        if localized:
            struct.pack_into("<I", chunk, 20, 64)
            chunk[24] = 1  # non-default configuration marker
        struct.pack_into("<I", chunk, header_size, 0)
        struct.pack_into("<HHI", chunk, entries_start, 8, 0, 0)
        struct.pack_into("<HBBI", chunk, entries_start + 8, 8, 0, 3, value_index)
        return bytes(chunk)

    default_chunk = type_chunk(0) if default_value is not None else None
    variant_chunk = type_chunk(0 if default_value is None else 1, localized=True)
    package_size = 288 + len(type_pool) + len(key_pool) + len(variant_chunk) + (len(default_chunk) if default_chunk else 0)
    package = bytearray(package_size)
    struct.pack_into("<HHI", package, 0, 0x0200, 288, package_size)
    struct.pack_into("<I", package, 8, (resource_id >> 24) & 0xFF)
    package_name = "com.example.app".encode("utf-16le")
    package[12:12 + len(package_name)] = package_name
    type_offset = 288
    key_offset = type_offset + len(type_pool)
    struct.pack_into("<I", package, 268, type_offset)
    struct.pack_into("<I", package, 276, key_offset)
    package[type_offset:type_offset + len(type_pool)] = type_pool
    package[key_offset:key_offset + len(key_pool)] = key_pool
    cursor = key_offset + len(key_pool)
    package[cursor:cursor + len(variant_chunk)] = variant_chunk
    cursor += len(variant_chunk)
    if default_chunk is not None:
        package[cursor:cursor + len(default_chunk)] = default_chunk
    body = global_pool + bytes(package)
    return struct.pack("<HHII", 0x0002, 12, 12 + len(body), 1) + body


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
        "service", "name", "com.example.SyncService", "process", "@string/app_process",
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


def test_parses_simple_string_values_from_resources_arsc():
    resource_id = 0x7F010000
    table = resource_table_string(resource_id, "com.example.app:remote")
    values = parse_resource_table_string_values(table)
    assert values == {resource_id: "com.example.app:remote"}


def test_resolves_manifest_process_resource_reference_from_resources_arsc():
    resource_id = 0x7F010000
    strings = [
        "manifest", "package", "com.example.app",
        "service", "name", "com.example.SyncService", "process", "@string/app_process",
    ]
    manifest = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("service", [
            ("name", "com.example.SyncService"),
            ("process", resource_id, "reference", "@string/app_process"),
        ]),
    ])
    result = parse_binary_manifest(manifest, resource_table_string(resource_id, ":remote"))
    service = next(item for item in result["components"] if item["type"] == "service")
    assert service["process"] == "@0x7f010000"
    assert service["resolved_process"] == "com.example.app:remote"
    assert result["processes"] == ["com.example.app", "com.example.app:remote"]
    assert result["unresolved_process_references"] == []
    assert result["process_resolution_complete"] is True


def test_default_resource_configuration_wins_over_variant():
    resource_id = 0x7F010000
    table = resource_table_string_with_variant(resource_id, "com.example.app:remote", "localized-value")
    assert parse_resource_table_string_values(table) == {
        resource_id: "com.example.app:remote",
    }


def test_manifest_reports_provider_authorities_and_process_groups():
    strings = [
        "manifest", "package", "com.example.app",
        "application", "activity", "name", "com.example.MainActivity",
        "provider", "com.example.InitProvider",
        "authorities", "com.example.app.init", "process", ":remote",
        "exported", "permission", "com.example.READ",
        "isolatedProcess",
    ]
    manifest = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("application", []),
        ("activity", [("name", "com.example.MainActivity")]),
        ("provider", [
            ("name", "com.example.InitProvider"),
            ("authorities", "com.example.app.init"),
            ("process", ":remote"),
            ("exported", True, "boolean"),
            ("permission", "com.example.READ"),
            ("isolatedProcess", False, "boolean"),
        ]),
    ])
    result = parse_binary_manifest(manifest)
    assert result["provider_count"] == 1
    assert result["providers"] == [{
        "name": "com.example.InitProvider",
        "authorities": "com.example.app.init",
        "process": "com.example.app:remote",
        "declared_process": ":remote",
        "exported": True,
        "permission": "com.example.READ",
        "readPermission": None,
        "writePermission": None,
        "grantUriPermissions": None,
        "multiprocess": None,
        "initOrder": None,
        "isolatedProcess": False,
    }]
    assert result["process_groups"]["com.example.app:remote"] == [{
        "type": "provider", "name": "com.example.InitProvider",
    }]
    assert result["process_groups"]["com.example.app"] == [{
        "type": "activity", "name": "com.example.MainActivity",
    }]
    assert result["has_multiple_processes"] is True
    assert result["isolated_process_components"] == []


def test_runtime_compatibility_flags_provider_in_secondary_process_as_unsupported():
    strings = [
        "manifest", "package", "com.example.app", "provider", "name",
        "com.example.RemoteProvider", "authorities", "com.example.remote",
        "process", ":remote",
    ]
    manifest = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("provider", [
            ("name", "com.example.RemoteProvider"),
            ("authorities", "com.example.remote"),
            ("process", ":remote"),
        ]),
    ])
    result = parse_binary_manifest(manifest)
    compatibility = result["runtime_compatibility"]
    assert compatibility["process_model"] == "single_process_per_app"
    assert compatibility["declared_processes"] == ["com.example.app", "com.example.app:remote"]
    assert compatibility["declared_process_count"] == 2
    assert compatibility["requires_multiple_processes"] is True
    assert compatibility["multi_process_status"] == "unsupported"


def test_provider_read_and_write_permissions_are_preserved():
    strings = [
        "manifest", "package", "com.example.app", "provider", "name",
        "com.example.DataProvider", "authorities", "com.example.data",
        "readPermission", "com.example.READ", "writePermission", "com.example.WRITE",
    ]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("provider", [
            ("name", "com.example.DataProvider"),
            ("authorities", "com.example.data"),
            ("readPermission", "com.example.READ"),
            ("writePermission", "com.example.WRITE"),
        ]),
    ])
    result = parse_binary_manifest(data)
    provider = result["providers"][0]
    assert provider["readPermission"] == "com.example.READ"
    assert provider["writePermission"] == "com.example.WRITE"
    component = result["components"][0]
    assert component["readPermission"] == "com.example.READ"
    assert component["writePermission"] == "com.example.WRITE"


def test_application_process_is_included_without_components():
    strings = ["manifest", "package", "com.example.app", "application", "process", ":main"]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("application", [("process", ":main")]),
    ])
    result = parse_binary_manifest(data)
    assert result["processes"] == ["com.example.app:main"]
    assert result["process_groups"] == {"com.example.app:main": []}
    assert result["has_multiple_processes"] is False
    assert result["runtime_compatibility"]["declared_process_count"] == 1


def test_application_process_counts_toward_multiple_process_requirement():
    strings = [
        "manifest", "package", "com.example.app", "application", "process", ":main",
        "service", "name", "com.example.SyncService", "com.example.app:sync",
    ]
    data = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("application", [("process", ":main")]),
        ("service", [("name", "com.example.SyncService"), ("process", "com.example.app:sync")]),
    ])
    result = parse_binary_manifest(data)
    assert result["processes"] == ["com.example.app:main", "com.example.app:sync"]
    assert result["has_multiple_processes"] is True
    assert result["runtime_compatibility"]["requires_multiple_processes"] is True


def test_process_execution_plan_distinguishes_primary_and_secondary_processes():
    strings = [
        "manifest", "package", "com.example.app",
        "application", "process", ":main",
        "activity", "name", "com.example.MainActivity",
        "service", "com.example.SyncService", ":sync",
        "provider", "com.example.RemoteProvider", "authorities", "com.example.remote",
    ]
    manifest = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("application", [("process", ":main")]),
        ("activity", [("name", "com.example.MainActivity")]),
        ("service", [("name", "com.example.SyncService"), ("process", ":sync")]),
        ("provider", [
            ("name", "com.example.RemoteProvider"),
            ("authorities", "com.example.remote"),
            ("process", ":sync"),
        ]),
    ])
    result = parse_binary_manifest(manifest)
    plan = result["process_execution_plan"]
    assert plan["primary_process"] == "com.example.app:main"
    assert plan["status"] == "unsupported"
    assert plan["required_capabilities"] == ["secondary_process"]
    assert plan["processes"] == [
        {
            "name": "com.example.app:main",
            "role": "primary",
            "launch_status": "primary_process",
            "components": [{"type": "activity", "name": "com.example.MainActivity", "isolated_process": False}],
        },
        {
            "name": "com.example.app:sync",
            "role": "secondary",
            "launch_status": "unsupported_secondary_process",
            "components": [
                {"type": "service", "name": "com.example.SyncService", "isolated_process": False},
                {"type": "provider", "name": "com.example.RemoteProvider", "isolated_process": False},
            ],
        },
    ]


def test_isolated_process_requires_isolation_even_without_a_second_declared_process():
    strings = [
        "manifest", "package", "com.example.app",
        "service", "name", "com.example.IsolatedService", "isolatedProcess",
    ]
    manifest = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("service", [
            ("name", "com.example.IsolatedService"),
            ("isolatedProcess", True, "boolean"),
        ]),
    ])
    result = parse_binary_manifest(manifest)
    compatibility = result["runtime_compatibility"]
    plan = result["process_execution_plan"]
    assert result["has_multiple_processes"] is False
    assert compatibility["requires_multiple_processes"] is False
    assert compatibility["requires_process_isolation"] is True
    assert compatibility["multi_process_status"] == "unsupported"
    assert plan["required_capabilities"] == ["isolated_process"]
    assert plan["status"] == "unsupported"
    assert plan["isolated_components"] == [{
        "type": "service",
        "name": "com.example.IsolatedService",
        "process": "com.example.app",
    }]


def test_extracts_feature_split_and_uses_split_dependencies():
    strings = [
        "manifest", "package", "com.example.app", "split", "feature_chat",
        "isFeatureSplit", "uses-split", "name", "feature_core",
    ]
    data = binary_xml(strings, [
        ("manifest", [
            ("package", "com.example.app"),
            ("split", "feature_chat"),
            ("isFeatureSplit", True, "boolean"),
        ]),
        ("uses-split", [("name", "feature_core")]),
    ])
    result = parse_binary_manifest(data)
    assert result["split"] == {
        "name": "feature_chat",
        "kind": "feature",
        "is_base": False,
        "is_feature_split": True,
        "config_for_split": None,
        "uses_splits": ["feature_core"],
    }


def test_extracts_configuration_split_target():
    strings = [
        "manifest", "package", "com.example.app", "split", "config.xxhdpi",
        "configForSplit", "feature_chat", "isFeatureSplit",
    ]
    data = binary_xml(strings, [
        ("manifest", [
            ("package", "com.example.app"),
            ("split", "config.xxhdpi"),
            ("configForSplit", "feature_chat"),
            ("isFeatureSplit", False, "boolean"),
        ]),
    ])
    result = parse_binary_manifest(data)
    assert result["split"]["kind"] == "configuration"
    assert result["split"]["config_for_split"] == "feature_chat"
    assert result["split"]["is_base"] is False


def test_base_manifest_reports_base_split_metadata():
    strings = ["manifest", "package", "com.example.app"]
    data = binary_xml(strings, [("manifest", [("package", "com.example.app")])])
    result = parse_binary_manifest(data)
    assert result["split"] == {
        "name": None,
        "kind": "base",
        "is_base": True,
        "is_feature_split": False,
        "config_for_split": None,
        "uses_splits": [],
    }


@pytest.mark.parametrize("layout", ["sparse", "offset16"])
def test_resolves_simple_string_resources_from_sparse_and_offset16_type_chunks(layout):
    resource_id = 0x7F010000
    table = resource_table_string(resource_id, "com.example.app:split", layout=layout)
    values = parse_resource_table_string_values(table)
    assert values == {resource_id: "com.example.app:split"}


def test_rejects_resource_type_with_conflicting_sparse_and_offset16_flags():
    resource_id = 0x7F010000
    table = bytearray(resource_table_string(resource_id, "com.example.app:split", layout="sparse"))
    # Locate the synthetic type chunk by its unique chunk header.
    type_start = table.index(struct.pack("<HHI", 0x0201, 20, 40))
    table[type_start + 9] = 0x03
    with pytest.raises(AxmlError, match="cannot combine sparse and offset16"):
        parse_resource_table_string_values(bytes(table))


def test_sparse_resource_entry_uses_declared_entry_index():
    resource_id = 0x7F010000
    table = resource_table_string(
        resource_id,
        "com.example.app:nonzero",
        layout="sparse",
        entry_index=7,
    )
    assert parse_resource_table_string_values(table) == {
        resource_id + 7: "com.example.app:nonzero",
    }


def _replace_pool_chunk(xml: bytes, pool: bytes) -> bytes:
    return struct.pack("<HHI", 3, 8, 8 + len(pool)) + pool


def test_rejects_string_pool_missing_utf8_terminator():
    pool = bytearray(string_pool(["x"]))
    pool[-1] = 0x41
    with pytest.raises(AxmlError, match="unterminated UTF-8"):
        parse_binary_manifest(_replace_pool_chunk(b"", bytes(pool)))


def test_rejects_truncated_extended_utf8_length_prefix():
    pool = bytearray(string_pool(["x"]))
    strings_start = struct.unpack_from("<I", pool, 20)[0]
    pool[strings_start] = 0x80
    pool = pool[:strings_start + 1]
    struct.pack_into("<I", pool, 4, len(pool))
    with pytest.raises(AxmlError, match="extended UTF-8 string length"):
        parse_binary_manifest(_replace_pool_chunk(b"", bytes(pool)))


def test_rejects_utf8_string_with_mismatched_utf16_length():
    pool = bytearray(string_pool(["x"]))
    strings_start = struct.unpack_from("<I", pool, 20)[0]
    pool[strings_start] = 0x02
    with pytest.raises(AxmlError, match="UTF-16 length mismatch"):
        parse_binary_manifest(_replace_pool_chunk(b"", bytes(pool)))


def test_rejects_invalid_utf8_payload_with_domain_error():
    pool = bytearray(string_pool(["x"]))
    strings_start = struct.unpack_from("<I", pool, 20)[0]
    pool[strings_start + 2] = 0xFF
    with pytest.raises(AxmlError, match="invalid UTF-8"):
        parse_binary_manifest(_replace_pool_chunk(b"", bytes(pool)))


def test_rejects_attribute_typed_string_index_outside_string_pool():
    strings = ["manifest", "package", "com.example.app"]
    data = bytearray(binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
    ]))
    # The first start-element follows the string pool.
    pool_size = struct.unpack_from("<I", data, 12)[0]
    element_pos = 8 + pool_size
    attribute_pos = element_pos + 36
    struct.pack_into("<I", data, attribute_pos + 16, 0xFFFFFFFE)
    with pytest.raises(AxmlError, match="typed attribute string index"):
        parse_binary_manifest(bytes(data))


def test_rejects_attribute_raw_string_index_outside_string_pool():
    strings = ["manifest", "package", "com.example.app"]
    data = bytearray(binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
    ]))
    pool_size = struct.unpack_from("<I", data, 12)[0]
    element_pos = 8 + pool_size
    attribute_pos = element_pos + 36
    struct.pack_into("<I", data, attribute_pos + 8, 0xFFFFFFFE)
    with pytest.raises(AxmlError, match="raw string index"):
        parse_binary_manifest(bytes(data))

def utf16_string_pool(raw_string: bytes, code_units: int) -> bytes:
    encoded = struct.pack("<H", code_units) + raw_string + b"\x00\x00"
    strings_start = 32
    chunk = bytearray(strings_start + len(encoded))
    struct.pack_into("<HHI", chunk, 0, 1, 28, len(chunk))
    struct.pack_into("<IIIII", chunk, 8, 1, 0, 0, strings_start, 0)
    struct.pack_into("<I", chunk, 28, 0)
    chunk[strings_start:] = encoded
    return bytes(chunk)


def test_rejects_utf16_string_missing_terminator():
    pool = bytearray(utf16_string_pool("hello".encode("utf-16le"), 5))
    pool[-2:] = b"\x41\x00"
    with pytest.raises(AxmlError, match="unterminated UTF-16"):
        parse_binary_manifest(_replace_pool_chunk(b"", bytes(pool)))


def test_rejects_invalid_utf16_surrogate_sequence():
    pool = utf16_string_pool(b"\x00\xd8", 1)
    with pytest.raises(AxmlError, match="invalid UTF-16"):
        parse_binary_manifest(_replace_pool_chunk(b"", pool))


def test_rejects_truncated_extended_utf16_length_prefix():
    pool = bytearray(34)
    struct.pack_into("<HHI", pool, 0, 1, 28, len(pool))
    struct.pack_into("<IIIII", pool, 8, 1, 0, 0, 32, 0)
    struct.pack_into("<I", pool, 28, 0)
    struct.pack_into("<H", pool, 32, 0x8000)
    with pytest.raises(AxmlError, match="truncated 16-bit field"):
        parse_binary_manifest(_replace_pool_chunk(b"", bytes(pool)))


def test_non_default_only_resource_is_not_used_as_default_fallback():
    resource_id = 0x7F010000
    table = resource_table_string_with_variant(resource_id, None, "localized-value")
    assert parse_resource_table_string_values(table) == {}


def test_manifest_keeps_non_default_only_process_resource_unresolved():
    resource_id = 0x7F010000
    strings = [
        "manifest", "package", "com.example.app",
        "service", "name", "com.example.SyncService", "process", "@string/app_process",
    ]
    manifest = binary_xml(strings, [
        ("manifest", [("package", "com.example.app")]),
        ("service", [
            ("name", "com.example.SyncService"),
            ("process", resource_id, "reference", "@string/app_process"),
        ]),
    ])
    result = parse_binary_manifest(
        manifest,
        resource_table_string_with_variant(resource_id, None, "com.example.app:localized"),
    )
    service = next(item for item in result["components"] if item["type"] == "service")
    assert service["resolved_process"] is None
    assert result["unresolved_process_references"] == ["@0x7f010000"]
    assert result["process_resolution_complete"] is False
