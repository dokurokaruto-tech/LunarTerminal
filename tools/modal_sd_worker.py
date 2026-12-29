"""
LunarTerminal Companion Modal Serverless SDXL Worker (L40S + Modal Volume)

Deploy:
    pip install modal
    modal setup
    modal volume create lunar-sd-models
    modal volume put lunar-sd-models <local_model.safetensors> /checkpoints/<model.safetensors>
    modal volume put lunar-sd-models <local_lora.safetensors> /loras/<lora.safetensors>
    modal deploy tools/modal_sd_worker.py

Optional API token protection:
    modal secret create lunar-sd-secret MODAL_SD_API_TOKEN=<your-secret-token>

Endpoints (matching LunarTerminal ModalImageGenClient.kt):
    GET  /health   -> GPU & model/LoRA counts
    GET  /models   -> Lists /models/checkpoints/*.safetensors and /models/loras/*.safetensors
    POST /generate -> Generates PNG(s) with dynamic checkpoint + multi-LoRA loading
"""

from __future__ import annotations

import base64
import io
import os
import random
import threading
import time
from pathlib import Path
from typing import Any

import modal

APP_NAME = "lunar-sd-worker"
VOLUME_NAME = "lunar-sd-models"
MODELS_ROOT = Path("/models")
CHECKPOINTS_DIR = MODELS_ROOT / "checkpoints"
LORAS_DIR = MODELS_ROOT / "loras"

image = (
    modal.Image.debian_slim(python_version="3.11")
    .pip_install(
        "fastapi[standard]>=0.115.0",
        "pydantic>=2.7.0",
        "torch>=2.4.0",
        "diffusers>=0.31.0",
        "transformers>=4.44.0",
        "accelerate>=0.34.0",
        "safetensors>=0.4.5",
        "peft>=0.13.0",
        "Pillow>=10.4.0",
    )
)

volume = modal.Volume.from_name(VOLUME_NAME, create_if_missing=True)
app = modal.App(APP_NAME, image=image)


def _list_safetensors(directory: Path) -> list[str]:
    if not directory.exists():
        return []
    return sorted(
        p.name
        for p in directory.iterdir()
        if p.is_file() and p.suffix.lower() in {".safetensors", ".ckpt"}
    )


