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
    first = data[offset]
    if first & 0x80:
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
    string_count = _u32(chunk, 8)
    flags = _u32(chunk, 16)
    strings_start = _u32(chunk, 20)
    if 28 + string_count * 4 > len(chunk) or strings_start > len(chunk):
        raise AxmlError("invalid string pool offsets")
    utf8 = bool(flags & 0x100)
    result = []
    for index in range(string_count):
        relative = _u32(chunk, 28 + index * 4)
        pos = strings_start + relative
        if pos >= len(chunk):
            raise AxmlError("string offset outside pool")
        if utf8:
            _, pos = _length8(chunk, pos)  # UTF-16 code-unit length
            byte_length, pos = _length8(chunk, pos)
            end = pos + byte_length
            if end >= len(chunk):
                raise AxmlError("unterminated UTF-8 string")
            result.append(chunk[pos:end].decode("utf-8", errors="strict"))
        else:
            char_length, pos = _length16(chunk, pos)
            end = pos + char_length * 2
            if end + 2 > len(chunk):
                raise AxmlError("unterminated UTF-16 string")
            result.append(chunk[pos:end].decode("utf-16le", errors="strict"))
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


def parse_binary_manifest(data: bytes) -> dict[str, Any]:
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
                value_type = chunk[pos + 15]
                value_data = _u32(chunk, pos + 16)
                if attr_name_index >= len(strings):
                    raise AxmlError("attribute name index outside string pool")
                attr_name = strings[attr_name_index]
                if raw_index != NO_INDEX and raw_index < len(strings):
                    value: Any = strings[raw_index]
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
    application_process = app_attrs.get("process")

    def resolve_process(value: Any) -> str | None:
        if value is None or value == "":
            value = application_process
        if value is None or value == "":
            return package_name
        value = str(value)
        if value.startswith(("@0x", "?0x")):
            return None
        if value.startswith(":") and package_name:
            return package_name + value
        return value

    unresolved_process_refs = set()
    if isinstance(application_process, str) and application_process.startswith(("@0x", "?0x")):
        unresolved_process_refs.add(application_process)

    component_tags = {"activity", "activity-alias", "service", "receiver", "provider"}
    components = []
    process_names = set()
    resolved_app_process = resolve_process(application_process)
    if resolved_app_process:
        process_names.add(resolved_app_process)
    component_fields = (
        "name", "process", "exported", "permission", "authorities", "enabled",
        "directBootAware", "isolatedProcess", "targetActivity", "launchMode", "initOrder",
        "grantUriPermissions", "multiprocess",
    )
    for element_name, attrs in elements:
        if element_name not in component_tags:
            continue
        declared_process = attrs.get("process")
        effective_process = declared_process if declared_process not in (None, "") else application_process
        resolved = resolve_process(declared_process)
        if isinstance(effective_process, str) and effective_process.startswith(("@0x", "?0x")):
            unresolved_process_refs.add(effective_process)
        if resolved:
            process_names.add(resolved)
        component = {"type": element_name}
        component.update({key: attrs[key] for key in component_fields if key in attrs})
        component["resolved_process"] = resolved
        components.append(component)

    return {
        "package": package_name,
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
        "processes": sorted(process_names),
        "has_multiple_processes": len(process_names) > 1,
        "unresolved_process_references": sorted(unresolved_process_refs),
        "process_resolution_complete": not unresolved_process_refs,
        "element_count": len(elements),
    }
