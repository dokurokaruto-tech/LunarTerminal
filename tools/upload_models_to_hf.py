"""
Upload SDXL checkpoint(s) and LoRAs from local StabilityMatrix directory
to a private Hugging Face model repository with batch commits & resume support.

Usage:
    python tools/upload_models_to_hf.py --repo-name lunar-sd-models --checkpoints waiNSFWIllustrious_v140.safetensors
"""

from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

from huggingface_hub import CommitOperationAdd, HfApi

DEFAULT_MODELS_ROOT = Path(r"C:\AI\StabilityMatrix\Data\Models")
ALLOWED_EXTS = {".safetensors", ".ckpt"}


def list_model_files(directory: Path, only_names: list[str] | None = None) -> list[Path]:
    if not directory.is_dir():
        return []
    files = sorted(
        (
            p
            for p in directory.iterdir()
            if p.is_file() and p.suffix.lower() in ALLOWED_EXTS
        ),
        key=lambda p: p.name.lower(),
    )
    if only_names:
        wanted = {n.strip().lower() for n in only_names if n.strip()}
        files = [p for p in files if p.name.lower() in wanted]
    return files


def format_gb(num_bytes: int) -> str:
    return f"{num_bytes / (1024 ** 3):.2f} GB"


def main() -> int:
    parser = argparse.ArgumentParser(description="Upload SDXL models to HF Private repo")
    parser.add_argument("--repo-name", default="lunar-sd-models", help="Repository name (without username)")
    parser.add_argument("--repo-id", default="", help="Full repo id (username/repo-name); overrides --repo-name")
    parser.add_argument("--models-root", default=str(DEFAULT_MODELS_ROOT), help="StabilityMatrix Models directory")
    parser.add_argument(
        "--checkpoints",
        nargs="*",
        default=None,
        help="Specific checkpoint filenames to upload (omit for all)",
    )
    parser.add_argument("--skip-loras", action="store_true", help="Skip LoRA uploads")
    parser.add_argument("--batch-size", type=int, default=12, help="LoRA files per commit batch")
    parser.add_argument("--dry-run", action="store_true", help="Show plan without uploading")
    args = parser.parse_args()

    api = HfApi()
    me = api.whoami()
    username = me.get("name", "")
    if not username:
        print("ERROR: Could not determine Hugging Face username from current token.", file=sys.stderr)
        return 1

    repo_id = args.repo_id.strip() or f"{username}/{args.repo_name.strip()}"
    models_root = Path(args.models_root)
    ckpt_dir = models_root / "StableDiffusion"
    lora_dir = models_root / "Lora"

    ckpts = list_model_files(ckpt_dir, args.checkpoints)
    loras = [] if args.skip_loras else list_model_files(lora_dir)

    if not ckpts and not loras:
        print("ERROR: No matching model files found.", file=sys.stderr)
        return 1

    total_bytes = sum(p.stat().st_size for p in ckpts) + sum(p.stat().st_size for p in loras)
    print(f"Target HF Private Repo: {repo_id}", flush=True)
    print(f"Checkpoints: {len(ckpts)} ({format_gb(sum(p.stat().st_size for p in ckpts))})", flush=True)
    for p in ckpts:
        print(f"  - checkpoints/{p.name} ({format_gb(p.stat().st_size)})", flush=True)
    print(f"LoRAs: {len(loras)} ({format_gb(sum(p.stat().st_size for p in loras))})", flush=True)
    print(f"Total planned: {len(ckpts) + len(loras)} files ({format_gb(total_bytes)})", flush=True)

    if args.dry_run:
        return 0

    print("Creating/verifying private repository...", flush=True)
    api.create_repo(repo_id=repo_id, repo_type="model", private=True, exist_ok=True)

    existing_files = set(api.list_repo_files(repo_id=repo_id, repo_type="model"))
    print(f"Already in repo: {len(existing_files)} files", flush=True)

    started_all = time.monotonic()

    # 1. Upload checkpoints one by one
    for idx, ckpt_path in enumerate(ckpts, start=1):
        remote_path = f"checkpoints/{ckpt_path.name}"
        if remote_path in existing_files:
            print(f"[Checkpoint {idx}/{len(ckpts)}] SKIP (already exists): {remote_path}", flush=True)
            continue
        t0 = time.monotonic()
        print(
            f"[Checkpoint {idx}/{len(ckpts)}] Uploading {ckpt_path.name} ({format_gb(ckpt_path.stat().st_size)})...",
            flush=True,
        )
        api.upload_file(
            path_or_fileobj=str(ckpt_path),
            path_in_repo=remote_path,
            repo_id=repo_id,
            repo_type="model",
            commit_message=f"Upload checkpoint {ckpt_path.name}",
        )
        dt = time.monotonic() - t0
        mb_s = (ckpt_path.stat().st_size / (1024 * 1024)) / max(dt, 0.1)
        print(f"  -> Done in {dt:.1f}s ({mb_s:.1f} MB/s)", flush=True)
        existing_files.add(remote_path)

    # 2. Upload LoRAs in resumable commit batches
    pending_loras = [p for p in loras if f"loras/{p.name}" not in existing_files]
    skipped_loras = len(loras) - len(pending_loras)
    if skipped_loras:
        print(f"[LoRAs] Skipping {skipped_loras} already uploaded file(s).", flush=True)

    batch_size = max(1, int(args.batch_size))
    total_batches = (len(pending_loras) + batch_size - 1) // batch_size
    uploaded_lora_count = 0

    for b_idx in range(total_batches):
        chunk = pending_loras[b_idx * batch_size : (b_idx + 1) * batch_size]
        chunk_bytes = sum(p.stat().st_size for p in chunk)
        t0 = time.monotonic()
        print(
            f"[LoRA Batch {b_idx + 1}/{total_batches}] Uploading {len(chunk)} files ({format_gb(chunk_bytes)})...",
            flush=True,
        )
        ops = [
            CommitOperationAdd(
                path_in_repo=f"loras/{p.name}",
                path_or_fileobj=str(p),
            )
            for p in chunk
        ]
        api.create_commit(
            repo_id=repo_id,
            repo_type="model",
            operations=ops,
            commit_message=f"Upload LoRA batch {b_idx + 1}/{total_batches} ({len(chunk)} files)",
        )
        dt = time.monotonic() - t0
        mb_s = (chunk_bytes / (1024 * 1024)) / max(dt, 0.1)
        uploaded_lora_count += len(chunk)
        for p in chunk:
            existing_files.add(f"loras/{p.name}")
        print(
            f"  -> Batch {b_idx + 1}/{total_batches} done in {dt:.1f}s ({mb_s:.1f} MB/s) | "
            f"Progress: {skipped_loras + uploaded_lora_count}/{len(loras)} LoRAs",
            flush=True,
        )

    # 3. Upload lightweight catalog manifest.json for instant /models listing
    final_files = sorted(api.list_repo_files(repo_id=repo_id, repo_type="model"))
    ckpt_names = sorted(
        f[len("checkpoints/") :]
        for f in final_files
        if f.startswith("checkpoints/") and Path(f).suffix.lower() in ALLOWED_EXTS
    )
    lora_names = sorted(
        f[len("loras/") :]
        for f in final_files
        if f.startswith("loras/") and Path(f).suffix.lower() in ALLOWED_EXTS
    )
    manifest = {
        "repo_id": repo_id,
        "updated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "checkpoints": ckpt_names,
        "loras": lora_names,
    }
    api.upload_file(
        path_or_fileobj=json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8"),
        path_in_repo="manifest.json",
        repo_id=repo_id,
        repo_type="model",
        commit_message="Update model catalog manifest.json",
    )

    elapsed_all = time.monotonic() - started_all
    print(
        f"\nALL DONE in {elapsed_all:.1f}s! Repo: https://huggingface.co/{repo_id} "
        f"(checkpoints={len(ckpt_names)}, loras={len(lora_names)})",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
