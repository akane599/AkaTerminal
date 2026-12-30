#!/usr/bin/env python3
"""Verify release APK invariants: R8 DEX retention, zip packaging hygiene, and merged manifest."""

from __future__ import annotations

import argparse
import dataclasses
import struct
import sys
import zipfile
from pathlib import Path
from typing import Any

EXPECTED_PACKAGE = "com.ivarna.akassh"
EXPECTED_EXPORTED_COMPONENTS = frozenset({f"{EXPECTED_PACKAGE}.MainActivity"})
MAIN_ACTIVITY = f"{EXPECTED_PACKAGE}.MainActivity"
CONNECTION_SERVICE = f"{EXPECTED_PACKAGE}.core.service.ConnectionService"

ANDROID_NS = "http://schemas.android.com/apk/res/android"
COMPONENT_TAGS = frozenset({"activity", "activity-alias", "service", "receiver", "provider"})

# Android framework attribute resource IDs (fallback if an AXML string pool omits names).
ATTR_ID_NAME = 0x01010003
ATTR_ID_DEBUGGABLE = 0x0101000F
ATTR_ID_EXPORTED = 0x01010010
ATTR_ID_TASK_AFFINITY = 0x01010012
ATTR_ID_ALLOW_BACKUP = 0x01010280

# Binary AXML chunk and value types (frameworks/base/libs/androidfw/include/androidfw/ResourceTypes.h).
RES_STRING_POOL_TYPE = 0x0001
RES_XML_TYPE = 0x0003
RES_XML_START_ELEMENT_TYPE = 0x0102
RES_XML_END_ELEMENT_TYPE = 0x0103
RES_XML_RESOURCE_MAP_TYPE = 0x0180
UTF8_FLAG = 1 << 8

TYPE_NULL = 0x00
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_HEX = 0x11
TYPE_INT_BOOLEAN = 0x12
DATA_NULL_EMPTY = 1

REQUIRED_BOUNCYCASTLE_CLASSES = (
    "org.bouncycastle.jce.provider.BouncyCastleProvider",
    # Asymmetric $Mappings
    "org.bouncycastle.jcajce.provider.asymmetric.DH$Mappings",
    "org.bouncycastle.jcajce.provider.asymmetric.DSA$Mappings",
    "org.bouncycastle.jcajce.provider.asymmetric.EC$Mappings",
    "org.bouncycastle.jcajce.provider.asymmetric.EdEC$Mappings",
    "org.bouncycastle.jcajce.provider.asymmetric.RSA$Mappings",
    # Digest $Mappings
    "org.bouncycastle.jcajce.provider.digest.Blake2b$Mappings",
    "org.bouncycastle.jcajce.provider.digest.Blake2s$Mappings",
    "org.bouncycastle.jcajce.provider.digest.MD5$Mappings",
    "org.bouncycastle.jcajce.provider.digest.SHA1$Mappings",
    "org.bouncycastle.jcajce.provider.digest.SHA224$Mappings",
    "org.bouncycastle.jcajce.provider.digest.SHA256$Mappings",
    "org.bouncycastle.jcajce.provider.digest.SHA384$Mappings",
    "org.bouncycastle.jcajce.provider.digest.SHA512$Mappings",
    # DRBG, KDF & KeyStore $Mappings
    "org.bouncycastle.jcajce.provider.drbg.DRBG$Mappings",
    "org.bouncycastle.jcajce.provider.kdf.HKDF$Mappings",
    "org.bouncycastle.jcajce.provider.kdf.PBKDF2$Mappings",
    "org.bouncycastle.jcajce.provider.kdf.SCRYPT$Mappings",
    "org.bouncycastle.jcajce.provider.keystore.BC$Mappings",
    # Symmetric & PBE $Mappings
    "org.bouncycastle.jcajce.provider.symmetric.AES$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.ARGON2$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.Blowfish$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.ChaCha$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.DESede$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.OpenSSLPBKDF$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.Poly1305$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.SCRYPT$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.Twofish$Mappings",
    # Direct Mosh AES-OCB classes
    "org.bouncycastle.crypto.modes.OCBBlockCipher",
    "org.bouncycastle.crypto.engines.AESEngine",
)

