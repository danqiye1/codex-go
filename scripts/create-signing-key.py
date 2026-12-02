#!/usr/bin/env python3
"""Create a persistent, private Android release identity. Never overwrite an existing key."""
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess

root = Path(__file__).resolve().parents[1]
private = root / ".signing"
keystore = private / "codex-go-release.p12"
credentials = private / "signing.json"
if keystore.exists() or credentials.exists():
    raise SystemExit("Signing material already exists. Reuse it; do not generate a replacement key.")
java_home = os.environ.get("JAVA_HOME")
keytool = str(Path(java_home) / "bin/keytool") if java_home else shutil.which("keytool")
if not keytool:
    raise SystemExit("Install JDK 21 and configure JAVA_HOME first.")
private.mkdir(mode=0o700, exist_ok=True)
private.chmod(0o700)
password = secrets.token_urlsafe(48)
config = {
    "ANDROID_KEYSTORE_PATH": str(keystore.relative_to(root)),
    "ANDROID_KEYSTORE_PASSWORD": password,
    "ANDROID_KEY_ALIAS": "codex-go",
    "ANDROID_KEY_PASSWORD": password,
}
environment = os.environ.copy()
environment.update(config)
subprocess.run([
    keytool, "-genkeypair", "-noprompt", "-storetype", "PKCS12",
    "-keystore", str(keystore), "-alias", config["ANDROID_KEY_ALIAS"],
    "-storepass:env", "ANDROID_KEYSTORE_PASSWORD", "-keypass:env", "ANDROID_KEY_PASSWORD",
    "-keyalg", "RSA", "-keysize", "4096", "-validity", "10000",
    "-dname", "CN=Codex Go, OU=Android, O=Codex Go",
], env=environment, check=True)
keystore.chmod(0o600)
descriptor = os.open(credentials, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(descriptor, "w") as output:
    json.dump(config, output, indent=2)
    output.write("\n")
print("Created .signing/codex-go-release.p12 and .signing/signing.json.")
print("Back up both private files together. They are excluded from Git and release uploads.")
