#!/usr/bin/env python3
"""Self-tests for scripts/verify_release_apk.py using synthetic minimal APKs."""

from __future__ import annotations

import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))

import verify_release_apk as verifier  # noqa: E402


def _encode_uleb128(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def build_minimal_dex(class_names: list[str]) -> bytes:
    """Build a minimal valid DEX v035 file defining the given Java class names."""
    descriptors = sorted(f"L{name.replace('.', '/')};" for name in set(class_names))
    n = len(descriptors)

    header_size = 112
    string_ids_off = header_size
    type_ids_off = string_ids_off + n * 4
    class_defs_off = type_ids_off + n * 4
    data_off = class_defs_off + n * 32

    string_data = bytearray()
    string_offsets: list[int] = []
    for desc in descriptors:
        string_offsets.append(data_off + len(string_data))
        encoded = desc.encode("utf-8")
        string_data.extend(_encode_uleb128(len(desc)))
        string_data.extend(encoded)
        string_data.append(0)

    while len(string_data) % 4 != 0:
        string_data.append(0)

    file_size = data_off + len(string_data)

    header = bytearray(header_size)
    header[0:8] = b"dex\n035\x00"
    struct.pack_into("<I", header, 32, file_size)
    struct.pack_into("<I", header, 36, header_size)
    struct.pack_into("<I", header, 40, 0x12345678)
    struct.pack_into("<IIII", header, 56, n, string_ids_off, n, type_ids_off)
    struct.pack_into("<II", header, 96, n, class_defs_off)

    string_ids = b"".join(struct.pack("<I", off) for off in string_offsets)
    type_ids = b"".join(struct.pack("<I", idx) for idx in range(n))
    class_defs = b"".join(
        struct.pack("<IIIIIIII", idx, 0x1, 0xFFFFFFFF, 0, 0xFFFFFFFF, 0, 0, 0)
        for idx in range(n)
    )
    return bytes(header) + string_ids + type_ids + class_defs + bytes(string_data)


def build_binary_manifest(
    *,
    package: str = verifier.EXPECTED_PACKAGE,
    allow_backup: bool | None = False,
    debuggable: bool | None = None,
    main_task_affinity: str | None = "",
    include_main: bool = True,
    include_connection_service: bool = True,
    connection_service_exported: bool = False,
    extra_components: list[tuple[str, str, bool | None, bool]] | None = None,
) -> bytes:
    """Build a minimal valid Android binary XML (AXML) manifest."""
    strings: list[str] = []
    res_ids: list[int] = []

    # Reserve well-known Android attribute names at the front so resource map indices align.
    known_attrs = [
        ("name", verifier.ATTR_ID_NAME),
        ("debuggable", verifier.ATTR_ID_DEBUGGABLE),
        ("exported", verifier.ATTR_ID_EXPORTED),
        ("taskAffinity", verifier.ATTR_ID_TASK_AFFINITY),
        ("allowBackup", verifier.ATTR_ID_ALLOW_BACKUP),
    ]
    for name, res_id in known_attrs:
        strings.append(name)
        res_ids.append(res_id)

    def intern(s: str) -> int:
        if s in strings:
            return strings.index(s)
        strings.append(s)
        return len(strings) - 1

    ns_idx = intern(verifier.ANDROID_NS)

    xml_body = bytearray()

    def start_element(tag: str, attrs: list[tuple[int, int, int, int, int]]) -> None:
        tag_idx = intern(tag)
        attr_bytes = b"".join(
            struct.pack("<iiiHBBi", a_ns, a_name, a_raw, 8, 0, v_type, v_data)
            for (a_ns, a_name, a_raw, v_type, v_data) in attrs
        )
        body = struct.pack("<iiHHHHHH", -1, tag_idx, 20, 20, len(attrs), 0, 0, 0) + attr_bytes
        header = struct.pack("<HHIIi", verifier.RES_XML_START_ELEMENT_TYPE, 16, 16 + len(body), 1, -1)
        xml_body.extend(header)
        xml_body.extend(body)

    def end_element(tag: str) -> None:
        tag_idx = intern(tag)
        body = struct.pack("<ii", -1, tag_idx)
        header = struct.pack("<HHIIi", verifier.RES_XML_END_ELEMENT_TYPE, 16, 16 + len(body), 1, -1)
        xml_body.extend(header)
        xml_body.extend(body)

    def str_attr(ns: int, name: str, value: str) -> tuple[int, int, int, int, int]:
        v_idx = intern(value)
        return (ns, intern(name), v_idx, verifier.TYPE_STRING, v_idx)

    def bool_attr(ns: int, name: str, value: bool) -> tuple[int, int, int, int, int]:
        return (ns, intern(name), -1, verifier.TYPE_INT_BOOLEAN, -1 if value else 0)

    start_element("manifest", [str_attr(-1, "package", package)])

    app_attrs: list[tuple[int, int, int, int, int]] = []
    if allow_backup is not None:
        app_attrs.append(bool_attr(ns_idx, "allowBackup", allow_backup))
    if debuggable is not None:
        app_attrs.append(bool_attr(ns_idx, "debuggable", debuggable))
    start_element("application", app_attrs)

    if include_main:
        main_attrs = [
            str_attr(ns_idx, "name", ".MainActivity"),
            bool_attr(ns_idx, "exported", True),
        ]
        if main_task_affinity is not None:
            main_attrs.append(str_attr(ns_idx, "taskAffinity", main_task_affinity))
        start_element("activity", main_attrs)
        start_element("intent-filter", [])
        end_element("intent-filter")
        end_element("activity")

    if include_connection_service:
        start_element(
            "service",
            [
                str_attr(ns_idx, "name", ".core.service.ConnectionService"),
                bool_attr(ns_idx, "exported", connection_service_exported),
            ],
        )
        end_element("service")

    for tag, comp_name, exported, has_filter in extra_components or []:
        comp_attrs = [str_attr(ns_idx, "name", comp_name)]
        if exported is not None:
            comp_attrs.append(bool_attr(ns_idx, "exported", exported))
        start_element(tag, comp_attrs)
        if has_filter:
            start_element("intent-filter", [])
            end_element("intent-filter")
        end_element(tag)

    end_element("application")
    end_element("manifest")

    # Build UTF-8 string pool chunk.
    pool_data = bytearray()
    offsets: list[int] = []
    for s in strings:
        offsets.append(len(pool_data))
        raw = s.encode("utf-8")
        assert len(s) < 128 and len(raw) < 128
        pool_data.append(len(s))
        pool_data.append(len(raw))
        pool_data.extend(raw)
        pool_data.append(0)
    while len(pool_data) % 4 != 0:
        pool_data.append(0)

    sp_header_size = 28
    strings_start = sp_header_size + len(strings) * 4
    sp_chunk_size = strings_start + len(pool_data)
    string_pool = (
        struct.pack(
            "<HHIIIIII",
            verifier.RES_STRING_POOL_TYPE,
            sp_header_size,
            sp_chunk_size,
            len(strings),
            0,
            verifier.UTF8_FLAG,
            strings_start,
            0,
        )
        + b"".join(struct.pack("<I", off) for off in offsets)
        + bytes(pool_data)
    )

    res_map_size = 8 + len(res_ids) * 4
    res_map = struct.pack("<HHI", verifier.RES_XML_RESOURCE_MAP_TYPE, 8, res_map_size) + b"".join(
        struct.pack("<I", rid) for rid in res_ids
    )

    payload = string_pool + res_map + bytes(xml_body)
    return struct.pack("<HHI", verifier.RES_XML_TYPE, 8, 8 + len(payload)) + payload


def write_synthetic_apk(
    path: Path,
    *,
    dex_classes: list[str] | None = None,
    manifest_bytes: bytes | None = None,
    extra_entries: dict[str, bytes] | None = None,
    omit_entries: set[str] | None = None,
) -> Path:
    classes = list(verifier.REQUIRED_DEX_CLASSES) if dex_classes is None else dex_classes
    manifest = build_binary_manifest() if manifest_bytes is None else manifest_bytes
    omitted = omit_entries or set()

    entries: dict[str, bytes] = {
        "AndroidManifest.xml": manifest,
        "classes.dex": build_minimal_dex(classes),
    }
    for lic in verifier.REQUIRED_FONT_LICENSES:
        entries[lic] = f"License text for {lic}\n".encode("utf-8")
    if extra_entries:
        entries.update(extra_entries)
    for key in omitted:
        entries.pop(key, None)

    with zipfile.ZipFile(path, "w") as zf:
        for name, content in entries.items():
            zf.writestr(name, content)
    return path


class VerifyReleaseApkTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_valid_synthetic_apk_passes_cli(self) -> None:
        apk = write_synthetic_apk(self.tmp / "valid.apk")
        self.assertEqual([], verifier.verify_apk(apk))
        proc = subprocess.run(
            [sys.executable, str(SCRIPT_DIR / "verify_release_apk.py"), str(apk)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("OK:", proc.stdout)

    def test_missing_bouncycastle_mappings_fails(self) -> None:
        classes = [
            c
            for c in verifier.REQUIRED_DEX_CLASSES
            if c != "org.bouncycastle.jcajce.provider.asymmetric.EdEC$Mappings"
        ]
        apk = write_synthetic_apk(self.tmp / "no-bc.apk", dex_classes=classes)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("EdEC$Mappings" in e for e in errors), errors)

    def test_missing_jsch_class_fails(self) -> None:
        classes = [
            c for c in verifier.REQUIRED_DEX_CLASSES if c != "com.jcraft.jsch.bc.ChaCha20Poly1305"
        ]
        apk = write_synthetic_apk(self.tmp / "no-jsch.apk", dex_classes=classes)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("ChaCha20Poly1305" in e for e in errors), errors)

    def test_missing_serializable_vault_model_fails(self) -> None:
        classes = [
            c for c in verifier.REQUIRED_DEX_CLASSES if c != "com.ivarna.akassh.core.vault.VaultData$$serializer"
        ]
        apk = write_synthetic_apk(self.tmp / "no-vault.apk", dex_classes=classes)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("VaultData$$serializer" in e for e in errors), errors)

    def test_forbidden_bouncycastle_suite_fails(self) -> None:
        classes = list(verifier.REQUIRED_DEX_CLASSES) + [
            "org.bouncycastle.jcajce.provider.asymmetric.FrodoKEM$Mappings"
        ]
        apk = write_synthetic_apk(self.tmp / "frodokem.apk", dex_classes=classes)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("FrodoKEM$Mappings" in e for e in errors), errors)

    def test_picnic_resource_fails(self) -> None:
        apk = write_synthetic_apk(
            self.tmp / "picnic.apk",
            extra_entries={"org/bouncycastle/pqc/legacy/picnic/lowmcL1.bin.properties": b"data"},
        )
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("Picnic" in e for e in errors), errors)

    def test_debug_probes_and_prof_fail(self) -> None:
        apk = write_synthetic_apk(
            self.tmp / "debug-probes.apk",
            extra_entries={
                "DebugProbesKt.bin": b"probe",
                "assets/dexopt/baseline.prof": b"prof",
            },
        )
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("DebugProbesKt.bin" in e for e in errors), errors)
        self.assertTrue(any("baseline.prof" in e for e in errors), errors)

    def test_missing_font_license_fails(self) -> None:
        apk = write_synthetic_apk(
            self.tmp / "missing-lic.apk",
            omit_entries={"assets/licenses/OFL-JetBrainsMono.txt"},
        )
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("OFL-JetBrainsMono.txt" in e for e in errors), errors)

    def test_extra_exported_receiver_fails(self) -> None:
        manifest = build_binary_manifest(
            extra_components=[
                ("receiver", "androidx.profileinstaller.ProfileInstallReceiver", True, True)
            ]
        )
        apk = write_synthetic_apk(self.tmp / "exported-receiver.apk", manifest_bytes=manifest)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("ProfileInstallReceiver" in e for e in errors), errors)

    def test_implicit_exported_intent_filter_fails(self) -> None:
        manifest = build_binary_manifest(
            extra_components=[("receiver", "com.example.SneakyReceiver", None, True)]
        )
        apk = write_synthetic_apk(self.tmp / "implicit-exported.apk", manifest_bytes=manifest)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("SneakyReceiver" in e for e in errors), errors)

    def test_allow_backup_true_and_debuggable_true_fail(self) -> None:
        manifest = build_binary_manifest(allow_backup=True, debuggable=True)
        apk = write_synthetic_apk(self.tmp / "backup-debug.apk", manifest_bytes=manifest)
        errors = verifier.verify_apk(apk)
        self.assertTrue(any("allowBackup" in e for e in errors), errors)
        self.assertTrue(any("debuggable" in e for e in errors), errors)

    def test_non_empty_or_missing_task_affinity_fails(self) -> None:
        manifest_nonempty = build_binary_manifest(main_task_affinity="com.ivarna.akassh")
        apk1 = write_synthetic_apk(self.tmp / "affinity-nonempty.apk", manifest_bytes=manifest_nonempty)
        errors1 = verifier.verify_apk(apk1)
        self.assertTrue(any("taskAffinity" in e for e in errors1), errors1)

        manifest_missing = build_binary_manifest(main_task_affinity=None)
        apk2 = write_synthetic_apk(self.tmp / "affinity-missing.apk", manifest_bytes=manifest_missing)
        errors2 = verifier.verify_apk(apk2)
        self.assertTrue(any("taskAffinity" in e for e in errors2), errors2)


if __name__ == "__main__":
    unittest.main()
