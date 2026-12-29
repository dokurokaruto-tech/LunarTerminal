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
    scaledown_window=120,
    timeout=300,
)
class LunarSDXLWorker:
    @modal.enter()
    def setup(self) -> None:
        self.pipe = None
        self.loaded_checkpoint: str | None = None
        self.loaded_loras: list[tuple[str, float]] = []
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

        t0 = time.perf_counter()
        checkpoint = self._ensure_checkpoint(payload.get("checkpoint"))
        self._apply_sampler(str(payload.get("sampler", "Euler a")))
        self._sync_loras(payload.get("loras") or [])

        prompt = str(payload.get("prompt", "")).strip()
        negative_prompt = str(payload.get("negative_prompt", "")).strip()
        width = max(256, min(2048, int(payload.get("width", 1024))))
        height = max(256, min(2048, int(payload.get("height", 1024))))
        # SDXL requires dimensions divisible by 8
        width = (width // 8) * 8
        height = (height // 8) * 8
        steps = max(1, min(100, int(payload.get("steps", 28))))
        cfg_scale = max(1.0, min(30.0, float(payload.get("cfg_scale", 7.0))))
        batch_count = max(1, min(8, int(payload.get("batch_count", 1))))

        raw_seed = payload.get("seed")
        base_seed = int(raw_seed) if raw_seed is not None and int(raw_seed) >= 0 else random.randint(1, 2**31 - 1)

        images_out: list[dict[str, Any]] = []
        for idx in range(batch_count):
            cur_seed = base_seed + idx
            generator = torch.Generator(device="cuda").manual_seed(cur_seed)
            out = self.pipe(
                prompt=prompt,
                negative_prompt=negative_prompt or None,
                width=width,
                height=height,
                num_inference_steps=steps,
                guidance_scale=cfg_scale,
                generator=generator,
            )
            img = out.images[0]
            buf = io.BytesIO()
            img.save(buf, format="PNG")
            b64 = base64.b64encode(buf.getvalue()).decode("ascii")
            images_out.append(
                {
                    "base64": b64,
                    "seed": cur_seed,
                    "filename": f"modal_{cur_seed}_{idx}.png",
                }
            )

        elapsed = round(time.perf_counter() - t0, 3)
        return {
            "gpu": "L40S",
            "checkpoint": checkpoint,
            "elapsed_sec": elapsed,
            "seed": base_seed,
            "images": images_out,
        }


@app.function()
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

    return api
