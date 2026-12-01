#!/usr/bin/env python3
"""Rebuild exactly the schema subset already consumed by this client."""
import json
import pathlib
import re
import sys

if len(sys.argv) != 3 or not re.fullmatch(r"\d+\.\d+\.\d+", sys.argv[2]):
    raise SystemExit("Usage: python3 scripts/update-protocol.py SCHEMA_DIRECTORY VERSION")
root = pathlib.Path(__file__).resolve().parents[1]
baseline = root / "protocol/codex-0.172.0.schema.json"
names = json.loads(baseline.read_text())
source = pathlib.Path(sys.argv[1])
bundle = {name: json.loads((source / (name + ".json")).read_text()) for name in names}
destination = root / "protocol" / f"codex-{sys.argv[2]}.schema.json"
destination.write_text(json.dumps(bundle, separators=(",", ":")) + "\n")
print(f"Wrote {len(bundle)} schemas to {destination.relative_to(root)}")
