#!/usr/bin/env python3
"""APK product-name audit regression tests (no SDK or packaged application required)."""

from contextlib import redirect_stderr, redirect_stdout
import gzip
import io
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest import mock
import zipfile

import scan_apk_brand_candidates as brand


APPROVED_FEEDBACK = "https://github.com/147258369zhh-lgtm/NEW-NEXUS/issues"


def fake_dex(*strings):
    encoded = [value.encode("ascii") for value in strings]
    data = bytearray(112 + len(encoded) * 4)
    data[:8] = b"dex\n035\0"
    struct.pack_into("<II", data, 56, len(encoded), 112)
    for i, value in enumerate(encoded):
        struct.pack_into("<I", data, 112 + 4 * i, len(data))
        data += bytes([len(value)]) + value + b"\0"
    struct.pack_into("<III", data, 32, len(data), 112, 0x12345678)
    return data


def valid_catalog():
    return {"lucidquery": {"models": {"lucidquery-nexus-coder": {
        "id": "lucidquery-nexus-coder", "name": "LucidQuery Nexus Coder",
    }}}}


class ApkBrandAuditTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.work = Path(self.tmp.name)
        self.apk = self.work / "test.apk"
        self.report = self.work / "report.json"
        self.rules = brand.load_allowlist(brand.DEFAULT_ALLOWLIST)

    def run_audit(self, hits):
        document = {"candidates": hits}
        return brand.audit(document, self.rules, brand.DEFAULT_ALLOWLIST)

    def test_retired_package_boundaries(self):
        for text in ("fuck.andes", "FUCK.ANDES.client", "Lfuck/andes/App;", "appId: fuck.andes"):
            with self.subTest(text=text):
                self.assertTrue(brand.RETIRED_PACKAGE_TOKEN.fullmatch(brand.TERM.search(text).group()))
        for text in ("metadata", "beta", "unfuck.andes", "fuck.andesclient", "aLfuck/andes/App;",
                     "_fuck.andes.vendor", "fuck.andes_custom"):
            with self.subTest(text=text):
                self.assertIsNone(brand.TERM.search(text))

    def test_rules_require_exact_content_and_scan_domain(self):
        rows = []
        brand.hits(APPROVED_FEEDBACK, "dex", "classes12.dex", "test", rows)
        brand.hits(APPROVED_FEEDBACK + "/new", "dex", "classes12.dex", "test", rows)
        brand.hits(APPROVED_FEEDBACK, "plain-text", "assets/help.txt", "test", rows)
        brand.hits("selectedEtaService", "dex", "classes.dex", "test", rows)
        brand.hits(APPROVED_FEEDBACK, "dex", "classes01.dex", "test", rows)
        self.assertEqual(4, self.run_audit(rows))
        self.assertEqual(["approved"] + ["unapproved"] * 4, [item["review"] for item in rows])

    def test_legacy_import_rules_do_not_allow_product_copy_or_retired_package(self):
        rows = []
        for text in ("eta-backup", "Eta 备份缺少版本", "Mangi-11/Eta", "我是 Eta", "欢迎使用 Eta",
                     "Eta 备份缺少版本，欢迎使用", "fuck.andes", "<!-- Eta 导入记忆 -->"):
            brand.hits(text, "dex", "classes3.dex", "test", rows)
        brand.hits("Eta", "aapt2-strings", "resources.arsc", "test", rows)
        self.assertEqual(6, self.run_audit(rows))
        self.assertEqual(["approved"] * 3 + ["unapproved"] * 6, [item["review"] for item in rows])

    def test_retired_package_cannot_be_approved(self):
        rows = []
        brand.hits("fuck.andes.client", "dex", "classes.dex", "test", rows)
        self.rules["dex", "classes*.dex", None, rows[0]["value_sha256"]] = {"id": "forbidden"}
        self.assertEqual(1, self.run_audit(rows))

    def test_compiler_checksum_map_audits_each_decoded_descriptor(self):
        rows = []
        brand.dex_hits(r'~~~{"Landroidx/compose/material/icons/filled/DriveEtaKt;":"00abc123",'
                       r'"Lio/github/nexo/\u0045taService;":"-123af"}', "classes.dex", "test", rows)
        self.assertEqual(1, self.run_audit(rows))
        self.assertEqual(["approved", "unapproved"], [item["review"] for item in rows])
        self.assertTrue(all(item["kind"] == "dex-checksum-descriptor" for item in rows))
        with self.assertRaisesRegex(ValueError, "invalid D8 checksum"):
            brand.dex_hits(r'~~~{"Ltest/\u0045ta;":"no-checksum"}', "classes.dex", "test", [])

    def test_catalog_values_need_exact_json_pointer(self):
        catalog = valid_catalog()
        catalog["other"] = {"models": {"lucidquery-nexus-coder": {"name": "LucidQuery Nexus Coder"}}}
        rows = []
        brand.json_hits(catalog, "", rows)
        self.assertEqual(2, self.run_audit(rows))
        self.assertEqual(["approved"] * 3 + ["unapproved"] * 2, [item["review"] for item in rows])

    def write_apk(self, *, strings=(APPROVED_FEEDBACK,), payload=None):
        if payload is None:
            payload = gzip.compress(json.dumps(valid_catalog()).encode("utf-8"))
        with zipfile.ZipFile(self.apk, "w") as apk:
            apk.writestr("AndroidManifest.xml", b"\x03\x00\x08\x00")
            apk.writestr("resources.arsc", b"resource data")
            apk.writestr("classes.dex", fake_dex(*strings))
            apk.writestr(brand.CATALOG_ENTRY, payload)
            apk.writestr("assets/example.dat", b"\0\x01\x02")

    def run_cli(self, *args):
        def mock_aapt2(command, **kwargs):
            return b"Android Asset Packaging Tool (fake)\n" if command[1] == "version" else b""

        argv = [brand.__file__, str(self.apk), "--report", str(self.report), *args]
        with mock.patch.object(sys, "argv", argv), mock.patch.object(brand, "find_aapt2", return_value="aapt2"), \
                mock.patch.object(brand.subprocess, "check_output", side_effect=mock_aapt2), \
                redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            try:
                exit_code = brand.main()
            except SystemExit as error:
                exit_code = error.code
        return exit_code, json.loads(self.report.read_text(encoding="utf-8"))

    def test_strict_cli_writes_report_on_pass_and_unknown_hit(self):
        self.write_apk()
        exit_code, report = self.run_cli("--strict")
        self.assertEqual(0, exit_code)
        self.assertEqual("passed", report["audit"]["status"])
        self.assertEqual(4, report["audit"]["approved_hits"])
        self.assertEqual(1, report["counts"]["gzip_json_catalogs"])
        self.assertEqual(["assets/example.dat"], [row["entry"] for row in report["binary_content_exclusions"]])
        self.write_apk(strings=(APPROVED_FEEDBACK, "Nexus product"))
        exit_code, report = self.run_cli("--allowlist", str(brand.DEFAULT_ALLOWLIST))
        self.assertEqual(1, exit_code)
        self.assertEqual("failed", report["audit"]["status"])
        self.assertEqual(1, report["audit"]["unapproved_hits"])
        self.assertEqual(brand.digest(self.apk), report["sha256"])

    def test_corrupt_catalog_or_unknown_structure_fails_with_error_report(self):
        for payload in (b"not gzip", gzip.compress(b'{"provider":{"models":[]}}'),
                        gzip.compress(b'{"provider":{},"provider":{"models":{}}}')):
            with self.subTest(payload=payload):
                self.write_apk(payload=payload)
                exit_code, report = self.run_cli("--strict")
                self.assertEqual(1, exit_code)
                self.assertEqual("error", report["audit"]["status"])
                self.assertEqual("scan", report["error"]["phase"])
                self.assertIn(brand.CATALOG_ENTRY, report["error"]["message"])

    def test_malformed_allowlist_fails_with_error_report(self):
        path = self.work / "rules.json"
        path.write_text('{"schema":1,"rules":[{"entry":"*"}]}', encoding="utf-8")
        exit_code, report = self.run_cli("--allowlist", str(path))
        self.assertEqual(1, exit_code)
        self.assertEqual("error", report["audit"]["status"])
        self.assertEqual("allowlist", report["error"]["phase"])


if __name__ == "__main__":
    unittest.main()
