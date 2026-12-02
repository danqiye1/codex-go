#!/usr/bin/env python3
"""Build and check a signed APK using environment variables or private local signing material."""
import json
import os
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parents[1]
environment = os.environ.copy()
names = ("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
if not any(environment.get(name) for name in names):
    path = root / ".signing/signing.json"
    if not path.is_file():
        raise SystemExit("Restore your .signing/ backup, or create the initial key with scripts/create-signing-key.py.")
    local = json.loads(path.read_text())
    environment.update({name: str(local.get(name, "")) for name in names})
if not all(environment.get(name) for name in names):
    raise SystemExit("All four Android signing environment variables must be configured.")
path = Path(environment["ANDROID_KEYSTORE_PATH"])
if not path.is_absolute():
    path = root / path
if not path.is_file():
    raise SystemExit("The configured release keystore does not exist.")
environment["ANDROID_KEYSTORE_PATH"] = str(path)
wrapper = "gradlew.bat" if os.name == "nt" else "gradlew"
result = subprocess.run([
    str(root / wrapper), ":shared:jvmTest", ":androidApp:lintRelease", ":androidApp:assembleRelease",
    "--console=plain", *sys.argv[1:],
], cwd=root, env=environment)
raise SystemExit(result.returncode)
