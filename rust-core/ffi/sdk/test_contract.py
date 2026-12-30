import unittest
from pathlib import Path
from verify import check_header, verify
from tempfile import TemporaryDirectory
import json

HEADER = Path(__file__).with_name("abi-v1.h").read_text()


class Compatibility(unittest.TestCase):
    def test_incompatible_changes(self):
        for old, new in [
            ("uint16_t GOYDPI_CALL", "uint32_t GOYDPI_CALL"),
            ("goydpi_v1_reload", "goydpi_v1_other"),
            ("tcp_up, tcp_down", "tcp_down, tcp_up"),
            ("GOYDPI_BUSY = 12", "GOYDPI_BUSY = 20"),
            ("__cdecl", "__stdcall"),
        ]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                check_header(HEADER, HEADER.replace(old, new))

    def test_additive_export(self):
        check_header(HEADER, HEADER + "\nint32_t GOYDPI_CALL goydpi_v1_future(void);")

    def test_corruption_stops_before_execution(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "manifest.json").write_text(json.dumps({"abi": 1, "sha256": {"test": "0"*64}}))
            (root / "test").write_bytes(b"damaged")
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                verify(root)


if __name__ == "__main__":
    unittest.main()
