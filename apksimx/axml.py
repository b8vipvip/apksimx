"""Parser for Android's compiled binary XML (AXML) manifests."""
from __future__ import annotations

import struct
from typing import Any

RES_STRING_POOL_TYPE = 0x0001
RES_XML_START_ELEMENT_TYPE = 0x0102
NO_INDEX = 0xFFFFFFFF


class AxmlError(ValueError):
    """Raised for malformed or unsupported binary Android XML."""


def _u16(data: bytes, offset: int) -> int:
    if offset + 2 > len(data):
        raise AxmlError("truncated 16-bit field")
    return struct.unpack_from("<H", data, offset)[0]


def _u32(data: bytes, offset: int) -> int:
    if offset + 4 > len(data):
        raise AxmlError("truncated 32-bit field")
    return struct.unpack_from("<I", data, offset)[0]


def _length8(data: bytes, offset: int) -> tuple[int, int]:
    if offset < 0 or offset >= len(data):
        raise AxmlError("truncated UTF-8 string length")
    first = data[offset]
    if first & 0x80:
        if offset + 2 > len(data):
            raise AxmlError("truncated extended UTF-8 string length")
        return ((first & 0x7F) << 8) | data[offset + 1], offset + 2
    return first, offset + 1


def _length16(data: bytes, offset: int) -> tuple[int, int]:
    first = _u16(data, offset)
    if first & 0x8000:
        return ((first & 0x7FFF) << 16) | _u16(data, offset + 2), offset + 4
    return first, offset + 2


def _parse_string_pool(chunk: bytes) -> list[str]:
    if len(chunk) < 28:
        raise AxmlError("truncated string pool")
    header_size = _u16(chunk, 2)
    chunk_size = _u32(chunk, 4)
    string_count = _u32(chunk, 8)
    style_count = _u32(chunk, 12)
    flags = _u32(chunk, 16)
    strings_start = _u32(chunk, 20)
    styles_start = _u32(chunk, 24)
    offsets_start = header_size
    offsets_end = offsets_start + string_count * 4 + style_count * 4
    strings_end = styles_start if styles_start else chunk_size
    if (
        header_size < 28
        or chunk_size != len(chunk)
        or offsets_end > chunk_size
        or strings_start < offsets_end
        or strings_start > strings_end
        or strings_end > chunk_size
        or (styles_start and styles_start < strings_start)
    ):
        raise AxmlError("invalid string pool offsets")
    utf8 = bool(flags & 0x100)
    result = []
    for index in range(string_count):
        relative = _u32(chunk, offsets_start + index * 4)
        pos = strings_start + relative
        if pos < strings_start or pos >= strings_end:
            raise AxmlError("string offset outside pool")
        if utf8:
            utf16_length, pos = _length8(chunk, pos)
            byte_length, pos = _length8(chunk, pos)
            end = pos + byte_length
            if end >= strings_end or chunk[end] != 0:
                raise AxmlError("unterminated UTF-8 string")
            try:
                value = chunk[pos:end].decode("utf-8", errors="strict")
            except UnicodeDecodeError as exc:
                raise AxmlError("invalid UTF-8 string in pool") from exc
            if len(value.encode("utf-16le")) // 2 != utf16_length:
                raise AxmlError("UTF-8 string UTF-16 length mismatch")
            result.append(value)
        else:
            char_length, pos = _length16(chunk, pos)
            end = pos + char_length * 2
            if end + 2 > strings_end or chunk[end:end + 2] != b"\\x00\\x00":
                raise AxmlError("unterminated UTF-16 string")
            try:
                result.append(chunk[pos:end].decode("utf-16le", errors="strict"))
            except UnicodeDecodeError as exc:
                raise AxmlError("invalid UTF-16 string in pool") from exc
    return result