FORBIDDEN_BOUNCYCASTLE_CLASSES = (
    "org.bouncycastle.jcajce.provider.digest.GOST3411$Mappings",
    "org.bouncycastle.jcajce.provider.asymmetric.FrodoKEM$Mappings",
    "org.bouncycastle.jcajce.provider.asymmetric.X509$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.Camellia$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.SEED$Mappings",
    "org.bouncycastle.jcajce.provider.symmetric.SM4$Mappings",
)

REQUIRED_JSCH_CLASSES = (
    "com.jcraft.jsch.JSch",
    # KEX
    "com.jcraft.jsch.DH25519",
    "com.jcraft.jsch.DHEC256",
    "com.jcraft.jsch.DHEC384",
    "com.jcraft.jsch.DHEC521",
    "com.jcraft.jsch.DHG14256",
    "com.jcraft.jsch.DHGEX256",
    "com.jcraft.jsch.jce.XDH",
    "com.jcraft.jsch.bc.XDH",
    "com.jcraft.jsch.jce.ECDHN",
    "com.jcraft.jsch.jce.DH",
    # Ciphers
    "com.jcraft.jsch.jce.AES128GCM",
    "com.jcraft.jsch.jce.AES256GCM",
    "com.jcraft.jsch.jce.AES128CTR",
    "com.jcraft.jsch.jce.AES256CTR",
    "com.jcraft.jsch.bc.ChaCha20Poly1305",
    # Signatures
    "com.jcraft.jsch.jce.SignatureEd25519",
    "com.jcraft.jsch.bc.SignatureEd25519",
    "com.jcraft.jsch.jce.SignatureRSASHA256",
    "com.jcraft.jsch.jce.SignatureRSASHA512",
    "com.jcraft.jsch.jce.SignatureECDSA256",
    "com.jcraft.jsch.jce.SignatureECDSA384",
    "com.jcraft.jsch.jce.SignatureECDSA521",
    # MACs & KDFs
    "com.jcraft.jsch.jce.HMACSHA256",
    "com.jcraft.jsch.jce.HMACSHA256ETM",
    "com.jcraft.jsch.jce.HMACSHA512",
    "com.jcraft.jsch.jce.HMACSHA512ETM",
    "com.jcraft.jsch.jce.PBKDF2",
    "com.jcraft.jsch.bc.SCrypt",
    "com.jcraft.jsch.bc.Argon2",
)

REQUIRED_VAULT_MODEL_CLASSES = (
    "com.ivarna.akassh.core.vault.VaultData",
    "com.ivarna.akassh.core.vault.VaultData$$serializer",
    "com.ivarna.akassh.core.vault.VaultData$Companion",
    "com.ivarna.akassh.core.vault.HostProfile",
    "com.ivarna.akassh.core.vault.HostProfile$$serializer",
    "com.ivarna.akassh.core.vault.HostProfile$Companion",
    "com.ivarna.akassh.core.vault.PortForwardRule",
    "com.ivarna.akassh.core.vault.PortForwardRule$$serializer",
    "com.ivarna.akassh.core.vault.PortForwardRule$Companion",
    "com.ivarna.akassh.core.vault.SshKeyRecord",
    "com.ivarna.akassh.core.vault.SshKeyRecord$$serializer",
    "com.ivarna.akassh.core.vault.SshKeyRecord$Companion",
    "com.ivarna.akassh.core.vault.KnownHostEntry",
    "com.ivarna.akassh.core.vault.KnownHostEntry$$serializer",
    "com.ivarna.akassh.core.vault.KnownHostEntry$Companion",
    "com.ivarna.akassh.core.vault.ConnectionProtocol",
    "com.ivarna.akassh.core.vault.AuthMethod",
    "com.ivarna.akassh.core.vault.KeyAlgorithm",
    "com.ivarna.akassh.core.vault.ForwardDirection",
)

