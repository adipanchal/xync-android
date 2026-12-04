#!/usr/bin/env python3
"""Consistency check: PROTOCOL.md <-> schema.json <-> fixtures <-> vectors.

    tools/.venv/bin/python tools/check_protocol.py

Fails (exit 1) if any message type is missing from one of them, a fixture does not match
the schema, or the vector files are stale.
"""
from __future__ import annotations

import re
import sys

import xyncproto as bp
import gen_vectors


def md_message_types() -> set[str]:
    """Types listed in the first column of the §6 message tables."""
    text = (bp.PROTOCOL_DIR / "PROTOCOL.md").read_text()
    section = text.split("## 6. Messages", 1)[1].split("\n## 7.", 1)[0]
    return set(re.findall(r"^\| `([a-z]+(?:\.[a-z]+)*)` \|", section, flags=re.M))


def main() -> int:
    problems: list[str] = []
    schema_types = set(bp.load_schema()["messages"])
    md_types = md_message_types()

    for t in sorted(schema_types - md_types):
        problems.append(f"schema.json has {t!r} but PROTOCOL.md §6 does not")
    for t in sorted(md_types - schema_types):
        problems.append(f"PROTOCOL.md §6 has {t!r} but schema.json does not")

    fixtures = bp.load_fixtures()
    covered = set()
    for name, msg in fixtures.items():
        t = msg.get("type")
        covered.add(t)
        if not (name == t or name.startswith(f"{t}.")):
            problems.append(f"fixture {name}.json: file name must be <type>.json or <type>.<variant>.json (type is {t!r})")
        for err in bp.validate_message(msg, strict=True):
            problems.append(f"fixture {name}.json: {err}")
    for t in sorted(schema_types - covered):
        problems.append(f"no fixture for message type {t!r}")

    for fname, obj in gen_vectors.build_all().items():
        path = bp.VECTORS_DIR / fname
        if not path.exists() or path.read_text() != gen_vectors.dump(obj):
            problems.append(f"vectors/{fname} is stale: run tools/gen_vectors.py")

    if problems:
        print("\n".join("FAIL " + p for p in problems))
        return 1
    print(f"ok: {len(schema_types)} message types, {len(fixtures)} fixtures, PROTOCOL.md and vectors consistent")
    return 0


if __name__ == "__main__":
    sys.exit(main())