def _typed_value(data_type: int, data: int, strings: list[str]) -> Any:
    if data_type == 0x03:
        return strings[data] if data < len(strings) else None
    if data_type == 0x01:
        return f"@0x{data:08x}"
    if data_type == 0x02:
        return f"?0x{data:08x}"
    if data_type == 0x12:
        return bool(data)
    if data_type == 0x10:
        return data if data < 0x80000000 else data - 0x100000000
    if data_type == 0x11:
        return f"0x{data:08x}"
    return data



RES_TABLE_TYPE = 0x0002
RES_TABLE_PACKAGE_TYPE = 0x0200
RES_TABLE_TYPE_TYPE = 0x0201


def parse_resource_table_string_values(data: bytes) -> dict[int, str]:
    """Resolve simple string resources from a compiled Android resource table.

    Complex bags and non-string values are skipped deliberately. Dense, sparse
    and offset16 entry-offset tables are supported; unresolved references remain
    visible to callers.
    """
    if len(data) < 12 or _u16(data, 0) != RES_TABLE_TYPE:
        raise AxmlError("not an Android resource table")
    table_header = _u16(data, 2)
    table_size = _u32(data, 4)
    package_count = _u32(data, 8)
    if table_header < 12 or table_size > len(data) or table_size < table_header:
        raise AxmlError("invalid resource table header")

    global_strings: list[str] = []
    result: dict[int, str] = {}
    default_resources: set[int] = set()
    offset = table_header
    packages_seen = 0
    while offset + 8 <= table_size:
        chunk_type = _u16(data, offset)
        header_size = _u16(data, offset + 2)
        chunk_size = _u32(data, offset + 4)
        if header_size < 8 or chunk_size < header_size or offset + chunk_size > table_size:
            raise AxmlError("invalid resource table chunk bounds")
        chunk = data[offset:offset + chunk_size]

        if chunk_type == RES_STRING_POOL_TYPE and not global_strings:
            global_strings = _parse_string_pool(chunk)
        elif chunk_type == RES_TABLE_PACKAGE_TYPE:
            if header_size < 284 or len(chunk) < 284:
                raise AxmlError("truncated resource package header")
            package_id = _u32(chunk, 8)
            type_strings_offset = _u32(chunk, 268)
            type_id_offset = _u32(chunk, 284) if header_size >= 288 else 0
            if type_strings_offset >= chunk_size:
                raise AxmlError("package type string pool offset outside package")
            child = type_strings_offset
            while child + 8 <= chunk_size:
                child_type = _u16(chunk, child)
                child_header = _u16(chunk, child + 2)
                child_size = _u32(chunk, child + 4)
                if child_header < 8 or child_size < child_header or child + child_size > chunk_size:
                    raise AxmlError("invalid package child chunk bounds")
                if child_type == RES_TABLE_TYPE_TYPE:
                    if child_header < 20:
                        raise AxmlError("truncated resource type chunk")
                    type_id = chunk[child + 8]
                    flags = chunk[child + 9]
                    config_is_default = True
                    if child_header > 20:
                        config_size = _u32(chunk, child + 20)
                        if config_size < 4 or 20 + config_size > child_header:
                            raise AxmlError("invalid resource type configuration")
                        config_is_default = not any(chunk[child + 24:child + 20 + config_size])
                    entry_count = _u32(chunk, child + 12)
                    entries_start = _u32(chunk, child + 16)
                    sparse = bool(flags & 0x01)
                    offset16 = bool(flags & 0x02)
                    if sparse and offset16:
                        raise AxmlError("resource type cannot combine sparse and offset16 flags")
                    offset_width = 4 if sparse else 2 if offset16 else 4
                    offset_table_end = child_header + entry_count * offset_width
                    if offset_table_end > child_size or entries_start > child_size or offset_table_end > entries_start:
                        raise AxmlError("invalid resource type entry offsets")
                    full_type_id = type_id + type_id_offset
                    if not 0 < full_type_id <= 0xFF:
                        child += child_size
                        continue
                    for offset_index in range(entry_count):
                        offset_pos = child + child_header + offset_index * offset_width
                        if sparse:
                            entry_index = _u16(chunk, offset_pos)
                            relative_units = _u16(chunk, offset_pos + 2)
                            if relative_units == 0xFFFF:
                                continue
                            relative = relative_units * 4
                        elif offset16:
                            entry_index = offset_index
                            relative_units = _u16(chunk, offset_pos)
                            if relative_units == 0xFFFF:
                                continue
                            relative = relative_units * 4
                        else:
                            entry_index = offset_index
                            relative = _u32(chunk, offset_pos)
                            if relative == NO_INDEX:
                                continue
                        entry_pos = child + entries_start + relative
                        if entry_pos + 8 > child + child_size:
                            raise AxmlError("resource entry outside type chunk")
                        entry_size = _u16(chunk, entry_pos)
                        entry_flags = _u16(chunk, entry_pos + 2)
                        if entry_size < 8 or entry_pos + entry_size + 8 > child + child_size:
                            raise AxmlError("invalid resource entry size")
                        if entry_flags & 0x01:
                            continue
                        value_pos = entry_pos + entry_size
                        value_size = _u16(chunk, value_pos)
                        value_type = chunk[value_pos + 3]
                        value_data = _u32(chunk, value_pos + 4)
                        if value_size < 8 or value_type != 0x03 or value_data >= len(global_strings):
                            continue
                        resource_id = (package_id << 24) | (full_type_id << 16) | entry_index
                        if resource_id not in result or config_is_default or resource_id not in default_resources:
                            result[resource_id] = global_strings[value_data]
                            if config_is_default:
                                default_resources.add(resource_id)
                child += child_size
            packages_seen += 1
        offset += chunk_size

    if packages_seen != package_count:
        raise AxmlError("resource table package count mismatch")
    return result