REQUIRED_APP_CLASSES = (
    "com.ivarna.akassh.AkaSshApp",
    "com.ivarna.akassh.MainActivity",
    "com.ivarna.akassh.core.service.ConnectionService",
    "com.termux.terminal.TerminalSessionClient",
)

REQUIRED_DEX_CLASSES = (
    REQUIRED_BOUNCYCASTLE_CLASSES
    + REQUIRED_JSCH_CLASSES
    + REQUIRED_VAULT_MODEL_CLASSES
    + REQUIRED_APP_CLASSES
)

REQUIRED_FONT_LICENSES = (
    "assets/licenses/OFL-Archivo.txt",
    "assets/licenses/OFL-JetBrainsMono.txt",
    "assets/licenses/LICENSE-NerdFonts.txt",
)


def _read_uleb128(buf: bytes, offset: int) -> tuple[int, int]:
    value = 0
    shift = 0
    while True:
        if offset >= len(buf):
            raise ValueError("Truncated ULEB128 in DEX string table")
        byte = buf[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if (byte & 0x80) == 0:
            return value, offset
        shift += 7
        if shift > 35:
            raise ValueError("Malformed ULEB128 in DEX string table")


def parse_dex_defined_classes(dex_bytes: bytes) -> set[str]:
    """Return all Java class names defined in a DEX file's class_defs table."""
    if len(dex_bytes) < 112 or dex_bytes[:4] != b"dex\n" or dex_bytes[7:8] != b"\x00":
        raise ValueError("Invalid DEX magic or truncated header")

    string_ids_size, string_ids_off, type_ids_size, type_ids_off = struct.unpack_from(
        "<IIII", dex_bytes, 56
    )
    class_defs_size, class_defs_off = struct.unpack_from("<II", dex_bytes, 96)

    def read_string(idx: int) -> str:
        if idx >= string_ids_size:
            raise ValueError(f"DEX string index out of bounds: {idx}")
        (string_data_off,) = struct.unpack_from("<I", dex_bytes, string_ids_off + idx * 4)
        _, pos = _read_uleb128(dex_bytes, string_data_off)
        end = dex_bytes.find(b"\x00", pos)
        if end < 0:
            raise ValueError("Unterminated DEX string entry")
        return dex_bytes[pos:end].decode("utf-8", errors="replace")

    classes: set[str] = set()
    for i in range(class_defs_size):
        (class_type_idx,) = struct.unpack_from("<I", dex_bytes, class_defs_off + i * 32)
        if class_type_idx >= type_ids_size:
            raise ValueError(f"DEX type index out of bounds: {class_type_idx}")
        (descriptor_idx,) = struct.unpack_from("<I", dex_bytes, type_ids_off + class_type_idx * 4)
        descriptor = read_string(descriptor_idx)
        if descriptor.startswith("L") and descriptor.endswith(";"):
            classes.add(descriptor[1:-1].replace("/", "."))
    return classes


@dataclasses.dataclass
class XmlElement:
    tag: str
    attrs: dict[tuple[str | None, str], Any] = dataclasses.field(default_factory=dict)
    attrs_by_res_id: dict[int, Any] = dataclasses.field(default_factory=dict)
    children: list[XmlElement] = dataclasses.field(default_factory=list)

    def android_attr(self, name: str, res_id: int | None = None) -> tuple[bool, Any]:
        key = (ANDROID_NS, name)
        if key in self.attrs:
            return True, self.attrs[key]
        if res_id is not None and res_id in self.attrs_by_res_id:
            return True, self.attrs_by_res_id[res_id]
        return False, None


def _parse_string_pool(data: bytes, chunk_start: int, header_size: int, chunk_size: int) -> list[str]:
    if header_size < 28 or chunk_start + chunk_size > len(data):
        raise ValueError("Truncated AXML string pool chunk")
    string_count, _style_count, flags, strings_start, _styles_start = struct.unpack_from(
        "<IIIII", data, chunk_start + 8
    )
    is_utf8 = bool(flags & UTF8_FLAG)
    offsets_base = chunk_start + header_size
    strings_base = chunk_start + strings_start

    strings: list[str] = []
    for i in range(string_count):
        (rel_off,) = struct.unpack_from("<I", data, offsets_base + i * 4)
        pos = strings_base + rel_off
        if is_utf8:
            # Skip UTF-16 code-unit length (1 or 2 bytes).
            b0 = data[pos]
            pos += 2 if (b0 & 0x80) else 1
            # Read UTF-8 byte length (1 or 2 bytes).
            b1 = data[pos]
            if b1 & 0x80:
                byte_len = ((b1 & 0x7F) << 8) | data[pos + 1]
                pos += 2
            else:
                byte_len = b1
                pos += 1
            strings.append(data[pos : pos + byte_len].decode("utf-8", errors="replace"))
        else:
            u0 = struct.unpack_from("<H", data, pos)[0]
            if u0 & 0x8000:
                u1 = struct.unpack_from("<H", data, pos + 2)[0]
                char_len = ((u0 & 0x7FFF) << 16) | u1
                pos += 4
            else:
                char_len = u0
                pos += 2
            strings.append(data[pos : pos + char_len * 2].decode("utf-16-le", errors="replace"))
    return strings


def parse_binary_xml(data: bytes) -> XmlElement:
    """Parse Android binary XML (AXML) into an XmlElement tree."""
    if len(data) < 8:
        raise ValueError("Truncated AXML document")
    root_type, root_header_size, root_size = struct.unpack_from("<HHI", data, 0)
    if root_type != RES_XML_TYPE:
        raise ValueError(f"Expected AXML root chunk 0x0003, got 0x{root_type:04x}")
    if root_size > len(data):
        raise ValueError("AXML chunk size exceeds buffer")

    strings: list[str] = []
    res_ids: list[int] = []
    stack: list[XmlElement] = []
    root: XmlElement | None = None

    offset = root_header_size
    end = root_size
    while offset + 8 <= end:
        chunk_type, header_size, chunk_size = struct.unpack_from("<HHI", data, offset)
        if chunk_size < 8 or offset + chunk_size > end:
            raise ValueError(f"Malformed AXML chunk at offset {offset}")

        if chunk_type == RES_STRING_POOL_TYPE:
            strings = _parse_string_pool(data, offset, header_size, chunk_size)
        elif chunk_type == RES_XML_RESOURCE_MAP_TYPE:
            count = (chunk_size - header_size) // 4
            res_ids = list(struct.unpack_from(f"<{count}I", data, offset + header_size))
        elif chunk_type == RES_XML_START_ELEMENT_TYPE:
            ext = offset + header_size
            _ns_idx, name_idx, attr_start, attr_size, attr_count = struct.unpack_from(
                "<iiHHH", data, ext
            )
            tag_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            element = XmlElement(tag=tag_name)

            attr_pos = ext + attr_start
            for _ in range(attr_count):
                a_ns, a_name, a_raw, _v_size, _res0, v_type, v_data = struct.unpack_from(
                    "<iiiHBBi", data, attr_pos
                )
                attr_pos += attr_size
                ns_uri = strings[a_ns] if 0 <= a_ns < len(strings) else None
                attr_name = strings[a_name] if 0 <= a_name < len(strings) else ""
                attr_res_id = res_ids[a_name] if 0 <= a_name < len(res_ids) else None

                if v_type == TYPE_INT_BOOLEAN:
                    value: Any = v_data != 0
                elif v_type == TYPE_STRING:
                    if 0 <= v_data < len(strings):
                        value = strings[v_data]
                    elif 0 <= a_raw < len(strings):
                        value = strings[a_raw]
                    else:
                        value = ""
                elif v_type == TYPE_NULL:
                    if a_raw >= 0 and a_raw < len(strings):
                        value = strings[a_raw]
                    elif v_data == DATA_NULL_EMPTY:
                        value = ""
                    else:
                        value = None
                elif v_type in (TYPE_INT_DEC, TYPE_INT_HEX):
                    value = v_data
                elif 0 <= a_raw < len(strings):
                    value = strings[a_raw]
                else:
                    value = v_data

                element.attrs[(ns_uri, attr_name)] = value
                if attr_res_id is not None:
                    element.attrs_by_res_id[attr_res_id] = value

            if stack:
                stack[-1].children.append(element)
            else:
                root = element
            stack.append(element)
        elif chunk_type == RES_XML_END_ELEMENT_TYPE:
            if stack:
                stack.pop()

        offset += chunk_size

    if root is None:
        raise ValueError("AXML document contained no root element")
    return root


def _resolve_component_name(package: str, raw_name: str) -> str:
    if raw_name.startswith("."):
        return package + raw_name
    if "." not in raw_name:
        return f"{package}.{raw_name}"
    return raw_name


def verify_apk(apk_path: Path) -> list[str]:
    """Verify all release APK invariants; return a list of human-readable errors (empty = PASS)."""
    errors: list[str] = []
    if not apk_path.is_file():
        return [f"APK not found: {apk_path}"]

    try:
        zf = zipfile.ZipFile(apk_path, "r")
    except zipfile.BadZipFile as exc:
        return [f"APK is not a valid zip archive ({apk_path}): {exc}"]

    with zf:
        infos = {info.filename: info for info in zf.infolist() if not info.is_dir()}
        entries = sorted(infos.keys())

        # 1. Packaging resource hygiene & required license notices.
        picnic_entries = [e for e in entries if "picnic" in e.lower()]
        if picnic_entries:
            errors.append(
                f"Forbidden BouncyCastle Picnic entries packaged in APK: {', '.join(picnic_entries)}"
            )

        debug_probes = [
            e for e in entries if e == "DebugProbesKt.bin" or e.endswith("/DebugProbesKt.bin")
        ]
        if debug_probes:
            errors.append(f"Forbidden coroutines debug probes packaged in APK: {', '.join(debug_probes)}")

        prof_entries = [e for e in entries if e.endswith(".prof") or e.endswith(".profm")]
        if prof_entries:
            errors.append(f"Forbidden baseline profile entries packaged in APK: {', '.join(prof_entries)}")

        for license_entry in REQUIRED_FONT_LICENSES:
            info = infos.get(license_entry)
            if info is None:
                errors.append(f"Missing required font license asset: {license_entry}")
            elif info.file_size == 0:
                errors.append(f"Font license asset is empty: {license_entry}")

        # 2. DEX class retention checks.
        dex_entries = [e for e in entries if e.startswith("classes") and e.endswith(".dex")]
        if not dex_entries:
            errors.append("APK contains no classes*.dex files")
        else:
            defined_classes: set[str] = set()
            for dex_name in dex_entries:
                try:
                    defined_classes.update(parse_dex_defined_classes(zf.read(dex_name)))
                except ValueError as exc:
                    errors.append(f"Failed to parse {dex_name}: {exc}")

            missing_classes = [cls for cls in REQUIRED_DEX_CLASSES if cls not in defined_classes]
            if missing_classes:
                errors.append(
                    "Release DEX is missing required retained classes: "
                    + ", ".join(missing_classes)
                )

            forbidden_present = [
                cls for cls in FORBIDDEN_BOUNCYCASTLE_CLASSES if cls in defined_classes
            ]
            if forbidden_present:
                errors.append(
                    "Release DEX retained excluded BouncyCastle suites: "
                    + ", ".join(forbidden_present)
                )

        # 3. Merged release AndroidManifest.xml checks.
        if "AndroidManifest.xml" not in infos:
            errors.append("APK is missing AndroidManifest.xml")
        else:
            try:
                manifest = parse_binary_xml(zf.read("AndroidManifest.xml"))
                _verify_manifest(manifest, errors)
            except ValueError as exc:
                errors.append(f"Failed to parse binary AndroidManifest.xml: {exc}")

    return errors


def _verify_manifest(manifest: XmlElement, errors: list[str]) -> None:
    if manifest.tag != "manifest":
        errors.append(f"Manifest root element must be <manifest>, got <{manifest.tag}>")
        return

    package = manifest.attrs.get((None, "package"))
    if package != EXPECTED_PACKAGE:
        errors.append(f"Expected manifest package '{EXPECTED_PACKAGE}', got {package!r}")

    applications = [c for c in manifest.children if c.tag == "application"]
    if len(applications) != 1:
        errors.append(f"Expected exactly 1 <application> element, found {len(applications)}")
        return
    app = applications[0]

    has_allow_backup, allow_backup = app.android_attr("allowBackup", ATTR_ID_ALLOW_BACKUP)
    if not has_allow_backup or allow_backup is not False:
        errors.append(
            f"Release manifest must set android:allowBackup=\"false\" (found present={has_allow_backup}, value={allow_backup!r})"
        )

    has_debuggable, debuggable = app.android_attr("debuggable", ATTR_ID_DEBUGGABLE)
    if has_debuggable and debuggable is not False:
        errors.append(f"Release manifest must not enable android:debuggable (got {debuggable!r})")

    exported_components: set[str] = set()
    main_activity_el: XmlElement | None = None
    connection_service_el: XmlElement | None = None
    pkg = package if isinstance(package, str) and package else EXPECTED_PACKAGE

    for child in app.children:
        if child.tag not in COMPONENT_TAGS:
            continue
        has_name, raw_name = child.android_attr("name", ATTR_ID_NAME)
        if not has_name or not isinstance(raw_name, str) or not raw_name:
            errors.append(f"Component <{child.tag}> is missing android:name")
            continue
        full_name = _resolve_component_name(pkg, raw_name)

        has_exported, exported_val = child.android_attr("exported", ATTR_ID_EXPORTED)
        has_intent_filter = any(grand.tag == "intent-filter" for grand in child.children)
        is_exported = bool(exported_val) if has_exported else has_intent_filter
        if is_exported:
            exported_components.add(full_name)

        if child.tag == "activity" and full_name == MAIN_ACTIVITY:
            main_activity_el = child
        elif child.tag == "service" and full_name == CONNECTION_SERVICE:
            connection_service_el = child

    if exported_components != EXPECTED_EXPORTED_COMPONENTS:
        errors.append(
            "Merged manifest exported components must be exactly "
            f"{sorted(EXPECTED_EXPORTED_COMPONENTS)}, found {sorted(exported_components)}"
        )

    if main_activity_el is None:
        errors.append(f"Merged manifest is missing <activity android:name=\"{MAIN_ACTIVITY}\">")
    else:
        has_affinity, affinity = main_activity_el.android_attr("taskAffinity", ATTR_ID_TASK_AFFINITY)
        if not has_affinity or affinity != "":
            errors.append(
                f"{MAIN_ACTIVITY} must explicitly set android:taskAffinity=\"\" "
                f"(found present={has_affinity}, value={affinity!r})"
            )

    if connection_service_el is None:
        errors.append(f"Merged manifest is missing <service android:name=\"{CONNECTION_SERVICE}\">")
    else:
        has_exported, exported_val = connection_service_el.android_attr("exported", ATTR_ID_EXPORTED)
        if not has_exported or exported_val is not False:
            errors.append(
                f"{CONNECTION_SERVICE} must explicitly set android:exported=\"false\" "
                f"(found present={has_exported}, value={exported_val!r})"
            )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Verify AkaSSH release APK DEX retention, packaging hygiene, and merged manifest."
    )
    parser.add_argument("apk", type=Path, help="Path to the built release APK")
    args = parser.parse_args(argv)

    errors = verify_apk(args.apk)
    if errors:
        print(f"FAIL: {args.apk} failed {len(errors)} release verification check(s):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(
        f"OK: {args.apk} passed release APK verification "
        f"({len(REQUIRED_DEX_CLASSES)} required DEX classes, "
        f"{len(REQUIRED_FONT_LICENSES)} font licenses, strict manifest allowlist)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
