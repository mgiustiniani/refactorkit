#!/usr/bin/env python3
"""Export RefactorKit's official JSON Schema contract bundle for downstream consumers.

Copies all `docs/*-schema.json` files into a target directory alongside a
`manifest.json` naming the RefactorKit version parsed from `build.gradle.kts`.
Downstream IDEs should pin this bundle at build/CI time rather than trusting
runtime-supplied schemas from a daemon process.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
from pathlib import Path


def read_version(repo_root: Path) -> str:
    gradle = (repo_root / "build.gradle.kts").read_text(encoding="utf-8")
    match = re.search(r'^\s*version\s*=\s*"([^"]+)"', gradle, re.MULTILINE)
    if not match:
        raise RuntimeError("Could not determine RefactorKit version from build.gradle.kts")
    return match.group(1)


def find_schemas(repo_root: Path) -> list[Path]:
    docs = repo_root / "docs"
    schemas = sorted(docs.glob("*-schema.json"))
    if not schemas:
        raise RuntimeError(f"No *-schema.json files found under {docs}")
    return schemas


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, help="Output directory for exported schemas")
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parent.parent
    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    version = read_version(repo_root)
    schemas = find_schemas(repo_root)

    for src in schemas:
        # Validate JSON before exporting.
        json.loads(src.read_text(encoding="utf-8"))
        shutil.copy2(src, out_dir / src.name)

    manifest = {
        "schemaBundleVersion": 1,
        "product": "refactorkit",
        "version": version,
        "schemas": [src.name for src in schemas],
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    print(f"Exported {len(schemas)} schemas for RefactorKit {version} to {out_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