def parse_binary_manifest(data: bytes, resources_arsc: bytes | None = None) -> dict[str, Any]:
    """Extract package, SDK levels, permissions and selected application flags."""
    if len(data) < 8 or _u16(data, 0) != 0x0003:
        raise AxmlError("not an Android binary XML document")
    document_size = _u32(data, 4)
    if document_size > len(data) or document_size < 8:
        raise AxmlError("invalid binary XML document size")

    strings: list[str] = []
    elements: list[tuple[str, dict[str, Any]]] = []
    offset = 8
    while offset + 8 <= document_size:
        chunk_type = _u16(data, offset)
        header_size = _u16(data, offset + 2)
        chunk_size = _u32(data, offset + 4)
        if header_size < 8 or chunk_size < header_size or offset + chunk_size > document_size:
            raise AxmlError("invalid binary XML chunk bounds")
        chunk = data[offset:offset + chunk_size]

        if chunk_type == RES_STRING_POOL_TYPE:
            strings = _parse_string_pool(chunk)
        elif chunk_type == RES_XML_START_ELEMENT_TYPE:
            if len(chunk) < 36:
                raise AxmlError("truncated start-element chunk")
            name_index = _u32(chunk, 20)
            if name_index >= len(strings):
                raise AxmlError("element name index outside string pool")
            element_name = strings[name_index]
            attribute_start = _u16(chunk, 24)
            attribute_size = _u16(chunk, 26)
            attribute_count = _u16(chunk, 28)
            if attribute_size < 20:
                raise AxmlError("invalid attribute size")
            attrs: dict[str, Any] = {}
            attrs_offset = 16 + attribute_start
            for index in range(attribute_count):
                pos = attrs_offset + index * attribute_size
                if pos + 20 > len(chunk):
                    raise AxmlError("truncated attribute")
                attr_name_index = _u32(chunk, pos + 4)
                raw_index = _u32(chunk, pos + 8)
                value_size = _u16(chunk, pos + 12)
                value_res0 = chunk[pos + 14]
                value_type = chunk[pos + 15]
                value_data = _u32(chunk, pos + 16)
                if value_size < 8 or value_res0 != 0:
                    raise AxmlError("invalid typed attribute value header")
                if attr_name_index >= len(strings):
                    raise AxmlError("attribute name index outside string pool")
                if raw_index != NO_INDEX and raw_index >= len(strings):
                    raise AxmlError("attribute raw string index outside string pool")
                attr_name = strings[attr_name_index]
                if value_type == 0x03 and value_data >= len(strings):
                    raise AxmlError("typed attribute string index outside string pool")
                if value_type in (0x01, 0x02):
                    # Keep the typed resource ID for resources.arsc lookup; raw text may only be "@string/name".
                    value: Any = _typed_value(value_type, value_data, strings)
                elif raw_index != NO_INDEX and raw_index < len(strings):
                    value = strings[raw_index]
                else:
                    value = _typed_value(value_type, value_data, strings)
                attrs[attr_name] = value
            elements.append((element_name, attrs))

        offset += chunk_size

    manifest_attrs = next((a for n, a in elements if n == "manifest"), {})
    sdk_attrs = next((a for n, a in elements if n == "uses-sdk"), {})
    app_attrs = next((a for n, a in elements if n == "application"), {})
    permissions = sorted({
        str(attrs.get("name"))
        for name, attrs in elements
        if name in ("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
        and attrs.get("name") is not None
    })
    package_name = manifest_attrs.get("package")
    uses_splits = sorted({
        str(attrs.get("name"))
        for name, attrs in elements
        if name == "uses-split" and attrs.get("name") is not None
    })
    manifest_split = manifest_attrs.get("split")
    config_for_split = manifest_attrs.get("configForSplit")
    is_feature_split = manifest_attrs.get("isFeatureSplit") is True
    if manifest_split in (None, ""):
        split_kind = "base"
    elif config_for_split not in (None, ""):
        split_kind = "configuration"
    elif is_feature_split:
        split_kind = "feature"
    else:
        split_kind = "unknown"
    resource_strings = parse_resource_table_string_values(resources_arsc) if resources_arsc else {}
    application_process = app_attrs.get("process")

    def resolve_resource(value: Any) -> Any:
        if isinstance(value, str) and value.startswith("@0x"):
            try:
                return resource_strings.get(int(value[1:], 16), value)
            except ValueError:
                return value
        return value

    def resolve_process(value: Any) -> str | None:
        if value is None or value == "":
            value = application_process
        if value is None or value == "":
            return package_name
        value = resolve_resource(value)
        value = str(value)
        if value.startswith(("@0x", "?0x")):
            return None
        if value.startswith(":") and package_name:
            return package_name + value
        return value

    unresolved_process_refs = set()
    if isinstance(application_process, str) and application_process.startswith(("@0x", "?0x")):
        if resolve_resource(application_process) == application_process:
            unresolved_process_refs.add(application_process)

    component_tags = {"activity", "activity-alias", "service", "receiver", "provider"}
    components = []
    process_names = set()
    resolved_app_process = resolve_process(application_process)
    component_fields = (
        "name", "process", "exported", "permission", "authorities", "enabled",
        "directBootAware", "isolatedProcess", "targetActivity", "launchMode", "initOrder",
        "grantUriPermissions", "multiprocess", "readPermission", "writePermission",
        "foregroundServiceType", "stopWithTask", "taskAffinity", "configChanges",
    )
    for element_name, attrs in elements:
        if element_name not in component_tags:
            continue
        declared_process = attrs.get("process")
        effective_process = declared_process if declared_process not in (None, "") else application_process
        resolved = resolve_process(declared_process)
        if isinstance(effective_process, str) and effective_process.startswith(("@0x", "?0x")):
            if resolve_resource(effective_process) == effective_process:
                unresolved_process_refs.add(effective_process)
        if resolved:
            process_names.add(resolved)
        component = {"type": element_name}
        component.update({key: attrs[key] for key in component_fields if key in attrs})
        component["resolved_process"] = resolved
        components.append(component)

    providers = [
        {
            "name": item.get("name"),
            "authorities": item.get("authorities"),
            "process": item.get("resolved_process"),
            "declared_process": item.get("process"),
            "exported": item.get("exported"),
            "permission": item.get("permission"),
            "readPermission": item.get("readPermission"),
            "writePermission": item.get("writePermission"),
            "grantUriPermissions": item.get("grantUriPermissions"),
            "multiprocess": item.get("multiprocess"),
            "initOrder": item.get("initOrder"),
            "isolatedProcess": item.get("isolatedProcess"),
        }
        for item in components if item["type"] == "provider"
    ]
    main_process = resolved_app_process or package_name
    runtime_processes = set(process_names)
    if main_process:
        runtime_processes.add(str(main_process))
    requires_multiple_processes = len(runtime_processes) > 1
    isolated_components = [
        {"type": item["type"], "name": item.get("name"), "process": item.get("resolved_process")}
        for item in components if item.get("isolatedProcess") is True
    ]
    requires_process_isolation = bool(isolated_components)
    process_groups: dict[str, list[dict[str, Any]]] = {}
    if main_process:
        process_groups.setdefault(str(main_process), [])
    for item in components:
        process = item.get("resolved_process")
        if process:
            process_groups.setdefault(process, []).append({
                "type": item["type"],
                "name": item.get("name"),
            })

    # A component's declared process is an execution requirement, not merely descriptive metadata.
    # Keep this plan explicit so launch orchestration can consume it without guessing from raw XML.
    process_execution_plan = {
        "primary_process": str(main_process) if main_process else None,
        "processes": [
            {
                "name": process,
                "role": "primary" if process == main_process else "secondary",
                "launch_status": "primary_process" if process == main_process else "unsupported_secondary_process",
                "components": [
                    {
                        "type": item["type"],
                        "name": item.get("name"),
                        "isolated_process": item.get("isolatedProcess") is True,
                    }
                    for item in components if item.get("resolved_process") == process
                ],
            }
            for process in sorted(process_groups)
        ],
        "isolated_components": isolated_components,
        "required_capabilities": sorted(
            (["secondary_process"] if requires_multiple_processes else [])
            + (["isolated_process"] if requires_process_isolation else [])
        ),
        "status": "unsupported" if requires_multiple_processes or requires_process_isolation else "single_process_sufficient",
    }

    return {
        "package": package_name,
        "split": {
            "name": manifest_split,
            "kind": split_kind,
            "is_base": split_kind == "base",
            "is_feature_split": is_feature_split,
            "config_for_split": config_for_split,
            "uses_splits": uses_splits,
        },
        "version_code": manifest_attrs.get("versionCode"),
        "version_name": manifest_attrs.get("versionName"),
        "min_sdk": sdk_attrs.get("minSdkVersion"),
        "target_sdk": sdk_attrs.get("targetSdkVersion"),
        "permissions": permissions,
        "application": {
            **{
                key: app_attrs[key]
                for key in ("label", "debuggable", "allowBackup", "usesCleartextTraffic", "extractNativeLibs")
                if key in app_attrs
            },
            "process": application_process,
            "resolved_process": resolved_app_process,
        },
        "components": components,
        "component_count": len(components),
        "providers": providers,
        "provider_count": len(providers),
        "processes": sorted(runtime_processes),
        "process_groups": process_groups,
        "process_execution_plan": process_execution_plan,
        "isolated_process_components": isolated_components,
        "runtime_compatibility": {
            "process_model": "single_process_per_app",
            "declared_processes": sorted(runtime_processes),
            "declared_process_count": len(runtime_processes),
            "requires_multiple_processes": requires_multiple_processes,
            "requires_process_isolation": requires_process_isolation,
            "multi_process_status": "unsupported" if requires_multiple_processes or requires_process_isolation else "single_process_sufficient",
            "isolated_process_components": isolated_components,
            "process_execution_plan": process_execution_plan,
            "isolated_process_status": "unsupported" if isolated_components else "not_declared",
        },
        "has_multiple_processes": requires_multiple_processes,
        "unresolved_process_references": sorted(unresolved_process_refs),
        "process_resolution_complete": not unresolved_process_refs,
        "element_count": len(elements),
    }
