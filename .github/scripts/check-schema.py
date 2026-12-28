"""Validate the public v0 schema and exercise representative storage descriptors."""

import json
import sys
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker

schema = json.loads(Path(".bitferry-v0.schema.json").read_text(encoding="utf-8"))
if schema["$id"] != "https://bitferry.org/schemas/volume-v0.schema.json":
    raise ValueError("Unexpected public volume schema URL")
Draft202012Validator.check_schema(schema)
validator = Draft202012Validator(schema, format_checker=FormatChecker())
stamp = "2026-01-01T10:00:00Z"
volume = {"bitferry": "0", "volume": "feedabcd", "modified": stamp}
validator.validate(volume)
for operation in ("copy", "update", "replicate", "equalize", "backup", "restore"):
    task = {
        "task": "deadbeef", "modified": stamp, "operation": operation,
        "backend": "restic" if operation in ("backup", "restore") else "rclone",
        "source": {"endpoint": "bitferry", "volume": volume["volume"]},
        "destination": {"endpoint": "local", "root": "/archive"},
    }
    validator.validate({**volume, "tasks": [task]})
    if validator.is_valid({**volume, "tasks": [{**task, "operation": "invalid"}]}):
        raise ValueError("Unknown task operation accepted")
for descriptor in sys.argv[1:]:
    validator.validate(json.loads(Path(descriptor).read_text(encoding="utf-8")))
