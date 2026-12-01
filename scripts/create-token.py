#!/usr/bin/env python3
"""Create a private bearer-token file without printing the token or overwriting a file."""
import os
import pathlib
import secrets
import sys

if len(sys.argv) != 2:
    raise SystemExit("Usage: python3 scripts/create-token.py /absolute/path/app-server.token")
path = pathlib.Path(sys.argv[1])
if not path.is_absolute():
    raise SystemExit("The token path must be absolute.")
fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, "w") as output:
    output.write(secrets.token_urlsafe(48) + "\n")
print(f"Created private token file: {path}")
