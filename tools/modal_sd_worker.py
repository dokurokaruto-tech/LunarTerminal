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
    GET  /health   -> CPU-only check (never wakes L40S GPU) + GPU warm status + model/LoRA counts
    GET  /models   -> CPU-only listing of /models/checkpoints and /models/loras (never wakes L40S GPU)
    POST /generate -> Generates PNG(s) on L40S (bfloat16, Compel long-prompt/weighting,
                      explicit LoRA stack + automatic inline `<lora:name:weight>` extraction & grouping)
    POST /sleep    -> Immediately shuts down a warm GPU container without waking a sleeping one
"""


import base64
import io
import os
import random
import re
import shutil
import threading
import time
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

import modal

APP_NAME = "lunar-sd-worker"
VOLUME_NAME = "lunar-sd-models"
MODELS_ROOT = Path("/models")
CHECKPOINTS_DIR = MODELS_ROOT / "checkpoints"
LORAS_DIR = MODELS_ROOT / "loras"
LORA_LOCAL_CACHE_DIR = Path("/tmp/lunar_lora_cache")

INLINE_LORA_RE = re.compile(
    r"<\s*(?:lora|lyco)\s*:([^:>]+?)(?::([^:>]+?))?(?::[^>]*)?\s*>",
    re.IGNORECASE,
)
# WebUI weighted emphasis `(phrase:1.25)` -> Compel `(phrase)1.25`
WEBUI_WEIGHT_RE = re.compile(r"\(([^()]+?):([0-9]+(?:\.[0-9]+)?)\)")
# WebUI bracket de-emphasis `[phrase]` -> Compel `(phrase)0.9`
WEBUI_BRACKET_RE = re.compile(r"\[([^\[\]]+?)\]")

image = (
    modal.Image.debian_slim(python_version="3.11")
    .pip_install(
        "fastapi[standard]>=0.115.0",
        "pydantic>=2.7.0",
        "torch>=2.7.0",
        "diffusers>=0.31.0",
        "transformers>=4.44.0",
        "accelerate>=0.34.0",
        "safetensors>=0.4.5",
        "peft>=0.13.0",
        "Pillow>=10.4.0",
    )
)

ALL_GPU_TIERS: tuple[str, ...] = (
    "T4",
    "L4",
    "A10G",
    "L40S",
    "A100-40GB",
    "A100-80GB",
    "RTX-PRO-6000",
    "H100",
    "H200",
    "B200",
    "B300",
)

volume = modal.Volume.from_name(VOLUME_NAME, create_if_missing=True)
call_tracker = modal.Dict.from_name("lunar-sd-calls", create_if_missing=True)
app = modal.App(APP_NAME, image=image)


def _list_safetensors(directory: Path) -> list[str]:
    if not directory.exists():
        return []
    return sorted(
        p.name
        for p in directory.iterdir()
        if p.is_file() and p.suffix.lower() in {".safetensors", ".ckpt"}
    )


def _normalize_lora_key(text: str) -> str:
    return re.sub(r"[\s_\-]+", "", text.strip().lower())


def _build_lora_lookup(
    available_loras: list[str],
) -> tuple[dict[str, str], dict[str, str], dict[str, str]]:
    exact_lower: dict[str, str] = {}
    stem_lower: dict[str, str] = {}
    fuzzy: dict[str, str] = {}
    for fname in available_loras:
        lower = fname.lower()
        stem = Path(fname).stem.lower()
        exact_lower[lower] = fname
        stem_lower.setdefault(stem, fname)
        fuzzy.setdefault(_normalize_lora_key(stem), fname)
    return exact_lower, stem_lower, fuzzy


def _resolve_lora_filename(
    raw_name: str,
    available_loras: list[str],
    lookup: tuple[dict[str, str], dict[str, str], dict[str, str]] | None = None,
) -> str | None:
    cleaned = raw_name.strip().replace("\\", "/")
    if not cleaned:
        return None
    if cleaned in available_loras:
        return cleaned

    basename = cleaned.rsplit("/", 1)[-1].strip()
    if basename in available_loras:
        return basename

    exact_lower, stem_lower, fuzzy = (
        lookup if lookup is not None else _build_lora_lookup(available_loras)
    )
    low = basename.lower()
    if low in exact_lower:
        return exact_lower[low]

    stem = (
        Path(basename).stem.lower()
        if Path(basename).suffix.lower() in {".safetensors", ".ckpt"}
        else low
    )
    if stem in stem_lower:
        return stem_lower[stem]

    norm = _normalize_lora_key(stem)
    if norm in fuzzy:
        return fuzzy[norm]
    return None


def _extract_inline_loras(prompt: str) -> tuple[str, list[tuple[str, float]]]:
    """
    Parse WebUI/Forge style `<lora:name:weight>` (and `<lyco:name:weight>`) tags from a prompt.
    Returns `(cleaned_prompt, [(raw_name, clamped_weight), ...])`.
    """
    if not prompt or "<" not in prompt:
        return prompt.strip(), []

    found: list[tuple[str, float]] = []

    def _collect(match: re.Match[str]) -> str:
        raw_name = (match.group(1) or "").strip()
        raw_weight = (match.group(2) or "").strip()
        if raw_name:
            weight = 1.0
            if raw_weight:
                try:
                    weight = float(raw_weight)
                except ValueError:
                    weight = 1.0
            weight = max(0.05, min(2.0, round(weight, 4)))
            found.append((raw_name, weight))
        return " "

    cleaned = INLINE_LORA_RE.sub(_collect, prompt)
    cleaned = re.sub(r"\s*,\s*(?:,\s*)+", ", ", cleaned)
    cleaned = re.sub(r"\s{2,}", " ", cleaned)
    cleaned = cleaned.strip(" ,\t\r\n")
    return cleaned, found


def _convert_webui_weights_to_compel(prompt: str) -> str:
    """
    Convert common A1111/Forge weighting syntax to Compel syntax:
      `(phrase:1.25)` -> `(phrase)1.25`
      `[phrase]`      -> `(phrase)0.9`
    Preserves escaped `\\(` / `\\)`.
    """
    if not prompt:
        return ""
    out = prompt
    # Convert [phrase] -> (phrase)0.9
    out = WEBUI_BRACKET_RE.sub(lambda m: f"({m.group(1).strip()})0.9", out)
    # Iteratively convert (phrase:weight) from innermost outward
    for _ in range(4):
        updated = WEBUI_WEIGHT_RE.sub(
            lambda m: f"({m.group(1).strip()}){max(0.1, min(2.0, float(m.group(2)))):.3g}",
            out,
        )
        if updated == out:
            break
        out = updated
    return out


def _merge_lora_specs(
    base_stack: list[tuple[str, float]],
    inline_resolved: list[tuple[str, float]],
) -> tuple[tuple[str, float], ...]:
    merged: OrderedDict[str, float] = OrderedDict()
    for name, weight in base_stack:
        merged[name] = weight
    for name, weight in inline_resolved:
        merged[name] = weight
    return tuple((k, round(v, 4)) for k, v in merged.items())


_RE_ATTENTION = re.compile(
    r"""\\\(|\\\)|\\\[|\\\]|\\\\|\\|\(|\[|:([+-]?[.\d]+)\)|\)|\]|[^\\()\[\]:]+|:""",
    re.X,
)


def _parse_webui_prompt_attention(text: str) -> list[tuple[str, float]]:
    """Exact A1111 / SD WebUI Forge prompt attention parser: (word:1.25), ((word)), [word], \(, BREAK."""
    res: list[list[Any]] = []
    round_brackets: list[int] = []
    square_brackets: list[int] = []
    round_bracket_multiplier = 1.1
    square_bracket_multiplier = 1.0 / 1.1

    def multiply_range(start_position: int, multiplier: float) -> None:
        for p in range(start_position, len(res)):
            res[p][1] *= multiplier

    for m in _RE_ATTENTION.finditer(text or ""):
        token = m.group(0)
        weight = m.group(1)
        if token.startswith("\\"):
            res.append([token[1:], 1.0])
        elif token == "(":
            round_brackets.append(len(res))
        elif token == "[":
            square_brackets.append(len(res))
        elif weight is not None and round_brackets:
            try:
                w = float(weight)
            except ValueError:
                w = 1.0
            multiply_range(round_brackets.pop(), w)
        elif token == ")" and round_brackets:
            multiply_range(round_brackets.pop(), round_bracket_multiplier)
        elif token == "]" and square_brackets:
            multiply_range(square_brackets.pop(), square_bracket_multiplier)
        else:
            res.append([token, 1.0])

    for pos in round_brackets:
        multiply_range(pos, round_bracket_multiplier)
    for pos in square_brackets:
        multiply_range(pos, square_bracket_multiplier)

    if not res:
        return [("", 1.0)]

    merged: list[tuple[str, float]] = []
    for seg, w in res:
        if merged and abs(merged[-1][1] - w) < 1e-6:
            merged[-1] = (merged[-1][0] + seg, w)
        else:
            merged.append((seg, w))
    return merged


def _tokenize_webui_chunks(
    tokenizer: Any,
    prompt: str,
    pad_with_eos: bool,
) -> tuple[list[list[int]], list[list[float]], int]:
    """Tokenize arbitrarily long WebUI prompt into 77-token chunks (BOS + 75 tokens + EOS) with BREAK support."""
    bos_id = tokenizer.bos_token_id
    eos_id = tokenizer.eos_token_id
    pad_id = eos_id if pad_with_eos else (tokenizer.pad_token_id if tokenizer.pad_token_id is not None else 0)
    chunk_body = 75

    # Split on explicit BREAK keyword (standalone word)
    break_parts = re.split(r"\bBREAK\b", prompt or "")
    all_token_chunks: list[list[int]] = []
    all_weight_chunks: list[list[float]] = []
    total_tokens = 0

    for part in break_parts:
        parsed = _parse_webui_prompt_attention(part.strip())
        part_ids: list[int] = []
        part_ws: list[float] = []
        for seg_text, weight in parsed:
            if not seg_text:
                continue
            toks = tokenizer(seg_text, add_special_tokens=False).input_ids
            if not toks:
                continue
            part_ids.extend(toks)
            part_ws.extend([weight] * len(toks))
        total_tokens += len(part_ids)
        if not part_ids:
            if not all_token_chunks:
                all_token_chunks.append([bos_id] + [eos_id] + [pad_id] * (chunk_body))
                all_weight_chunks.append([1.0] * (chunk_body + 2))
            continue
        for start in range(0, len(part_ids), chunk_body):
            sub_ids = part_ids[start : start + chunk_body]
            sub_ws = part_ws[start : start + chunk_body]
            rem = chunk_body - len(sub_ids)
            ids_77 = [bos_id] + sub_ids + [eos_id] + [pad_id] * rem
            ws_77 = [1.0] + sub_ws + [1.0] + [1.0] * rem
            all_token_chunks.append(ids_77)
            all_weight_chunks.append(ws_77)

    if not all_token_chunks:
        all_token_chunks.append([bos_id, eos_id] + [pad_id] * chunk_body)
        all_weight_chunks.append([1.0] * (chunk_body + 2))
    return all_token_chunks, all_weight_chunks, total_tokens


@app.cls(
    gpu="L40S",
    volumes={str(MODELS_ROOT): volume},
    scaledown_window=180,
    timeout=420,
    max_containers=1,
)
class LunarSDXLWorkerV2:
    GPU_LABEL: str = "L40S"
    GPU_HOURLY_USD: float = 1.95
    MAX_PARALLEL_CHUNK: int = 4
    @modal.enter()
    def setup(self) -> None:
        CHECKPOINTS_DIR.mkdir(parents=True, exist_ok=True)
        LORAS_DIR.mkdir(parents=True, exist_ok=True)
        self.pipe = None
        self.compel = None
        self.loaded_checkpoint: str | None = None
        self.loaded_loras: tuple[tuple[str, float], ...] = ()
        self.loaded_adapter_map: OrderedDict[str, str] = OrderedDict()
        self._adapter_seq: int = 0
        self.loras_fused: bool = False
        self.idle_timeout_sec: int = 60
        self.last_activity_ts: float = time.monotonic()
        self.is_busy: bool = False
        self._detect_gpu_profile()
        self._start_idle_watchdog()

    def _detect_gpu_profile(self) -> None:
        self.use_fp16 = False
        try:
            import torch
            if torch.cuda.is_available():
                name = str(torch.cuda.get_device_name(0) or "").upper()
                vram_gb = 0.0
                try:
                    vram_gb = torch.cuda.get_device_properties(0).total_memory / (1024.0 ** 3)
                except Exception:
                    pass
                if "B300" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "B300", 8.99, 16
                elif "B200" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "B200", 7.49, 16
                elif "H200" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "H200", 4.99, 16
                elif "H100" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "H100", 4.29, 8
                elif "PRO 6000" in name or "RTX PRO 6000" in name or "6000" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "RTX-PRO-6000", 3.39, 8
                elif "A100" in name:
                    if vram_gb >= 60.0 or "80GB" in name:
                        self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "A100-80GB", 2.69, 8
                    else:
                        self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "A100-40GB", 2.19, 4
                elif "L40" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "L40S", 1.99, 4
                elif "A10" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "A10G", 0.99, 2
                elif "L4" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "L4", 0.74, 2
                elif "T4" in name:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = "T4", 0.54, 1
                    self.use_fp16 = True
                else:
                    self.GPU_LABEL, self.GPU_HOURLY_USD, self.MAX_PARALLEL_CHUNK = name[:16] or "GPU", 1.99, 2
                print(
                    f"[LunarSDXLWorker] Detected GPU={name} ({vram_gb:.1f}GB) -> label={self.GPU_LABEL}, "
                    f"rate=${self.GPU_HOURLY_USD}/h, max_parallel={self.MAX_PARALLEL_CHUNK}, fp16={self.use_fp16}"
                )
        except Exception as exc:
            print(f"[LunarSDXLWorker] GPU detection skipped: {exc}")

    def _start_idle_watchdog(self) -> None:
        def _loop() -> None:
            while True:
                time.sleep(1.0)
                if not self.is_busy:
                    idle_for = time.monotonic() - self.last_activity_ts
                    configured = max(0, min(180, int(self.idle_timeout_sec)))
                    threshold = 2.5 if configured <= 0 else float(configured)
                    if idle_for >= threshold:
                        print(
                            f"[LunarSDXLWorker] Idle {idle_for:.1f}s >= {threshold:.1f}s "
                            f"(configured={configured}s) -> exiting GPU container cleanly"
                        )
                        os._exit(0)

        t = threading.Thread(target=_loop, daemon=True, name="lunar-idle-watchdog")
        t.start()

    @modal.method()
    def shutdown_now(self, force: bool = False) -> dict[str, Any]:
        if self.is_busy and not force:
            return {
                "status": "busy",
                "gpu": self.GPU_LABEL,
                "stopped": False,
                "message": f"{self.GPU_LABEL} は画像生成中のため、完了後に停止してください。",
            }

        def _exit_soon() -> None:
            print(f"[LunarSDXLWorker:{self.GPU_LABEL}] Manual sleep requested -> exiting GPU container immediately")
            os._exit(0)

        threading.Timer(0.35, _exit_soon).start()
        return {
            "status": "sleeping",
            "gpu": self.GPU_LABEL,
            "stopped": True,
            "message": f"{self.GPU_LABEL} コンテナを即座に停止しました（課金 ¥0）。",
        }

    def _ensure_checkpoint(self, checkpoint_name: str | None) -> str:
        import torch
        from diffusers import StableDiffusionXLPipeline

        requested = checkpoint_name.strip() if checkpoint_name else ""
        if self.pipe is not None and self.loaded_checkpoint:
            if not requested or requested == self.loaded_checkpoint:
                return self.loaded_checkpoint

        volume.reload()
        available = _list_safetensors(CHECKPOINTS_DIR)
        if not available:
            raise FileNotFoundError(
                "No checkpoint found in Modal Volume (/models/checkpoints). "
                "Upload a .safetensors model with: modal volume put lunar-sd-models <file> /checkpoints/"
            )

        target = requested if requested else available[0]
        if target not in available:
            raise FileNotFoundError(f"Checkpoint not found in Volume: {target}")

        if self.pipe is not None and self.loaded_checkpoint == target:
            return target

        if self.pipe is not None:
            del self.pipe
            self.compel = None
            torch.cuda.empty_cache()

        ckpt_path = CHECKPOINTS_DIR / target
        # Turing (T4) lacks native BF16 -> use FP16 + FP32 VAE; all Ampere/Ada/Hopper/Blackwell use BF16
        pipe_dtype = torch.float16 if getattr(self, "use_fp16", False) else torch.bfloat16
        self.pipe = StableDiffusionXLPipeline.from_single_file(
            str(ckpt_path),
            torch_dtype=pipe_dtype,
            use_safetensors=True,
        )
        torch.backends.cuda.matmul.allow_tf32 = True
        torch.backends.cudnn.allow_tf32 = True
        torch.backends.cudnn.benchmark = True
        self.pipe.to("cuda", dtype=pipe_dtype)
        if pipe_dtype == torch.float16:
            try:
                self.pipe.vae.to(dtype=torch.float32)
            except Exception:
                pass
        try:
            # Optimize Conv2d layout for Full HD (1080x1920) Tensor Core throughput
            self.pipe.unet.to(memory_format=torch.channels_last)
            self.pipe.vae.to(memory_format=torch.channels_last)
        except Exception as exc:
            print(f"[LunarSDXLWorker] channels_last skipped: {exc}")
        try:
            self.pipe.enable_vae_slicing()
        except Exception:
            pass
        self.loaded_checkpoint = target
        self.loaded_loras = ()
        self.loaded_adapter_map.clear()
        self.loras_fused = False
        self.compel = None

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

    def _get_lora_lock(self, name: str) -> threading.Lock:
        guard = getattr(self, "_lora_locks_guard", None)
        if guard is None:
            guard = threading.Lock()
            self._lora_locks_guard = guard
            self._lora_copy_locks: dict[str, threading.Lock] = {}
        with guard:
            lock = self._lora_copy_locks.get(name)
            if lock is None:
                lock = threading.Lock()
                self._lora_copy_locks[name] = lock
            return lock

    def _get_local_lora_source(self, name: str) -> tuple[str, str, float, bool]:
        """Thread-safe copy of LoRA .safetensors from Network Volume to local container NVMe."""
        vol_path = LORAS_DIR / name
        if not vol_path.is_file():
            raise FileNotFoundError(f"LoRA not found in Volume: {name}")
        lock = self._get_lora_lock(name)
        t_wait = time.perf_counter()
        with lock:
            try:
                local_path = LORA_LOCAL_CACHE_DIR / name
                if not local_path.is_file() or local_path.stat().st_size != vol_path.stat().st_size:
                    local_path.parent.mkdir(parents=True, exist_ok=True)
                    tmp_path = local_path.with_suffix(f"{local_path.suffix}.{threading.get_ident()}.tmp")
                    shutil.copyfile(vol_path, tmp_path)
                    tmp_path.replace(local_path)
                    return str(LORA_LOCAL_CACHE_DIR), name, time.perf_counter() - t_wait, False
                return str(LORA_LOCAL_CACHE_DIR), name, time.perf_counter() - t_wait, True
            except Exception as exc:
                print(f"[LunarSDXLWorker] Local LoRA cache skipped for {name}: {exc}")
                return str(LORAS_DIR), name, 0.0, False

    def _prefetch_lora_silent(self, name: str) -> None:
        try:
            self._get_local_lora_source(name)
        except Exception:
            pass

    def _set_adapters_safely(
        self,
        adapter_names: list[str],
        adapter_weights: list[float],
    ) -> bool:
        """Activate adapters across UNet/TextEncoders even if a LoRA only targets a subset of components."""
        if not adapter_names:
            return False
        try:
            present_by_comp = self.pipe.get_list_adapters() or {}
        except Exception:
            present_by_comp = {}

        any_present: set[str] = set()
        for comp_list in present_by_comp.values():
            if comp_list:
                any_present.update(comp_list)

        if any_present:
            valid_pairs = [
                (n, w) for n, w in zip(adapter_names, adapter_weights) if n in any_present
            ]
            skipped = [n for n in adapter_names if n not in any_present]
            if skipped:
                print(f"[LunarSDXLWorker] Skipping LoRA adapter(s) with 0 loaded layers: {skipped}")
            if not valid_pairs:
                return False
            valid_names = [n for n, _ in valid_pairs]
            valid_weights = [w for _, w in valid_pairs]
        else:
            valid_names = list(adapter_names)
            valid_weights = list(adapter_weights)

        # Fast path when all requested adapters exist in every component that has adapters
        all_uniform = bool(present_by_comp) and all(
            set(valid_names).issubset(set(comp_list))
            for comp_list in present_by_comp.values()
            if comp_list
        )
        if all_uniform or not present_by_comp:
            try:
                self.pipe.set_adapters(valid_names, adapter_weights=valid_weights)
                return True
            except Exception as exc:
                print(f"[LunarSDXLWorker] Unified set_adapters failed, falling back to per-component: {exc}")

        # Per-component activation (handles UNet-only / TextEncoder-only / partial LoRAs safely)
        try:
            from diffusers.utils.peft_utils import set_weights_and_activate_adapters
        except Exception:
            set_weights_and_activate_adapters = None

        activated_any = False
        for comp_name in ("unet", "text_encoder", "text_encoder_2"):
            comp = getattr(self.pipe, comp_name, None)
            if comp is None:
                continue
            comp_present = set(present_by_comp.get(comp_name, []) or [])
            if not comp_present:
                continue
            c_pairs = [(n, w) for n, w in zip(valid_names, valid_weights) if n in comp_present]
            if not c_pairs:
                try:
                    if hasattr(comp, "disable_adapters"):
                        comp.disable_adapters()
                except Exception:
                    pass
                continue
            c_names = [n for n, _ in c_pairs]
            c_weights = [w for _, w in c_pairs]
            try:
                if set_weights_and_activate_adapters is not None:
                    set_weights_and_activate_adapters(comp, c_names, c_weights)
                elif hasattr(comp, "set_adapters"):
                    comp.set_adapters(c_names)
                if hasattr(comp, "enable_adapters"):
                    comp.enable_adapters()
                activated_any = True
            except Exception as comp_exc:
                print(f"[LunarSDXLWorker] Per-component adapter set skipped on {comp_name}: {comp_exc}")
        return activated_any

    def _sync_loras_tuple(self, normalized: tuple[tuple[str, float], ...]) -> dict[str, Any]:
        stats: dict[str, Any] = {
            "switched": False,
            "cache_copy_sec": 0.0,
            "cache_hits": 0,
            "cache_misses": 0,
            "load_sec": 0.0,
            "fuse_sec": 0.0,
            "fused": bool(self.loras_fused),
        }
        if normalized == self.loaded_loras:
            return stats

        stats["switched"] = True
        # Keep PEFT ModuleDict minimal (shared style LoRA + active char LoRA only).
        # Holding 12+ dead adapters in PEFT causes load_lora_weights/set_adapters to slow down ~3x.
        max_cached_adapters = max(2, len({name for name, _ in normalized}))
        t_unfuse = time.perf_counter()
        if self.loras_fused:
            try:
                self.pipe.unfuse_lora()
            except Exception as exc:
                print(f"[LunarSDXLWorker] unfuse_lora warning: {exc}")
            self.loras_fused = False
        stats["load_sec"] += time.perf_counter() - t_unfuse

        if not normalized:
            try:
                if self.loaded_adapter_map:
                    self.pipe.disable_lora()
            except Exception:
                self.pipe.unload_lora_weights()
                self.loaded_adapter_map.clear()
            self.loaded_loras = ()
            stats["fused"] = False
            return stats

        try:
            needed_names = {name for name, _ in normalized}
            adapter_names: list[str] = []
            adapter_weights: list[float] = []

            for name, weight in normalized:
                if name in self.loaded_adapter_map:
                    # Adapter already in GPU/RAM memory -> 0.00s load!
                    self.loaded_adapter_map.move_to_end(name)
                    adapter_name = self.loaded_adapter_map[name]
                    stats["cache_hits"] += 1
                else:
                    # Evict LRU unused adapter(s) if cache is full
                    while len(self.loaded_adapter_map) >= max_cached_adapters:
                        evict_key = next(
                            (k for k in self.loaded_adapter_map.keys() if k not in needed_names),
                            None,
                        )
                        if evict_key is None:
                            break
                        evict_adapter = self.loaded_adapter_map.pop(evict_key)
                        try:
                            self.pipe.delete_adapters([evict_adapter])
                        except Exception:
                            pass

                    lora_dir, weight_name, copy_sec, _disk_hit = self._get_local_lora_source(name)
                    stats["cache_copy_sec"] += copy_sec
                    stats["cache_misses"] += 1
                    self._adapter_seq += 1
                    adapter_name = f"lora_{self._adapter_seq}"
                    t_ld = time.perf_counter()
                    try:
                        self.pipe.load_lora_weights(lora_dir, weight_name=weight_name, adapter_name=adapter_name)
                    except Exception as ld_exc:
                        print(f"[LunarSDXLWorker] Skipping incompatible LoRA {name}: {ld_exc}")
                        stats["load_sec"] += time.perf_counter() - t_ld
                        continue
                    stats["load_sec"] += time.perf_counter() - t_ld
                    self.loaded_adapter_map[name] = adapter_name

                adapter_names.append(adapter_name)
                adapter_weights.append(weight)

            t_set = time.perf_counter()
            try:
                self.pipe.enable_lora()
            except Exception:
                pass
            self._set_adapters_safely(adapter_names, adapter_weights)
            stats["load_sec"] += time.perf_counter() - t_set

            t_fuse = time.perf_counter()
            try:
                self.pipe.fuse_lora(lora_scale=1.0)
                self.loras_fused = True
            except Exception as exc:
                print(f"[LunarSDXLWorker] fuse_lora skipped (continuing unfused): {exc}")
                self.loras_fused = False
            stats["fuse_sec"] = time.perf_counter() - t_fuse
            stats["fused"] = bool(self.loras_fused)
            self.loaded_loras = normalized
            return stats
        except Exception as diff_exc:
            print(f"[LunarSDXLWorker] Differential LoRA switch failed, falling back to clean reload: {diff_exc}")
            try:
                if self.loras_fused:
                    self.pipe.unfuse_lora()
            except Exception:
                pass
            self.loras_fused = False
            self.pipe.unload_lora_weights()
            self.loaded_adapter_map.clear()
            self.loaded_loras = ()

            adapter_names = []
            adapter_weights = []
            for name, weight in normalized:
                lora_dir, weight_name, copy_sec, _ = self._get_local_lora_source(name)
                stats["cache_copy_sec"] += copy_sec
                self._adapter_seq += 1
                adapter_name = f"lora_{self._adapter_seq}"
                t_ld = time.perf_counter()
                try:
                    self.pipe.load_lora_weights(lora_dir, weight_name=weight_name, adapter_name=adapter_name)
                except Exception as ld_exc:
                    print(f"[LunarSDXLWorker] Skipping incompatible LoRA {name} (clean reload): {ld_exc}")
                    stats["load_sec"] += time.perf_counter() - t_ld
                    continue
                stats["load_sec"] += time.perf_counter() - t_ld
                self.loaded_adapter_map[name] = adapter_name
                adapter_names.append(adapter_name)
                adapter_weights.append(weight)

            t_set = time.perf_counter()
            self._set_adapters_safely(adapter_names, adapter_weights)
            stats["load_sec"] += time.perf_counter() - t_set
            t_fuse = time.perf_counter()
            try:
                self.pipe.fuse_lora(lora_scale=1.0)
                self.loras_fused = True
            except Exception:
                self.loras_fused = False
            stats["fuse_sec"] = time.perf_counter() - t_fuse
            stats["fused"] = bool(self.loras_fused)
            self.loaded_loras = normalized
            return stats

    def _encode_sdxl_long_weighted(
        self,
        prompts: list[str],
        neg_prompts: list[str],
    ) -> tuple[Any, Any, Any, Any, int]:
        """Encode unlimited-length WebUI-weighted SDXL prompts (CLIP-L + OpenCLIP-G, penultimate hidden state)."""
        import torch

        device = self.pipe._execution_device
        dtype = self.pipe.text_encoder.dtype

        def _encode_single_encoder(
            tokenizer: Any,
            text_encoder: Any,
            texts: list[str],
            pad_with_eos: bool,
            target_chunks: int,
            want_pooled: bool,
        ) -> tuple[Any, Any | None, int]:
            bos_id = tokenizer.bos_token_id
            eos_id = tokenizer.eos_token_id
            pad_id = eos_id if pad_with_eos else (tokenizer.pad_token_id if tokenizer.pad_token_id is not None else 0)
            empty_ids = [bos_id, eos_id] + [pad_id] * 75
            empty_ws = [1.0] * 77

            batch_chunks: list[list[list[int]]] = []
            batch_ws: list[list[list[float]]] = []
            max_toks = 0
            for t in texts:
                c_ids, c_ws, n_toks = _tokenize_webui_chunks(tokenizer, t, pad_with_eos=pad_with_eos)
                max_toks = max(max_toks, n_toks)
                while len(c_ids) < target_chunks:
                    c_ids.append(empty_ids)
                    c_ws.append(empty_ws)
                batch_chunks.append(c_ids)
                batch_ws.append(c_ws)

            chunk_embeds: list[Any] = []
            pooled_out = None
            with torch.no_grad():
                for c_idx in range(target_chunks):
                    ids_tensor = torch.tensor(
                        [batch_chunks[b][c_idx] for b in range(len(texts))],
                        dtype=torch.long,
                        device=device,
                    )
                    w_tensor = torch.tensor(
                        [batch_ws[b][c_idx] for b in range(len(texts))],
                        dtype=torch.float32,
                        device=device,
                    ).unsqueeze(-1)

                    enc_out = text_encoder(ids_tensor, output_hidden_states=True)
                    if want_pooled and c_idx == 0:
                        pooled_out = enc_out[0].to(dtype=dtype)
                    hidden = enc_out.hidden_states[-2].to(dtype=torch.float32)

                    # Mean-preserving Forge/A1111 weighting (sign-safe: CLIP means are often negative!)
                    orig_mean = hidden.mean(dim=(-2, -1), keepdim=True)
                    weighted = hidden * w_tensor
                    new_mean = weighted.mean(dim=(-2, -1), keepdim=True)
                    valid_denom = new_mean.abs() > 1e-5
                    safe_denom = torch.where(valid_denom, new_mean, torch.ones_like(new_mean))
                    ratio = torch.where(valid_denom, orig_mean / safe_denom, torch.ones_like(orig_mean))
                    weighted = weighted * ratio.clamp(0.5, 2.0)
                    chunk_embeds.append(weighted.to(dtype=dtype))

            return torch.cat(chunk_embeds, dim=1), pooled_out, max_toks

        # Determine unified chunk count across both encoders and both pos/neg
        max_chunks = 1
        for text_list in (prompts, neg_prompts):
            for t in text_list:
                c1, _, _ = _tokenize_webui_chunks(self.pipe.tokenizer, t, pad_with_eos=True)
                c2, _, _ = _tokenize_webui_chunks(self.pipe.tokenizer_2, t, pad_with_eos=False)
                max_chunks = max(max_chunks, len(c1), len(c2))

        pos_1, _, max_toks_1 = _encode_single_encoder(
            self.pipe.tokenizer, self.pipe.text_encoder, prompts, True, max_chunks, False
        )
        pos_2, pos_pooled, max_toks_2 = _encode_single_encoder(
            self.pipe.tokenizer_2, self.pipe.text_encoder_2, prompts, False, max_chunks, True
        )
        neg_1, _, _ = _encode_single_encoder(
            self.pipe.tokenizer, self.pipe.text_encoder, neg_prompts, True, max_chunks, False
        )
        neg_2, neg_pooled, _ = _encode_single_encoder(
            self.pipe.tokenizer_2, self.pipe.text_encoder_2, neg_prompts, False, max_chunks, True
        )

        pos_embeds = torch.cat([pos_1, pos_2], dim=-1)
        neg_embeds = torch.cat([neg_1, neg_2], dim=-1)
        return pos_embeds, pos_pooled, neg_embeds, neg_pooled, max(max_toks_1, max_toks_2)

    def _run_pipe_chunk(
        self,
        chunk_prompts: list[str],
        chunk_negs: list[str],
        width: int,
        height: int,
        steps: int,
        cfg_scale: float,
        generators: list[Any],
        chunk_init_images: list[Any] | None = None,
        denoising_strength: float | None = None,
    ) -> tuple[Any, bool, float, float]:
        """Run SDXL inference (txt2img or img2img) using Forge-faithful unlimited-length weighted prompt encoding."""
        has_any_neg = any(bool(n) for n in chunk_negs)
        use_img2img = bool(chunk_init_images) and len(chunk_init_images) == len(chunk_prompts)
        active_pipe = self.pipe
        safe_strength = max(0.10, min(0.95, float(denoising_strength or 0.38)))
        if use_img2img:
            from diffusers import StableDiffusionXLImg2ImgPipeline
            active_pipe = StableDiffusionXLImg2ImgPipeline.from_pipe(self.pipe)
        try:
            t_c0 = time.perf_counter()
            cond, pooled, neg_cond, neg_pooled, max_toks = self._encode_sdxl_long_weighted(
                chunk_prompts, chunk_negs
            )
            compel_sec = time.perf_counter() - t_c0
            print(
                f"[LunarSDXLWorker] Long-weighted prompt encoded: max_tokens={max_toks}, "
                f"embeds_shape={tuple(cond.shape)}, encode_sec={compel_sec:.3f}s, "
                f"mode={'img2img(' + str(round(safe_strength, 2)) + ')' if use_img2img else 'txt2img'}"
            )

            t_u0 = time.perf_counter()
            if use_img2img:
                out = active_pipe(
                    image=chunk_init_images,
                    strength=safe_strength,
                    prompt_embeds=cond,
                    pooled_prompt_embeds=pooled,
                    negative_prompt_embeds=neg_cond,
                    negative_pooled_prompt_embeds=neg_pooled,
                    num_inference_steps=steps,
                    guidance_scale=cfg_scale,
                    generator=generators,
                )
            else:
                out = active_pipe(
                    prompt_embeds=cond,
                    pooled_prompt_embeds=pooled,
                    negative_prompt_embeds=neg_cond,
                    negative_pooled_prompt_embeds=neg_pooled,
                    width=width,
                    height=height,
                    num_inference_steps=steps,
                    guidance_scale=cfg_scale,
                    generator=generators,
                )
            unet_vae_sec = time.perf_counter() - t_u0
            return out, True, compel_sec, unet_vae_sec
        except Exception as exc:
            print(f"[LunarSDXLWorker] Long-weighted encoder failed (falling back to standard pipe): {exc}")

        t_u0 = time.perf_counter()
        if use_img2img:
            out = active_pipe(
                image=chunk_init_images,
                strength=safe_strength,
                prompt=chunk_prompts,
                negative_prompt=chunk_negs if has_any_neg else None,
                num_inference_steps=steps,
                guidance_scale=cfg_scale,
                generator=generators,
            )
        else:
            out = active_pipe(
                prompt=chunk_prompts,
                negative_prompt=chunk_negs if has_any_neg else None,
                width=width,
                height=height,
                num_inference_steps=steps,
                guidance_scale=cfg_scale,
                generator=generators,
            )
        unet_vae_sec = time.perf_counter() - t_u0
        return out, False, 0.0, unet_vae_sec

    @modal.method()
    def generate(self, payload: dict[str, Any]) -> dict[str, Any]:
        # Zombie-job guard: check expiry BEFORE importing torch or loading checkpoints (0.001s, zero wasted GPU billing)
        raw_idle = payload.get("idle_timeout_sec")
        if raw_idle is not None:
            try:
                self.idle_timeout_sec = max(0, min(180, int(raw_idle)))
            except Exception:
                pass
        expires_at = payload.get("expires_at")
        if expires_at is not None:
            try:
                if time.time() > float(expires_at):
                    age_sec = round(time.time() - float(expires_at), 1)
                    print(f"[LunarSDXLWorker:{self.GPU_LABEL}] Dropping expired queued job (expired {age_sec}s ago)")
                    self.last_activity_ts = time.monotonic()
                    raise RuntimeError(f"EXPIRED_QUEUED_JOB: このジョブは有効期限切れのためGPU推論前に自動破棄されました (+{age_sec}s)")
            except RuntimeError:
                raise
            except Exception:
                pass

        import torch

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
        available_loras = _list_safetensors(LORAS_DIR)
        lora_lookup = _build_lora_lookup(available_loras)

        # Resolve explicit LoRA stack from UI (if any)
        base_stack: list[tuple[str, float]] = []
        for item in payload.get("loras") or []:
            raw_name = str(item.get("name", "")).strip()
            if not raw_name:
                continue
            resolved = _resolve_lora_filename(raw_name, available_loras, lora_lookup)
            if not resolved:
                raise FileNotFoundError(f"LoRA not found in Volume: {raw_name}")
            weight = max(0.05, min(2.0, round(float(item.get("weight", 0.8)), 4)))
            base_stack.append((resolved, weight))

        t_ckpt_ready = time.perf_counter()
        model_load_sec_total = t_ckpt_ready - t0

        width = max(256, min(2048, int(payload.get("width", 1024))))
        height = max(256, min(2048, int(payload.get("height", 1024))))
        width = (width // 8) * 8
        height = (height // 8) * 8
        steps = max(1, min(100, int(payload.get("steps", 28))))
        cfg_scale = max(1.0, min(30.0, float(payload.get("cfg_scale", 7.0))))

        raw_prompts = payload.get("prompts")
        if isinstance(raw_prompts, list) and len(raw_prompts) > 0:
            prompts_list = [str(p or "").strip() for p in raw_prompts][:16]
        else:
            single_prompt = str(payload.get("prompt", "")).strip()
            batch_count = max(1, min(16, int(payload.get("batch_count", 1))))
            prompts_list = [single_prompt] * batch_count

        total_n = len(prompts_list)

        raw_negs = payload.get("negative_prompts")
        fallback_neg = str(payload.get("negative_prompt", "")).strip()
        if isinstance(raw_negs, list) and len(raw_negs) > 0:
            negs_list = [
                str(raw_negs[i] if i < len(raw_negs) else fallback_neg).strip()
                for i in range(total_n)
            ]
        else:
            negs_list = [fallback_neg] * total_n

        raw_seeds = payload.get("seeds")
        raw_seed = payload.get("seed")
        base_seed = (
            int(raw_seed)
            if raw_seed is not None and int(raw_seed) >= 0
            else random.randint(1, 2**31 - 1)
        )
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

        # Optional init_images / init_image_base64 for composition-preserving img2img HD refinement
        from PIL import Image
        raw_init_images = payload.get("init_images")
        single_init_b64 = str(payload.get("init_image_base64") or "").strip()
        denoising_strength_val = max(0.10, min(0.95, float(payload.get("denoising_strength", 0.38) or 0.38)))
        init_pil_list: list[Any] = [None] * total_n
        for idx in range(total_n):
            b64_item = ""
            if isinstance(raw_init_images, list) and idx < len(raw_init_images) and raw_init_images[idx]:
                b64_item = str(raw_init_images[idx]).strip()
            elif single_init_b64:
                b64_item = single_init_b64
            if b64_item:
                if "," in b64_item and b64_item.lower().startswith("data:"):
                    b64_item = b64_item.split(",", 1)[1]
                try:
                    raw_img_bytes = base64.b64decode(b64_item)
                    pil_img = Image.open(io.BytesIO(raw_img_bytes)).convert("RGB")
                    if pil_img.size != (width, height):
                        pil_img = pil_img.resize((width, height), Image.Resampling.LANCZOS)
                    init_pil_list[idx] = pil_img
                except Exception as exc:
                    print(f"[LunarSDXLWorker] Failed to decode init_image[{idx}] (falling back to txt2img): {exc}")
                    init_pil_list[idx] = None

        # Extract inline `<lora:name:weight>` per prompt and group items by (LoRA signature, is_img2img)
        cleaned_prompts: list[str] = []
        missing_inline_loras: list[str] = []
        applied_lora_names: OrderedDict[str, float] = OrderedDict()
        groups: OrderedDict[tuple[tuple[tuple[str, float], ...], bool], list[int]] = OrderedDict()

        for idx, raw_p in enumerate(prompts_list):
            cleaned_p, inline_tags = _extract_inline_loras(raw_p)
            cleaned_prompts.append(cleaned_p)
            inline_resolved: list[tuple[str, float]] = []
            for raw_lora_name, weight in inline_tags:
                resolved = _resolve_lora_filename(raw_lora_name, available_loras, lora_lookup)
                if resolved:
                    inline_resolved.append((resolved, weight))
                else:
                    if raw_lora_name not in missing_inline_loras:
                        missing_inline_loras.append(raw_lora_name)
                    print(
                        f"[LunarSDXLWorker] Inline LoRA not found in Volume (skipped): {raw_lora_name}"
                    )
            lora_sig = _merge_lora_specs(base_stack, inline_resolved)
            for lname, lweight in lora_sig:
                applied_lora_names[lname] = lweight
            g_key = (lora_sig, init_pil_list[idx] is not None)
            groups.setdefault(g_key, []).append(idx)

        ordered_group_keys = list(groups.keys())
        matching_loaded = [k for k in ordered_group_keys if k[0] == self.loaded_loras]
        if matching_loaded and len(ordered_group_keys) > 1:
            for mk in reversed(matching_loaded):
                ordered_group_keys.remove(mk)
                ordered_group_keys.insert(0, mk)

        ckpt_load_sec = model_load_sec_total
        lora_cache_copy_sec = 0.0
        lora_load_sec = 0.0
        lora_fuse_sec = 0.0
        lora_switches = 0
        lora_cache_hits = 0
        lora_cache_misses = 0
        lora_fused_any = False
        compel_sec_total = 0.0
        unet_vae_sec_total = 0.0
        png_encode_sec_total = 0.0

        images_by_idx: list[dict[str, Any] | None] = [None] * total_n
        inference_sec_total = 0.0
        used_compel_any = False
        max_parallel_chunk = self.MAX_PARALLEL_CHUNK

        prefetch_pool: ThreadPoolExecutor | None = None
        if len(ordered_group_keys) > 1:
            upcoming_loras: list[str] = []
            seen_prefetch: set[str] = set()
            for future_sig, _is_i2i in ordered_group_keys[1:]:
                for lname, _ in future_sig:
                    if lname not in seen_prefetch and lname not in self.loaded_adapter_map:
                        seen_prefetch.add(lname)
                        upcoming_loras.append(lname)
            if upcoming_loras:
                prefetch_pool = ThreadPoolExecutor(max_workers=2)
                for lname in upcoming_loras:
                    prefetch_pool.submit(self._prefetch_lora_silent, lname)

        try:
            for g_key in ordered_group_keys:
                lora_sig, is_i2i_group = g_key
                t_l0 = time.perf_counter()
                lstats = self._sync_loras_tuple(lora_sig)
                model_load_sec_total += time.perf_counter() - t_l0
                lora_cache_copy_sec += float(lstats.get("cache_copy_sec", 0.0))
                lora_load_sec += float(lstats.get("load_sec", 0.0))
                lora_fuse_sec += float(lstats.get("fuse_sec", 0.0))
                if lstats.get("switched"):
                    lora_switches += 1
                lora_cache_hits += int(lstats.get("cache_hits", 0))
                lora_cache_misses += int(lstats.get("cache_misses", 0))
                if lstats.get("fused"):
                    lora_fused_any = True

                group_indices = groups[g_key]
                t_i0 = time.perf_counter()
                for start in range(0, len(group_indices), max_parallel_chunk):
                    sub_indices = group_indices[start : start + max_parallel_chunk]
                    chunk_prompts = [cleaned_prompts[i] for i in sub_indices]
                    chunk_negs = [negs_list[i] for i in sub_indices]
                    chunk_seeds = [seeds_list[i] for i in sub_indices]
                    chunk_inits = [init_pil_list[i] for i in sub_indices] if is_i2i_group else None
                    generators = [torch.Generator(device="cuda").manual_seed(s) for s in chunk_seeds]
                    out, used_compel, compel_sec, unet_vae_sec = self._run_pipe_chunk(
                        chunk_prompts=chunk_prompts,
                        chunk_negs=chunk_negs,
                        width=width,
                        height=height,
                        steps=steps,
                        cfg_scale=cfg_scale,
                        generators=generators,
                        chunk_init_images=chunk_inits,
                        denoising_strength=denoising_strength_val if is_i2i_group else None,
                    )
                    compel_sec_total += compel_sec
                    unet_vae_sec_total += unet_vae_sec
                    if used_compel:
                        used_compel_any = True
                    img_fmt = str(payload.get("image_format") or "webp").strip().lower()
                    use_webp = (img_fmt != "png")
                    t_enc0 = time.perf_counter()
                    for offset, img in enumerate(out.images):
                        orig_idx = sub_indices[offset]
                        cur_seed = chunk_seeds[offset]
                        buf = io.BytesIO()
                        if use_webp:
                            img.save(buf, format="WEBP", quality=94, method=4)
                            ext = "webp"
                        else:
                            img.save(buf, format="PNG")
                            ext = "png"
                        b64 = base64.b64encode(buf.getvalue()).decode("ascii")
                        images_by_idx[orig_idx] = {
                            "base64": b64,
                            "seed": cur_seed,
                            "filename": f"modal_{cur_seed}_{orig_idx}.{ext}",
                        }
                    png_encode_sec_total += time.perf_counter() - t_enc0
                inference_sec_total += time.perf_counter() - t_i0

        finally:
            if prefetch_pool is not None:
                prefetch_pool.shutdown(wait=False)

        images_out = [item for item in images_by_idx if item is not None]
        elapsed = round(time.perf_counter() - t0, 3)
        est_gpu_cost_usd = round(elapsed * (self.GPU_HOURLY_USD / 3600.0), 6)
        return {
            "gpu": self.GPU_LABEL,
            "dtype": "float16" if getattr(self, "use_fp16", False) else "bfloat16",
            "used_compel": used_compel_any,
            "checkpoint": checkpoint,
            "elapsed_sec": elapsed,
            "model_load_sec": round(model_load_sec_total, 3),
            "inference_sec": round(inference_sec_total, 3),
            "was_cold_start": was_cold,
            "batch_size": total_n,
            "lora_groups": len(ordered_group_keys),
            "applied_loras": [{"name": k, "weight": v} for k, v in applied_lora_names.items()],
            "missing_loras": missing_inline_loras,
            "warm_ttl_sec": self.idle_timeout_sec,
            "seed": seeds_list[0] if seeds_list else base_seed,
            "timings": {
                "ckpt_load_sec": round(ckpt_load_sec, 3),
                "lora_cache_copy_sec": round(lora_cache_copy_sec, 3),
                "lora_load_sec": round(lora_load_sec, 3),
                "lora_fuse_sec": round(lora_fuse_sec, 3),
                "lora_switches": lora_switches,
                "lora_cache_hits": lora_cache_hits,
                "lora_cache_misses": lora_cache_misses,
                "lora_fused": bool(lora_fused_any or self.loras_fused),
                "compel_sec": round(compel_sec_total, 3),
                "unet_vae_sec": round(unet_vae_sec_total, 3),
                "png_encode_sec": round(png_encode_sec_total, 3),
                "total_server_sec": elapsed,
                "gpu_hourly_usd": self.GPU_HOURLY_USD,
                "max_parallel_chunk": self.MAX_PARALLEL_CHUNK,
                "est_gpu_cost_usd": est_gpu_cost_usd,
            },
            "images": images_out,
        }


def _normalize_gpu_tier(raw: Any) -> str:
    val = str(raw or "L40S").strip().upper().replace(" ", "-")
    aliases = {
        "T4": "T4",
        "L4": "L4",
        "A10": "A10G",
        "A10G": "A10G",
        "L40S": "L40S",
        "A100": "A100-40GB",
        "A100-40GB": "A100-40GB",
        "A100-40": "A100-40GB",
        "A100-80GB": "A100-80GB",
        "A100-80": "A100-80GB",
        "RTX-PRO-6000": "RTX-PRO-6000",
        "RTXPRO6000": "RTX-PRO-6000",
        "PRO6000": "RTX-PRO-6000",
        "H100": "H100",
        "H100!": "H100",
        "H200": "H200",
        "B200": "B200",
        "B200+": "B200",
        "B300": "B300",
    }
    return aliases.get(val, "L40S")


@app.function(
    secrets=[modal.Secret.from_name("lunar-sd-secret")],
    volumes={str(MODELS_ROOT): volume},
    max_containers=1,
    scaledown_window=300,
)
@modal.asgi_app()
def web():
    from fastapi import Body, FastAPI, Header, HTTPException
    from fastapi.responses import JSONResponse

    api = FastAPI(title="LunarTerminal Modal SDXL Multi-GPU Worker")
    workers: dict[str, Any] = {"L40S": LunarSDXLWorkerV2()}
    for _tier in ALL_GPU_TIERS:
        if _tier == "L40S":
            continue
        try:
            workers[_tier] = LunarSDXLWorkerV2.with_options(gpu=_tier)()
        except Exception as _exc:
            print(f"[LunarSDXLWeb] Skipping unavailable GPU tier {_tier}: {_exc}")
    active_calls_lock = threading.Lock()
    active_calls: dict[str, Any] = {}

    def _verify_auth(authorization: str | None) -> None:
        expected = os.environ.get("MODAL_SD_API_TOKEN", "").strip()
        if not expected:
            return
        if not authorization or authorization.strip() != f"Bearer {expected}":
            raise HTTPException(status_code=401, detail="Invalid or missing Bearer token")

    def _get_tier_stats(tier: str) -> tuple[int, int]:
        """Return (num_total_runners, backlog) WITHOUT waking a sleeping GPU."""
        try:
            worker_obj = workers.get(tier)
            if worker_obj is None:
                return 0, 0
            stats = worker_obj.generate.get_current_stats()
            runners = int(getattr(stats, "num_total_runners", 0) or 0)
            backlog = int(getattr(stats, "backlog", 0) or 0)
            return runners, backlog
        except Exception:
            return 0, 0

    def _is_tier_warm(tier: str) -> bool:
        runners, _ = _get_tier_stats(tier)
        return runners > 0

    def _get_warm_tiers() -> list[str]:
        return [t for t in ALL_GPU_TIERS if _is_tier_warm(t)]

    def _safe_cancel_call(c: Any, terminate_containers: bool = True) -> bool:
        if c is None or isinstance(c, str):
            return False
        try:
            c.cancel(terminate_containers=terminate_containers)
            return True
        except TypeError:
            try:
                c.cancel()
                return True
            except Exception:
                return False
        except Exception:
            return False

    def _record_tracked_call(tier: str, call_obj: Any) -> str | None:
        cid = getattr(call_obj, "object_id", None)
        if not cid:
            return None
        try:
            existing = list(call_tracker.get(tier, []) or [])
            if cid not in existing:
                existing.append(cid)
                # Keep bounded list of recent call IDs per GPU tier
                call_tracker[tier] = existing[-50:]
        except Exception as exc:
            print(f"[LunarSDXLWeb] Failed to record call_id in modal.Dict: {exc}")
        return str(cid)

    def _remove_tracked_call(tier: str, cid: str | None) -> None:
        if not cid:
            return
        try:
            existing = list(call_tracker.get(tier, []) or [])
            if cid in existing:
                updated = [x for x in existing if x != cid]
                call_tracker[tier] = updated
        except Exception:
            pass

    def _sweep_tracked_calls(tier: str) -> int:
        cancelled_count = 0
        try:
            tracked = list(call_tracker.get(tier, []) or [])
        except Exception:
            tracked = []
        if not tracked:
            return 0
        for cid in tracked:
            try:
                fc = modal.FunctionCall.from_id(cid)
                if _safe_cancel_call(fc, terminate_containers=True):
                    cancelled_count += 1
            except Exception:
                pass
        try:
            call_tracker[tier] = []
        except Exception:
            pass
        return cancelled_count

    def _cancel_active_call(tier: str) -> bool:
        with active_calls_lock:
            c = active_calls.pop(tier, None)
        ok = _safe_cancel_call(c, terminate_containers=True)
        swept = _sweep_tracked_calls(tier)
        return bool(ok or swept > 0)

    def _sleep_tier_if_warm(tier: str, force: bool = False) -> dict[str, Any]:
        """Never wake a sleeping GPU container just to stop it."""
        if force:
            _cancel_active_call(tier)
        if not _is_tier_warm(tier):
            return {
                "status": "already_asleep",
                "gpu": tier,
                "stopped": True,
                "message": f"{tier} はすでに停止中（課金 ¥0）です。",
            }
        try:
            return workers[tier].shutdown_now.remote(force=force)
        except Exception as exc:
            msg = str(exc)
            if "terminated" in msg.lower() or "exit" in msg.lower():
                return {
                    "status": "sleeping",
                    "gpu": tier,
                    "stopped": True,
                    "message": f"{tier} コンテナを停止しました。",
                }
            return {
                "status": "error",
                "gpu": tier,
                "stopped": False,
                "message": msg,
            }

    @api.get("/health")
    def health(gpu: str = "L40S", authorization: str | None = Header(default=None)):
        """CPU-only health check: reads Volume & runner stats without waking any GPU container."""
        _verify_auth(authorization)
        volume.reload()
        requested_gpu = _normalize_gpu_tier(gpu)
        warm_gpus = _get_warm_tiers()
        runners, backlog = _get_tier_stats(requested_gpu)
        return {
            "status": "ok",
            "gpu": requested_gpu,
            "gpu_warm": len(warm_gpus) > 0,
            "warm_gpus": warm_gpus,
            "runners": runners,
            "backlog": backlog,
            "available_gpus": list(ALL_GPU_TIERS),
            "cpu_probe": True,
            "checkpoint_count": len(_list_safetensors(CHECKPOINTS_DIR)),
            "lora_count": len(_list_safetensors(LORAS_DIR)),
        }

    @api.get("/models")
    def models(gpu: str = "L40S", authorization: str | None = Header(default=None)):
        """CPU-only catalog listing: reads Volume directly without waking any GPU container."""
        _verify_auth(authorization)
        volume.reload()
        return {
            "gpu": _normalize_gpu_tier(gpu),
            "available_gpus": list(ALL_GPU_TIERS),
            "cpu_probe": True,
            "checkpoints": _list_safetensors(CHECKPOINTS_DIR),
            "loras": _list_safetensors(LORAS_DIR),
        }

    def _is_timeout_exc(exc: BaseException) -> bool:
        return isinstance(exc, TimeoutError) or "timeout" in exc.__class__.__name__.lower()

    def _is_capacity_exc(exc: BaseException) -> bool:
        msg = f"{exc.__class__.__name__}: {exc}".lower()
        keywords = (
            "resourceexhausted",
            "unavailable",
            "capacity",
            "preempt",
            "no available",
            "quota",
            "overloaded",
            "scheduling",
        )
        return any(k in msg for k in keywords)

    MAX_TOLERATED_STALE_BACKLOG = 3

    def _verify_call_terminated(call_obj: Any) -> bool:
        """
        Directly probe the cancelled FunctionCall via non-blocking get(timeout=0).
        If Modal confirms InputCancellation / cancellation / termination / not-found,
        we know this specific call is dead regardless of backlog metric lag.
        """
        if call_obj is None:
            return True
        try:
            call_obj.get(timeout=0)
            # Call already finished synchronously (not pending in queue)
            return True
        except TimeoutError:
            # Still pending / cancellation not yet reflected in call state
            return False
        except Exception as exc:
            cls_name = type(exc).__name__.lower()
            msg = str(exc).lower()
            if (
                "cancel" in cls_name
                or "terminat" in cls_name
                or "notfound" in cls_name
                or "expired" in cls_name
                or "cancel" in msg
                or "terminat" in msg
            ):
                return True
            return False

    def _abort_unacquired_and_verify(
        tier: str,
        call_obj: Any,
        reason: str,
        waited_sec: float,
        extra_detail: str = "",
    ) -> JSONResponse:
        """
        3-stage cancel & verification before returning retryable status:
          1. Direct cancel + non-blocking call termination probe (_verify_call_terminated).
          2. Short polling (up to ~4.0s) to absorb Modal's backlog telemetry propagation lag.
          3. If runners == 0 and cancelled_ok and (backlog == 0 or call_terminated or backlog <= MAX_TOLERATED_STALE_BACKLOG),
             allow subsequent queued batches to continue (max_containers=1 + expires_at prevent double billing).
        """
        cancelled_ok = _safe_cancel_call(call_obj, terminate_containers=True)
        call_terminated = _verify_call_terminated(call_obj)
        runners, raw_backlog = _get_tier_stats(tier)

        # Stage 2: poll up to 5 x 0.8s (~4.0s) so Modal's eventual-consistent backlog counter catches up
        for _ in range(5):
            if runners > 0:
                # Edge case: a container booted at the exact boundary -> force-stop it immediately
                _sleep_tier_if_warm(tier, force=True)
            if runners == 0 and raw_backlog == 0:
                break
            time.sleep(0.8)
            if not call_terminated:
                call_terminated = _verify_call_terminated(call_obj)
            runners, raw_backlog = _get_tier_stats(tier)
            if runners == 0 and raw_backlog == 0:
                break

        # Final check if a container booted on the last tick
        if runners > 0:
            _sleep_tier_if_warm(tier, force=True)
            time.sleep(0.8)
            runners, raw_backlog = _get_tier_stats(tier)

        # Stage 3: allow continuation when GPU is confirmed idle (runners == 0), cancel API succeeded,
        # and either backlog cleared, call death was directly confirmed, or stale backlog is small (<=3).
        safe_to_retry = bool(
            cancelled_ok
            and runners == 0
            and (raw_backlog == 0 or call_terminated or raw_backlog <= MAX_TOLERATED_STALE_BACKLOG)
        )
        # Expose backlog=0 when safe_to_retry=True so existing Android clients (which check backlog==0)
        # seamlessly proceed to the next batch without requiring an APK rebuild, while preserving raw_backlog.
        effective_backlog = 0 if safe_to_retry else raw_backlog

        if safe_to_retry and raw_backlog == 0:
            detail = (
                f"Modal {tier} のGPU確保が{waited_sec:.1f}秒以内に完了しなかったため、"
                f"安全にキャンセルしました (runners={runners}, backlog=0)。"
            )
        elif safe_to_retry:
            probe_note = "ジョブ終了確認済み" if call_terminated else "キャンセル受理済み"
            detail = (
                f"Modal {tier} のGPU確保が{waited_sec:.1f}秒以内に完了しなかったためキャンセルしました "
                f"({probe_note}, runners=0, raw_backlog={raw_backlog})。次のバッチへ続行します。"
            )
        else:
            detail = (
                f"Modal {tier} のGPU確保に失敗しましたが、停止確認が完了しなかったため"
                f"二重課金防止のため自動リトライをブロックしました "
                f"(runners={runners}, backlog={raw_backlog}, call_terminated={call_terminated})。"
            )
        if extra_detail:
            detail = f"{detail} {extra_detail}"
        return JSONResponse(
            status_code=503,
            content={
                "retryable": safe_to_retry,
                "reason": reason,
                "gpu": tier,
                "gpu_acquired": bool(runners > 0),
                "cancelled": bool(cancelled_ok),
                "call_terminated": bool(call_terminated),
                "waited_sec": round(waited_sec, 2),
                "runners": runners,
                "backlog": effective_backlog,
                "raw_backlog": raw_backlog,
                "detail": detail,
            },
        )

    @api.post("/generate")
    def generate(payload: dict[str, Any] = Body(...), authorization: str | None = Header(default=None)):
        _verify_auth(authorization)
        target_gpu = _normalize_gpu_tier(payload.get("gpu"))

        # Layer 1: Atomic single-flight reservation (blocks concurrent calls on same OR any other GPU)
        with active_calls_lock:
            if active_calls:
                busy_tiers = ", ".join(sorted(active_calls.keys()))
                return JSONResponse(
                    status_code=409,
                    content={
                        "retryable": False,
                        "reason": "already_active",
                        "gpu": target_gpu,
                        "gpu_acquired": True,
                        "cancelled": False,
                        "detail": (
                            f"別の生成ジョブ ({busy_tiers}) が実行中のため、二重課金防止ガードにより "
                            f"{target_gpu} の起動をブロックしました。完了後に再実行してください。"
                        ),
                    },
                )
            active_calls[target_gpu] = "RESERVING"

        call = None
        try:
            # Layer 2: Cross-GPU anti-double-billing guardrail
            for other_gpu in ALL_GPU_TIERS:
                if other_gpu == target_gpu:
                    continue
                if _is_tier_warm(other_gpu):
                    sleep_res = _sleep_tier_if_warm(other_gpu, force=False)
                    if sleep_res.get("status") == "busy" or not sleep_res.get("stopped", False):
                        return JSONResponse(
                            status_code=409,
                            content={
                                "retryable": False,
                                "reason": "other_gpu_busy",
                                "gpu": target_gpu,
                                "gpu_acquired": False,
                                "cancelled": False,
                                "detail": (
                                    f"他のGPU ({other_gpu}) が生成中のため、二重課金防止ガードにより "
                                    f"{target_gpu} の起動をブロックしました。完了後に再実行してください。"
                                ),
                            },
                        )

            worker_obj = workers.get(target_gpu)
            if worker_obj is None:
                return JSONResponse(
                    status_code=503,
                    content={
                        "retryable": False,
                        "reason": "tier_unavailable",
                        "gpu": target_gpu,
                        "gpu_acquired": False,
                        "cancelled": False,
                        "detail": f"GPU tier {target_gpu} は現在のModalワーカーで利用できません。別のGPUを選択してください。",
                    },
                )

            # Layer 3: Backlog check + automatic stale-call sweep before spawning
            pre_runners, pre_backlog = _get_tier_stats(target_gpu)
            if pre_backlog > 0 and pre_runners == 0:
                swept = _sweep_tracked_calls(target_gpu)
                if swept > 0:
                    time.sleep(0.6)
                    pre_runners, pre_backlog = _get_tier_stats(target_gpu)
            # Only block if a GPU container is actually active with backlog (pre_runners > 0)
            # OR stale backlog exceeds MAX_TOLERATED_STALE_BACKLOG (e.g. >= 4).
            # Small stale backlog (<= 3) with runners == 0 is safely tolerated because
            # max_containers=1 and expires_at prevent double billing and stale inference.
            if pre_backlog > 0 and (pre_runners > 0 or pre_backlog > MAX_TOLERATED_STALE_BACKLOG):
                return JSONResponse(
                    status_code=409,
                    content={
                        "retryable": False,
                        "reason": "backlog_not_empty",
                        "gpu": target_gpu,
                        "gpu_acquired": bool(pre_runners > 0),
                        "cancelled": False,
                        "runners": pre_runners,
                        "backlog": pre_backlog,
                        "detail": (
                            f"Modal {target_gpu} に過去の待機ジョブが {pre_backlog} 件残っているため、"
                            f"二重課金防止のため一時ブロックしました（runners={pre_runners}）。"
                        ),
                    },
                )

            raw_acquire = payload.get("acquire_timeout_sec")
            try:
                acquire_timeout_sec = max(10.0, min(60.0, float(raw_acquire))) if raw_acquire is not None else 25.0
            except Exception:
                acquire_timeout_sec = 25.0

            raw_server_timeout = payload.get("server_timeout_sec")
            try:
                exec_timeout_sec = max(60.0, min(220.0, float(raw_server_timeout))) if raw_server_timeout is not None else 210.0
            except Exception:
                exec_timeout_sec = 210.0

            raw_expires_in = payload.get("expires_in_sec")
            try:
                expires_in_sec = max(25.0, min(180.0, float(raw_expires_in))) if raw_expires_in is not None else 60.0
            except Exception:
                expires_in_sec = 60.0
            payload["expires_at"] = time.time() + expires_in_sec

            was_warm_before = pre_runners > 0
            t_spawn = time.monotonic()
            call = worker_obj.generate.spawn(payload)
            tracked_cid = _record_tracked_call(target_gpu, call)
            with active_calls_lock:
                active_calls[target_gpu] = call

            # Phase 1: Cold GPU Acquisition Watchdog (fast fail + guaranteed cancel if GPU cannot be acquired)
            gpu_acquired = was_warm_before
            if not gpu_acquired:
                while True:
                    waited = time.monotonic() - t_spawn
                    remaining_acq = acquire_timeout_sec - waited
                    if remaining_acq <= 0:
                        runners_now, _ = _get_tier_stats(target_gpu)
                        if runners_now > 0:
                            gpu_acquired = True
                            break
                        return _abort_unacquired_and_verify(
                            tier=target_gpu,
                            call_obj=call,
                            reason="gpu_acquisition_timeout",
                            waited_sec=waited,
                        )
                    poll_slice = min(1.5, max(0.25, remaining_acq))
                    try:
                        return call.get(timeout=poll_slice)
                    except Exception as poll_exc:
                        if _is_timeout_exc(poll_exc):
                            runners_now, _ = _get_tier_stats(target_gpu)
                            if runners_now > 0:
                                gpu_acquired = True
                                break
                            continue
                        if _is_capacity_exc(poll_exc):
                            runners_now, _ = _get_tier_stats(target_gpu)
                            if runners_now == 0:
                                return _abort_unacquired_and_verify(
                                    tier=target_gpu,
                                    call_obj=call,
                                    reason="gpu_capacity_rejected",
                                    waited_sec=time.monotonic() - t_spawn,
                                    extra_detail=str(poll_exc)[:240],
                                )
                        raise

            # Phase 2: GPU is acquired (runners > 0) -> wait for inference completion (NEVER auto-retry on 504)
            return call.get(timeout=exec_timeout_sec)
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Exception as exc:
            if _is_timeout_exc(exc):
                runners, backlog = _get_tier_stats(target_gpu)
                _safe_cancel_call(call, terminate_containers=True)
                return JSONResponse(
                    status_code=504,
                    content={
                        "retryable": False,
                        "reason": "execution_timeout",
                        "gpu": target_gpu,
                        "gpu_acquired": True,
                        "cancelled": True,
                        "runners": runners,
                        "backlog": backlog,
                        "detail": (
                            f"Modal {target_gpu} が生成タイムアウトしました "
                            f"(runners={runners}, backlog={backlog})。ジョブを自動キャンセルしました。"
                        ),
                    },
                )
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        finally:
            if 'tracked_cid' in locals() and tracked_cid:
                _remove_tracked_call(target_gpu, tracked_cid)
            with active_calls_lock:
                cur = active_calls.get(target_gpu)
                if cur is call or cur == "RESERVING":
                    active_calls.pop(target_gpu, None)

    @api.post("/sleep")
    def sleep_now(body: dict[str, Any] | None = Body(default=None), authorization: str | None = Header(default=None)):
        _verify_auth(authorization)
        force = False
        target_raw = "ALL"
        try:
            if isinstance(body, dict):
                force = bool(body.get("force", False))
                if body.get("gpu"):
                    target_raw = str(body.get("gpu")).strip().upper()
        except Exception:
            pass

        if target_raw == "ALL":
            results = []
            stopped_names = []
            busy_names = []
            for tier in ALL_GPU_TIERS:
                r = _sleep_tier_if_warm(tier, force=force)
                results.append(r)
                if r.get("status") == "sleeping":
                    stopped_names.append(tier)
                elif r.get("status") == "busy":
                    busy_names.append(tier)
            if busy_names:
                return {
                    "status": "busy",
                    "gpu": ",".join(busy_names),
                    "stopped": False,
                    "details": results,
                    "message": f"{', '.join(busy_names)} は生成中のため停止できませんでした。",
                }
            if stopped_names:
                return {
                    "status": "sleeping",
                    "gpu": ",".join(stopped_names),
                    "stopped": True,
                    "details": results,
                    "message": f"{', '.join(stopped_names)} を即座に停止しました（課金 ¥0）。",
                }
            return {
                "status": "already_asleep",
                "gpu": "ALL",
                "stopped": True,
                "details": results,
                "message": "すべてのGPUはすでに停止中（課金 ¥0）です。",
            }

        tier = _normalize_gpu_tier(target_raw)
        return _sleep_tier_if_warm(tier, force=force)

    return api