@app.cls(
    gpu="L40S",
    volumes={str(MODELS_ROOT): volume},
    scaledown_window=180,
    timeout=300,
)
class LunarSDXLWorker:
    @modal.enter()
    def setup(self) -> None:
        self.pipe = None
        self.loaded_checkpoint: str | None = None
        self.loaded_loras: list[tuple[str, float]] = []
        self.idle_timeout_sec: int = 60
        self.last_activity_ts: float = time.monotonic()
        self.is_busy: bool = False
        self._start_idle_watchdog()

    def _start_idle_watchdog(self) -> None:
        def _loop() -> None:
            while True:
                time.sleep(2.0)
                if not self.is_busy:
                    idle_for = time.monotonic() - self.last_activity_ts
                    if idle_for >= max(15, min(180, int(self.idle_timeout_sec))):
                        print(f"[LunarSDXLWorker] Idle {idle_for:.1f}s >= {self.idle_timeout_sec}s -> exiting GPU container cleanly")
                        os._exit(0)

        t = threading.Thread(target=_loop, daemon=True, name="lunar-idle-watchdog")
        t.start()

    @modal.method()
    def shutdown_now(self, force: bool = False) -> dict[str, Any]:
        if self.is_busy and not force:
            return {
                "status": "busy",
                "gpu": "L40S",
                "stopped": False,
                "message": "画像生成中のため、完了後に停止してください。",
            }

        def _exit_soon() -> None:
            print("[LunarSDXLWorker] Manual sleep requested -> exiting GPU container immediately")
            os._exit(0)

        threading.Timer(0.35, _exit_soon).start()
        return {
            "status": "sleeping",
            "gpu": "L40S",
            "stopped": True,
            "message": "GPU コンテナを即座に停止しました（課金 ¥0）。",
        }
        CHECKPOINTS_DIR.mkdir(parents=True, exist_ok=True)
        LORAS_DIR.mkdir(parents=True, exist_ok=True)

    def _ensure_checkpoint(self, checkpoint_name: str | None) -> str:
        import torch
        from diffusers import StableDiffusionXLPipeline

        volume.reload()
        available = _list_safetensors(CHECKPOINTS_DIR)
        if not available:
            raise FileNotFoundError(
                "No checkpoint found in Modal Volume (/models/checkpoints). "
                "Upload a .safetensors model with: modal volume put lunar-sd-models <file> /checkpoints/"
            )

        target = checkpoint_name.strip() if checkpoint_name else available[0]
        if target not in available:
            raise FileNotFoundError(f"Checkpoint not found in Volume: {target}")

        if self.pipe is not None and self.loaded_checkpoint == target:
            return target

        if self.pipe is not None:
            del self.pipe
            torch.cuda.empty_cache()

        ckpt_path = CHECKPOINTS_DIR / target
        self.pipe = StableDiffusionXLPipeline.from_single_file(
            str(ckpt_path),
            torch_dtype=torch.float16,
            use_safetensors=True,
        )
        self.pipe.to("cuda")
        self.loaded_checkpoint = target
        self.loaded_loras = []
        return target

    def _apply_sampler(self, sampler_name: str) -> None:
        from diffusers import (
            DDIMScheduler,
            DPMSolverMultistepScheduler,
            EulerAncestralDiscreteScheduler,
            EulerDiscreteScheduler,
        )

        key = (sampler_name or "Euler a").strip().lower()
        cfg = self.pipe.scheduler.config
        if "dpm" in key:
            self.pipe.scheduler = DPMSolverMultistepScheduler.from_config(
                cfg, use_karras_sigmas=("karras" in key)
            )
        elif "ddim" in key:
            self.pipe.scheduler = DDIMScheduler.from_config(cfg)
        elif "euler a" in key or "ancestral" in key:
            self.pipe.scheduler = EulerAncestralDiscreteScheduler.from_config(cfg)
        else:
            self.pipe.scheduler = EulerDiscreteScheduler.from_config(cfg)

    def _sync_loras(self, requested_loras: list[dict[str, Any]]) -> None:
        normalized: list[tuple[str, float]] = []
        for item in requested_loras:
            name = str(item.get("name", "")).strip()
            if not name:
                continue
            weight = float(item.get("weight", 0.8))
            normalized.append((name, max(0.05, min(2.0, weight))))

        if normalized == self.loaded_loras:
            return

        if self.loaded_loras:
            self.pipe.unload_lora_weights()
            self.loaded_loras = []

        if not normalized:
            return

        adapter_names: list[str] = []
        adapter_weights: list[float] = []
        for idx, (name, weight) in enumerate(normalized):
            lora_path = LORAS_DIR / name
            if not lora_path.is_file():
                raise FileNotFoundError(f"LoRA not found in Volume: {name}")
            adapter_name = f"lora_{idx}"
            self.pipe.load_lora_weights(str(LORAS_DIR), weight_name=name, adapter_name=adapter_name)
            adapter_names.append(adapter_name)
            adapter_weights.append(weight)

        self.pipe.set_adapters(adapter_names, adapter_weights=adapter_weights)
        self.loaded_loras = normalized

    @modal.method()
    def health(self) -> dict[str, Any]:
        volume.reload()
        return {
            "status": "ok",
            "gpu": "L40S",
            "checkpoint_count": len(_list_safetensors(CHECKPOINTS_DIR)),
            "lora_count": len(_list_safetensors(LORAS_DIR)),
            "loaded_checkpoint": self.loaded_checkpoint,
            "warm_ttl_sec": self.idle_timeout_sec,
        }

    @modal.method()
    def models(self) -> dict[str, Any]:
        volume.reload()
        return {
            "gpu": "L40S",
            "checkpoints": _list_safetensors(CHECKPOINTS_DIR),
            "loras": _list_safetensors(LORAS_DIR),
        }

    @modal.method()
    def generate(self, payload: dict[str, Any]) -> dict[str, Any]:
        import torch

        raw_idle = payload.get("idle_timeout_sec")
        if raw_idle is not None:
            try:
                self.idle_timeout_sec = max(15, min(180, int(raw_idle)))
            except Exception:
                pass
        self.is_busy = True
        self.last_activity_ts = time.monotonic()
        try:
            return self._generate_inner(payload, torch)
        finally:
            self.is_busy = False
            self.last_activity_ts = time.monotonic()

    def _generate_inner(self, payload: dict[str, Any], torch: Any) -> dict[str, Any]:
        t0 = time.perf_counter()
        was_cold = self.loaded_checkpoint is None
        checkpoint = self._ensure_checkpoint(payload.get("checkpoint"))
        self._apply_sampler(str(payload.get("sampler", "Euler a")))
        self._sync_loras(payload.get("loras") or [])
        t_ready = time.perf_counter()
        model_load_sec = round(t_ready - t0, 3)

        width = max(256, min(2048, int(payload.get("width", 1024))))
        height = max(256, min(2048, int(payload.get("height", 1024))))
        # SDXL requires dimensions divisible by 8
        width = (width // 8) * 8
        height = (height // 8) * 8
        steps = max(1, min(100, int(payload.get("steps", 28))))
        cfg_scale = max(1.0, min(30.0, float(payload.get("cfg_scale", 7.0))))

        # Support multi-prompt parallel batch (`prompts: [...]`) as well as legacy single `prompt` + `batch_count`
        raw_prompts = payload.get("prompts")
        if isinstance(raw_prompts, list) and len(raw_prompts) > 0:
            prompts_list = [str(p or "").strip() for p in raw_prompts][:8]
        else:
            single_prompt = str(payload.get("prompt", "")).strip()
            batch_count = max(1, min(8, int(payload.get("batch_count", 1))))
            prompts_list = [single_prompt] * batch_count

        total_n = len(prompts_list)

        raw_negs = payload.get("negative_prompts")
        fallback_neg = str(payload.get("negative_prompt", "")).strip()
        if isinstance(raw_negs, list) and len(raw_negs) > 0:
            negs_list = [str(raw_negs[i] if i < len(raw_negs) else fallback_neg).strip() for i in range(total_n)]
        else:
            negs_list = [fallback_neg] * total_n

        raw_seeds = payload.get("seeds")
        raw_seed = payload.get("seed")
        base_seed = int(raw_seed) if raw_seed is not None and int(raw_seed) >= 0 else random.randint(1, 2**31 - 1)
        seeds_list: list[int] = []
        for idx in range(total_n):
            chosen = None
            if isinstance(raw_seeds, list) and idx < len(raw_seeds) and raw_seeds[idx] is not None:
                try:
                    val = int(raw_seeds[idx])
                    if val >= 0:
                        chosen = val
                except Exception:
                    chosen = None
            if chosen is None:
                chosen = base_seed + idx
            seeds_list.append(chosen)

        # Run true VRAM-48GB parallel inference in chunks of up to 4 images per GPU forward pass
        images_out: list[dict[str, Any]] = []
        t_inf0 = time.perf_counter()
        max_parallel_chunk = 4
        for start in range(0, total_n, max_parallel_chunk):
            end = min(total_n, start + max_parallel_chunk)
            chunk_prompts = prompts_list[start:end]
            chunk_negs = negs_list[start:end]
            chunk_seeds = seeds_list[start:end]
            generators = [torch.Generator(device="cuda").manual_seed(s) for s in chunk_seeds]
            has_any_neg = any(bool(n) for n in chunk_negs)
            out = self.pipe(
                prompt=chunk_prompts,
                negative_prompt=chunk_negs if has_any_neg else None,
                width=width,
                height=height,
                num_inference_steps=steps,
                guidance_scale=cfg_scale,
                generator=generators,
            )
            for offset, img in enumerate(out.images):
                cur_idx = start + offset
                cur_seed = chunk_seeds[offset]
                buf = io.BytesIO()
                img.save(buf, format="PNG")
                b64 = base64.b64encode(buf.getvalue()).decode("ascii")
                images_out.append(
                    {
                        "base64": b64,
                        "seed": cur_seed,
                        "filename": f"modal_{cur_seed}_{cur_idx}.png",
                    }
                )

        t_inf1 = time.perf_counter()
        inference_sec = round(t_inf1 - t_inf0, 3)
        elapsed = round(t_inf1 - t0, 3)
        return {
            "gpu": "L40S",
            "checkpoint": checkpoint,
            "elapsed_sec": elapsed,
            "model_load_sec": model_load_sec,
            "inference_sec": inference_sec,
            "was_cold_start": was_cold,
            "batch_size": total_n,
            "warm_ttl_sec": self.idle_timeout_sec,
            "seed": seeds_list[0] if seeds_list else base_seed,
            "images": images_out,
        }


@app.function(secrets=[modal.Secret.from_name("lunar-sd-secret")])
@modal.asgi_app()
def web():
    from fastapi import FastAPI, Header, HTTPException, Request

    api = FastAPI(title="LunarTerminal Modal SDXL Worker")
    worker = LunarSDXLWorker()

    def _verify_auth(authorization: str | None) -> None:
        expected = os.environ.get("MODAL_SD_API_TOKEN", "").strip()
        if not expected:
            return
        if not authorization or authorization.strip() != f"Bearer {expected}":
            raise HTTPException(status_code=401, detail="Invalid or missing Bearer token")

    @api.get("/health")
    def health(authorization: str | None = Header(default=None)):
        _verify_auth(authorization)
        return worker.health.remote()

    @api.get("/models")
    def models(authorization: str | None = Header(default=None)):
        _verify_auth(authorization)
        return worker.models.remote()

    @api.post("/generate")
    async def generate(request: Request, authorization: str | None = Header(default=None)):
        _verify_auth(authorization)
        payload = await request.json()
        try:
            return worker.generate.remote(payload)
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @api.post("/sleep")
    async def sleep_now(request: Request, authorization: str | None = Header(default=None)):
        _verify_auth(authorization)
        force = False
        try:
            body = await request.json()
            if isinstance(body, dict):
                force = bool(body.get("force", False))
        except Exception:
            pass

        # Never wake a sleeping GPU container just to stop it
        try:
            stats = worker.generate.get_current_stats()
            if getattr(stats, "num_total_runners", 1) == 0:
                return {
                    "status": "already_asleep",
                    "gpu": "L40S",
                    "stopped": True,
                    "message": "GPU はすでに停止中（課金 ¥0）です。",
                }
        except Exception:
            pass

        try:
            return worker.shutdown_now.remote(force=force)
        except Exception as exc:
            # If the container exited while responding, treat as stopped cleanly
            msg = str(exc)
            if "terminated" in msg.lower() or "exit" in msg.lower():
                return {
                    "status": "sleeping",
                    "gpu": "L40S",
                    "stopped": True,
                    "message": "GPU コンテナを停止しました。",
                }
            raise HTTPException(status_code=500, detail=msg) from exc

    return api
