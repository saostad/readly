import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zipfile

from dorna import FILES, checked


class BundleTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.archive = Path(tmp.name) / "release.zip"
        self.pin = {"abi": 1, "source": "1" * 40, "core": "2" * 64, "tag": "v1.0.0"}
        self.pack()

    def pack(self, arch=b"\xb7\x00"):
        self.data = {name: name.encode() for name in FILES}
        self.data["libdorna.so"] = b"\x7fELF\x02" + bytes(13) + arch + self.pin["core"].encode()
        with zipfile.ZipFile(self.archive, "w") as bundle:
            for name, data in self.data.items():
                bundle.writestr(name, data)
        self.pin["files"] = {k: hashlib.sha256(v).hexdigest() for k, v in self.data.items()}
        self.pin["sha256"] = hashlib.sha256(self.archive.read_bytes()).hexdigest()

    def test_verified_inputs(self):
        self.assertEqual(self.data, checked(self.pin, self.archive))

    def test_rejects_mixed_releases(self):
        for key, value in (("abi", 2), ("source", "main"), ("core", "a" * 64),
                           ("sha256", "b" * 64), ("tag", "latest")):
            with self.subTest(key=key), self.assertRaises(ValueError):
                checked({**self.pin, key: value}, self.archive)
        self.pin["files"]["models.json"] = "c" * 64
        with self.assertRaisesRegex(ValueError, "models.json"):
            checked(self.pin, self.archive)

    def test_rejects_x86_even_with_matching_hashes(self):
        self.pack(b"\x3e\x00")
        with self.assertRaisesRegex(ValueError, "ARM64"):
            checked(self.pin, self.archive)
