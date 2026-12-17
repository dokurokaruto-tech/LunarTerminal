#!/usr/bin/env python3
"""
AI Generated Images 配下の旧形式ファイル名 (GEN_YYYYMMDD_HHmmss_SSS_xxxx.png) を
My Digital Record 形式 (YYYYMMDD_HHmmss_SSS_GEN_xxxx.png) へ一括リネームし、
.metadata/<date>/<name>.json および _index.json のキーも同時に同期するスクリプト。

使い方:
  1. まずドライランで確認:
     python rename_to_mydigitalrecord_format.py
  2. 問題なければ本番実行:
     python rename_to_mydigitalrecord_format.py --apply
"""

from __future__ import annotations

import argparse
import json
import re
from pathlib import Path

DEFAULT_IMAGES_DIR = Path(r"D:\Google Drive\AI Generated Images")
DATE_DIR_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
OLD_GEN_RE = re.compile(
    r"^(GEN|THUMB|IMG|Screenshot)[_-](20\d{6})[_-](\d{6}(?:_\d{3})?)[_-](.+)$",
    re.IGNORECASE,
)
IMAGE_SUFFIXES = {".png", ".jpg", ".jpeg", ".webp"}


def to_my_digital_record_name(filename: str) -> str:
    match = OLD_GEN_RE.match(filename.strip())
    if not match:
        return filename
    tag = match.group(1).upper()
    ymd = match.group(2)
    hms = match.group(3)
    rest = match.group(4)
    return f"{ymd}_{hms}_{tag}_{rest}"


def rename_in_dir(images_root: Path, apply: bool, agent_meta_root: Path | None) -> None:
    if not images_root.is_dir():
        raise SystemExit(f"Folder not found: {images_root}")

    meta_root = images_root / ".metadata"
    total_images = 0
    total_sidecars = 0
    total_indexes = 0
    skipped_collisions = 0

    date_dirs = sorted(
        (d for d in images_root.iterdir() if d.is_dir() and DATE_DIR_RE.match(d.name)),
        key=lambda d: d.name,
    )

    for date_dir in date_dirs:
        date_str = date_dir.name
        rename_map: dict[str, str] = {}

        for img in sorted(date_dir.iterdir()):
            if not img.is_file() or img.suffix.lower() not in IMAGE_SUFFIXES:
                continue
            new_name = to_my_digital_record_name(img.name)
            if new_name == img.name:
                continue
            target = date_dir / new_name
            if target.exists():
                print(f"[SKIP collision] {date_str}/{img.name} -> {new_name}")
                skipped_collisions += 1
                continue
            rename_map[img.name] = new_name
            total_images += 1
            if apply:
                img.rename(target)

        if not rename_map:
            continue

        sample_old, sample_new = next(iter(rename_map.items()))
        mode = "RENAMED" if apply else "DRY-RUN"
        print(f"[{mode}] {date_str}: {len(rename_map)} images (e.g. {sample_old} -> {sample_new})")

        # 1. Sync AI Generated Images/.metadata/<date>/ sidecars & _index.json
        date_meta_dir = meta_root / date_str
        if date_meta_dir.is_dir():
            for old_name, new_name in rename_map.items():
                old_json = date_meta_dir / f"{old_name}.json"
                new_json = date_meta_dir / f"{new_name}.json"
                if old_json.is_file() and not new_json.exists():
                    total_sidecars += 1
                    if apply:
                        old_json.rename(new_json)

            index_file = date_meta_dir / "_index.json"
            if index_file.is_file():
                try:
                    raw = json.loads(index_file.read_text(encoding="utf-8"))
                except Exception as exc:
                    print(f"[WARN] Could not parse {index_file}: {exc}")
                    raw = None
                if isinstance(raw, dict):
                    updated = {}
                    changed = False
                    for k, v in raw.items():
                        nk = rename_map.get(k, to_my_digital_record_name(k))
                        if nk != k:
                            changed = True
                        updated[nk] = v
                    if changed:
                        total_indexes += 1
                        if apply:
                            index_file.write_text(
                                json.dumps(updated, ensure_ascii=False, separators=(",", ":")),
                                encoding="utf-8",
                            )

        # 2. Sync pc-generation-agent/data/metadata/<date>/ sidecars if present
        if agent_meta_root is not None:
            agent_date_meta = agent_meta_root / date_str
            if agent_date_meta.is_dir():
                for old_name, new_name in rename_map.items():
                    old_json = agent_date_meta / f"{old_name}.json"
                    new_json = agent_date_meta / f"{new_name}.json"
                    if old_json.is_file() and not new_json.exists():
                        total_sidecars += 1
                        if apply:
                            old_json.rename(new_json)

    print("-" * 60)
    print(f"Mode              : {'APPLY (done)' if apply else 'DRY-RUN (no files changed)'}")
    print(f"Images to rename  : {total_images}")
    print(f"Sidecar JSONs     : {total_sidecars}")
    print(f"_index.json files : {total_indexes}")
    print(f"Skipped collisions: {skipped_collisions}")
    if not apply and total_images > 0:
        print("\nRun with --apply to perform the rename.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Rename AI Generated Images to My Digital Record format.")
    parser.add_argument("--dir", type=Path, default=DEFAULT_IMAGES_DIR, help="Root AI Generated Images folder")
    parser.add_argument("--apply", action="store_true", help="Actually rename files (default is dry-run)")
    args = parser.parse_args()

    script_dir = Path(__file__).resolve().parent
    agent_meta = script_dir / "data" / "metadata"
    rename_in_dir(args.dir, args.apply, agent_meta if agent_meta.is_dir() else None)


if __name__ == "__main__":
    main()
