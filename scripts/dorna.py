"""Prepare the exact signed-app input pinned in dorna.json. Never use 'latest'."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

FILES = {"speech.json", "models.json", "marked.tsv", "phrases.tsv", "artists.tsv", "context.json", "libdorna.so",
         "english-fa.bin", "cmudict-LICENSE"}
ROOT = Path(__file__).resolve().parents[1]


def checked(pin, archive):
    if (pin["abi"] != 1 or set(pin["files"]) != FILES or
            not re.fullmatch("[0-9a-f]{40}", pin["source"]) or
            not re.fullmatch("[0-9a-f]{64}", pin["core"]) or
            not re.fullmatch(r"v\d+\.\d+\.\d+", pin["tag"])):
        raise ValueError("Incompatible Persian speech bundle. Check dorna.json.")
    if hashlib.sha256(archive.read_bytes()).hexdigest() != pin["sha256"]:
        raise ValueError("Persian engine archive digest mismatch. Check the pinned release.")
    with zipfile.ZipFile(archive) as bundle:
        result = {}
        for name in FILES:
            data = bundle.read(name)
            if not data or hashlib.sha256(data).hexdigest() != pin["files"][name]:
                raise ValueError(f"Incorrect Persian speech file: {name}")
            result[name] = data
    lib = result["libdorna.so"]
    if lib[:5] != b"\x7fELF\x02" or lib[18:20] != b"\xb7\x00" or pin["core"].encode() not in lib:
        raise ValueError("The speech core must be the pinned Android ARM64 library")
    return result


def prepare(destination, archive=None):
    pin = json.loads((ROOT / "dorna.json").read_bytes())
    destination.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as temp:
        if archive is None:
            if not re.fullmatch("[0-9a-f]{64}", pin["sha256"]):
                raise ValueError("Invalid speech release digest")
            # Versioned desktop installers are pruned after each Smart Voices update.
            name = f"dorna-android-arm64-{pin['sha256']}.zip"
            archive = Path(temp) / name
            url = "https://github.com/saostad/smart-voices/releases/download/dorna-android/" + name
            subprocess.run(["curl", "--fail", "--silent", "--show-error", "--location",
                            "--proto", "=https", "--output", str(archive), url], check=True)
        files = checked(pin, archive)
        resources = destination / "resources"
        if resources.exists():
            shutil.rmtree(resources)
        shutil.copytree(ROOT / "app/src/main/resources", resources)
        persian = resources / "app/readly/persian"
        persian.mkdir(parents=True, exist_ok=True)
        native = destination / "jniLibs/arm64-v8a"
        native.mkdir(parents=True, exist_ok=True)
        for name, data in files.items():
            ((native if name.endswith(".so") else persian) / name).write_bytes(data)
        for key in ("source", "core"):
            (persian / (key + ".txt")).write_text(pin[key])
        print("Verified Dorna", pin["tag"], pin["core"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("destination", type=Path)
    parser.add_argument("--archive", type=Path)
    args = parser.parse_args()
    prepare(args.destination, args.archive)
