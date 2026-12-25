#!/usr/bin/env python3
"""
LunarTerminal - Muse Image 2 (OpenRouter) Scene Generation Tester
Local web server for testing character consistency & scene generation
using existing illustrations + instruction scripts via OpenRouter Images API.
"""

from __future__ import annotations

import argparse
import base64
import concurrent.futures
import io
import json
import mimetypes
import os
import re
import shutil
import sys
import time
import urllib.parse
import uuid
from datetime import datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import httpx
from PIL import Image

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
OUTPUTS_DIR = BASE_DIR / "outputs"
CONFIG_FILE = BASE_DIR / "config.local.json"
MODELS_CACHE_FILE = BASE_DIR / "models_cache.json"

OPENROUTER_IMAGES_URL = "https://openrouter.ai/api/v1/images"
OPENROUTER_MODELS_URL = "https://openrouter.ai/api/v1/images/models"
OPENROUTER_CHAT_URL = "https://openrouter.ai/api/v1/chat/completions"
OPENROUTER_KEY_URL = "https://openrouter.ai/api/v1/key"
GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta"

GEMINI_ASPECT_RATIOS = ["1:1", "2:3", "3:2", "3:4", "4:3", "4:5", "5:4", "9:16", "16:9", "21:9"]
GEMINI_RESOLUTIONS = ["512", "1K", "2K", "4K"]

DEFAULT_GEMINI_MODELS = [
    {
        "id": "gemini-nano-banana-3",
        "name": "Nano Banana 3 (Gemini)",
        "created": 1796749366,
        "created_date": "2026-12-09",
        "provider_name": "Google Gemini API",
        "resolutions": ["512", "1K", "2K", "4K"],
        "aspect_ratios": GEMINI_ASPECT_RATIOS,
        "output_formats": ["png", "jpeg", "webp"],
        "max_references": 14,
        "pricing": [],
        "price_label": "Gemini公式クレジット消費",
        "price_detail": "Google AI Studio / Gemini API の月間クレジットから直接消費されます",
        "sort_price": 0.036,
    },
    {
        "id": "gemini-nano-banana-2.1",
        "name": "Nano Banana 2.1 (Gemini)",
        "created": 1791000000,
        "created_date": "2026-10",
        "provider_name": "Google Gemini API",
        "resolutions": ["512", "1K", "2K", "4K"],
        "aspect_ratios": GEMINI_ASPECT_RATIOS,
        "output_formats": ["png", "jpeg", "webp"],
        "max_references": 14,
        "pricing": [],
        "price_label": "Gemini公式クレジット消費",
        "price_detail": "Google AI Studio / Gemini API の月間クレジットから直接消費されます",
        "sort_price": 0.036,
    },
    {
        "id": "gemini-3-pro-image",
        "name": "Gemini 3 Pro Image (Nano Banana Pro)",
        "created": 1775000000,
        "created_date": "2026",
        "provider_name": "Google Gemini API",
        "resolutions": ["1K", "2K", "4K"],
        "aspect_ratios": GEMINI_ASPECT_RATIOS,
        "output_formats": ["png", "jpeg", "webp"],
        "max_references": 14,
        "pricing": [],
        "price_label": "Gemini公式クレジット消費",
        "price_detail": "高品質・高精細な編集向け（Google Gemini API 直接利用）",
        "sort_price": 0.13,
    },
    {
        "id": "gemini-3.1-flash-image",
        "name": "Gemini 3.1 Flash Image (Nano Banana 2)",
        "created": 1778000000,
        "created_date": "2026",
        "provider_name": "Google Gemini API",
        "resolutions": ["512", "1K", "2K", "4K"],
        "aspect_ratios": GEMINI_ASPECT_RATIOS,
        "output_formats": ["png", "jpeg", "webp"],
        "max_references": 14,
        "pricing": [],
        "price_label": "Gemini公式クレジット消費",
        "price_detail": "高速・バランス型（Google Gemini API 直接利用）",
        "sort_price": 0.05,
    },
    {
        "id": "gemini-3.1-flash-lite-image",
        "name": "Gemini 3.1 Flash Lite Image (Nano Banana 2 Lite)",
        "created": 1780000000,
        "created_date": "2026",
        "provider_name": "Google Gemini API",
        "resolutions": ["512", "1K", "2K"],
        "aspect_ratios": GEMINI_ASPECT_RATIOS,
        "output_formats": ["png", "jpeg", "webp"],
        "max_references": 14,
        "pricing": [],
        "price_label": "Gemini公式クレジット消費",
        "price_detail": "最速・低コスト（Google Gemini API 直接利用）",
        "sort_price": 0.02,
    },
    {
        "id": "gemini-2.5-flash-image",
        "name": "Gemini 2.5 Flash Image (Nano Banana)",
        "created": 1760000000,
        "created_date": "2025",
        "provider_name": "Google Gemini API",
        "resolutions": ["1K"],
        "aspect_ratios": GEMINI_ASPECT_RATIOS,
        "output_formats": ["png", "jpeg", "webp"],
        "max_references": 3,
        "pricing": [],
        "price_label": "Gemini公式クレジット消費",
        "price_detail": "従来世代モデル（Google Gemini API 直接利用）",
        "sort_price": 0.039,
    },
]

IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".webp", ".bmp", ".gif"}

MUSE_IMAGE_2_ASPECT_RATIOS = [
    "1:1", "1:2", "1:3", "1:4",
    "2:1", "2:3", "3:1", "2.35:1",
    "3:2", "3:4", "4:1", "4:3",
    "4:5", "5:2", "5:4", "5:7", "7:5",
    "9:16", "16:9", "9:19.5", "19.5:9",
    "9:20", "20:9", "9:21", "21:9",
]

MUSE_IMAGE_2_RESOLUTIONS = ["512", "768", "1K", "1.5K", "2K", "2.5K", "3.5K", "4K"]

DEFAULT_PRESETS = [
    {
        "id": "lineless_photoreal_jp",
        "name": "フォトリアル厚塗り・線画なし（日本語・推奨）",
        "script": (
            "参照画像のキャラクターと完全に同一の3Dスタイライズド・キャラクターを、シネマティックな3D CGIレンダリング写真として描いてください。\n\n"
            "【絶対維持する要素（画風と質感）】\n"
            "- 参照画像と完全に同じ3D CGIレンダリング質感（Unreal Engine 5 / Octane Render風）：滑らかな3D造形、エッジの描き線ゼロ、光と影のグラデーションと鏡面反射だけで立体を表現\n"
            "- キャラクター同一性：顔立ち、発光感のある瞳の色と形、髪型・髪色・髪飾り、体型と衣装のディテール\n"
            "- 物理ベースのマテリアル質感：自然な光沢とサブサーフェス・スキャタリングのある滑らかな肌、金属・ビニール素材の強い鏡面反射、深い黒の陰影\n"
            "- シネマカメラの光学表現：強い逆光・リムライトと、浅い被写界深度による滑らかな背景ボケ"
        ),
    },
    {
        "id": "lineless_photoreal_en",
        "name": "Lineless 3D CGI Strict (English・Nano Banana推奨)",
        "script": (
            "A cinematic 3D CGI render photograph featuring the exact same 3D stylized character from the reference image(s).\n\n"
            "VISUAL & RENDERING FIDELITY:\n"
            "- Reproduce the reference's exact 3D CGI rendering engine look (Unreal Engine 5 / Octane Render aesthetic): smooth 3D sculpted forms, zero drawn edges, and surfaces defined purely by light, shadow falloff, and specular reflection.\n"
            "- Preserve exact character identity: face shape, luminous glowing eyes, hairstyle, hair color, accessories, sculpted physique, and outfit materials.\n"
            "- Physical material shaders: smooth glossy skin with bright specular highlights and warm subsurface scattering, mirror-like reflective metallic fabrics, and deep rich shadows.\n"
            "- Cinema camera optics: dramatic rim lighting, high contrast, and shallow depth of field with creamy optical bokeh background."
        ),
    },
    {
        "id": "anime_scene_keep_char",
        "name": "キャラ同一性重視（日本語・標準）",
        "script": (
            "参照画像のキャラクターと完全に同一の人物を描いてください。\n"
            "【絶対維持する要素】\n"
            "- 顔立ち、目の形・瞳の色、髪型・髪色・髪飾り\n"
            "- 絵柄、線画のタッチ、アニメ塗りの質感・色彩バランス\n"
            "- キャラクターの体型と雰囲気\n\n"
            "【変更する要素】\n"
            "下記のシーン指示に合わせて、表情・ポーズ・背景・ライティング・カメラアングルを自然に新しく描き起こしてください。\n"
            "文字や吹き出し、ウォーターマークは入れないでください。"
        ),
    },
    {
        "id": "anime_scene_en",
        "name": "Character Consistency (English Strict)",
        "script": (
            "Generate a new anime illustration featuring the exact same character from the reference image(s).\n"
            "STRICTLY PRESERVE:\n"
            "- Exact facial features, eye shape, eye color, hairstyle, hair color, and signature accessories\n"
            "- Exact anime art style, lineart weight, cel/painterly shading, and color palette feel\n"
            "- Consistent character proportions\n\n"
            "CHANGE ONLY WHAT IS REQUESTED IN THE SCENE:\n"
            "Update the pose, facial expression, camera framing, background, and lighting to match the scene instruction below.\n"
            "Do not add any text, speech bubbles, UI elements, or watermarks."
        ),
    },
    {
        "id": "outfit_and_scene",
        "name": "衣装チェンジ＋新シーン",
        "script": (
            "参照画像のキャラクターの顔立ち・髪型・髪色・瞳の色・アニメ調の画風を厳密に維持したまま、"
            "新しい衣装と新しいシチュエーションでシーンを描き起こしてください。\n"
            "背景と光の当たり方はシーンに合わせて自然に統合し、元画像のキャラクター本人であることが一目でわかるようにしてください。\n"
            "テキストや透かしは不要です。"
        ),
    },
    {
        "id": "expression_diff",
        "name": "表情・ポーズ差分（背景維持）",
        "script": (
            "参照画像のキャラクター、衣装、背景、画風、ライティングをそのまま維持しながら、"
            "下記の指示に合わせて表情とわずかなポーズだけを変更してください。"
        ),
    },
]

_models_cache: dict[str, Any] = {"fetched_at": 0.0, "data": None}
_gemini_models_cache: dict[str, Any] = {"fetched_at": 0.0, "data": None}


def ensure_dirs() -> None:
    OUTPUTS_DIR.mkdir(parents=True, exist_ok=True)


def load_config() -> dict[str, Any]:
    default_local_dir = ""
    candidate = BASE_DIR.parent / "pc-generation-agent" / "generated"
    if candidate.is_dir():
        default_local_dir = str(candidate)

    cfg: dict[str, Any] = {
        "api_key": "",
        "gemini_api_key": "",
        "local_image_dir": default_local_dir,
        "presets": DEFAULT_PRESETS,
        "enhancer_model": "google/gemini-helium",
    }
    if CONFIG_FILE.is_file():
        try:
            loaded = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                cfg.update(loaded)
        except Exception:
            pass
    if not cfg.get("presets"):
        cfg["presets"] = DEFAULT_PRESETS
    else:
        existing_ids = {p.get("id") for p in cfg["presets"] if isinstance(p, dict)}
        new_defaults = [p for p in DEFAULT_PRESETS if p["id"] not in existing_ids]
        if new_defaults:
            cfg["presets"] = new_defaults + cfg["presets"]
    return cfg


def save_config(cfg: dict[str, Any]) -> None:
    CONFIG_FILE.write_text(
        json.dumps(cfg, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )


def resolve_api_key(request_key: str | None = None) -> str:
    if request_key and request_key.strip():
        return request_key.strip()
    cfg = load_config()
    if cfg.get("api_key", "").strip():
        return cfg["api_key"].strip()
    return os.environ.get("OPENROUTER_API_KEY", "").strip()


def resolve_gemini_api_key(request_key: str | None = None) -> str:
    if request_key and request_key.strip():
        return request_key.strip()
    cfg = load_config()
    if cfg.get("gemini_api_key", "").strip():
        return cfg["gemini_api_key"].strip()
    return (os.environ.get("GEMINI_API_KEY", "") or os.environ.get("GOOGLE_API_KEY", "")).strip()


def mask_api_key(key: str) -> str:
    if not key:
        return ""
    if len(key) <= 12:
        return key[:3] + "..." + key[-2:]
    return key[:8] + "..." + key[-4:]


def closest_aspect_ratio(width: int, height: int, supported: list[str] | None = None) -> str:
    if width <= 0 or height <= 0:
        return "1:1"
    target = width / height
    candidates = supported or MUSE_IMAGE_2_ASPECT_RATIOS
    best_ratio = "1:1"
    best_diff = float("inf")
    for item in candidates:
        try:
            w_s, h_s = item.split(":")
            ratio = float(w_s) / float(h_s)
            diff = abs(ratio - target) / target
            if diff < best_diff:
                best_diff = diff
                best_ratio = item
        except Exception:
            continue
    return best_ratio


def decode_data_uri(data_uri: str) -> tuple[bytes, str]:
    match = re.match(r"^data:([^;]+);base64,(.+)$", data_uri, flags=re.DOTALL)
    if not match:
        raise ValueError("Invalid data URI format")
    mime = match.group(1)
    raw = base64.b64decode(match.group(2))
    return raw, mime


def prepare_reference_image(
    raw_bytes: bytes,
    max_side: int = 1536,
) -> tuple[str, int, int, bytes, str]:
    """
    Validate and optionally downscale a reference image so uploads stay fast
    and within API limits. Returns (data_uri, orig_w, orig_h, saved_bytes, ext).
    """
    with Image.open(io.BytesIO(raw_bytes)) as img:
        orig_w, orig_h = img.size
        has_alpha = img.mode in ("RGBA", "LA") or (
            img.mode == "P" and "transparency" in img.info
        )
        work = img.convert("RGBA" if has_alpha else "RGB")
        if max_side > 0 and max(work.size) > max_side:
            work.thumbnail((max_side, max_side), Image.Resampling.LANCZOS)

        buf = io.BytesIO()
        if has_alpha:
            work.save(buf, format="PNG", optimize=True)
            mime = "image/png"
            ext = ".png"
        else:
            work.save(buf, format="JPEG", quality=92, optimize=True)
            mime = "image/jpeg"
            ext = ".jpg"
        encoded_bytes = buf.getvalue()
        b64 = base64.b64encode(encoded_bytes).decode("ascii")
        return f"data:{mime};base64,{b64}", orig_w, orig_h, encoded_bytes, ext


def list_local_images(directory: str, limit: int = 200) -> list[dict[str, Any]]:
    dir_path = Path(directory)
    if not directory or not dir_path.is_dir():
        return []
    files: list[Path] = []
    for root, _, filenames in os.walk(dir_path):
        for fn in filenames:
            p = Path(root) / fn
            if p.suffix.lower() in IMAGE_EXTENSIONS:
                files.append(p)
        if len(files) >= limit * 3:
            break
    files.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    result = []
    for p in files[:limit]:
        try:
            st = p.stat()
            result.append(
                {
                    "path": str(p),
                    "name": p.name,
                    "rel": str(p.relative_to(dir_path)),
                    "size": st.st_size,
                    "mtime": st.st_mtime,
                }
            )
        except Exception:
            continue
    return result


def format_usd(amount: float) -> str:
    if amount == 0:
        return "$0"
    if amount >= 0.01:
        s = f"{amount:.4f}".rstrip("0").rstrip(".")
        if "." not in s:
            s += ".00"
        elif len(s.split(".")[1]) == 1:
            s += "0"
        return f"${s}"
    s = f"{amount:.6f}".rstrip("0").rstrip(".")
    return f"${s}"


def summarize_pricing(pricing: list[dict[str, Any]]) -> tuple[str, float | None, str]:
    """
    Returns (short_label, sort_price_usd, detail_text) for a model's pricing list.
    """
    if not pricing:
        return ("価格情報なし", None, "OpenRouter から価格情報を取得できませんでした")

    out_img = [p for p in pricing if p.get("billable") == "output_image" and p.get("unit") == "image"]
    in_img = [p for p in pricing if p.get("billable") == "input_image" and p.get("unit") == "image"]
    out_tok = [p for p in pricing if p.get("billable") == "output_image" and p.get("unit") == "token"]
    in_tok = [p for p in pricing if p.get("billable") in ("input_image", "input_text") and p.get("unit") == "token"]

    details: list[str] = []

    if out_img:
        costs = [float(p.get("cost_usd", 0)) for p in out_img]
        min_c, max_c = min(costs), max(costs)
        if abs(max_c - min_c) < 1e-9:
            short = f"{format_usd(min_c)}/枚"
        else:
            short = f"{format_usd(min_c)}〜{format_usd(max_c)}/枚"

        var_parts = []
        for p in out_img:
            v = p.get("variant")
            c = format_usd(float(p.get("cost_usd", 0)))
            var_parts.append(f"{v}: {c}" if v else f"標準: {c}")
        details.append("出力画像 " + " / ".join(var_parts[:6]) + (" …" if len(var_parts) > 6 else ""))

        in_costs = [float(p.get("cost_usd", 0)) for p in in_img if float(p.get("cost_usd", 0)) > 0]
        if in_costs:
            min_in = min(in_costs)
            short += f" (+入力{format_usd(min_in)})"
            details.append(f"参照画像入力: {format_usd(min_in)}/枚")
        return (short, min_c, " · ".join(details))

    if out_tok:
        per_tok = float(out_tok[0].get("cost_usd", 0))
        per_m = per_tok * 1_000_000
        # Estimate per-image tokens (typical 1K-1.5K portrait: ~1,132 tok on OpenAI, ~1,290 tok on Gemini)
        est_out_tokens = 1200
        est_out_cost = per_tok * est_out_tokens
        short = f"約{format_usd(est_out_cost)}/枚"
        details.append(f"目安: 出力約{est_out_tokens:,} tok換算 (実測は解像度・モデルにより変動)")
        details.append(f"出力画像単価: ${per_m:.2f}/1M tok")

        est_in_cost = 0.0
        for p in in_tok:
            t_usd = float(p.get("cost_usd", 0))
            t_m = t_usd * 1_000_000
            if p.get("billable") == "input_image":
                details.append(f"入力画像単価: ${t_m:.2f}/1M tok")
                # Typical 1 reference image is roughly ~1,400-1,500 tokens
                est_in_cost += t_usd * 1450
            else:
                details.append(f"入力テキスト単価: ${t_m:.2f}/1M tok")
                est_in_cost += t_usd * 150

        if est_in_cost > 0:
            short = f"約{format_usd(est_out_cost + est_in_cost)}/枚"
            details.append(f"参照1枚+短文込み目安: 約{format_usd(est_out_cost + est_in_cost)}/枚 (出力のみ約{format_usd(est_out_cost)})")

        sort_val = round(est_out_cost + est_in_cost, 6)
        return (short, sort_val, " · ".join(details))

    first = pricing[0]
    c = float(first.get("cost_usd", 0))
    u = first.get("unit", "unit")
    return (f"{format_usd(c)}/{u}", c, f"{first.get('billable', '')}: {format_usd(c)}/{u}")


def _fetch_endpoint_pricing(model_id: str) -> tuple[str, list[dict[str, Any]], str]:
    try:
        resp = httpx.get(
            f"https://openrouter.ai/api/v1/images/models/{model_id}/endpoints",
            timeout=8.0,
        )
        if resp.status_code == 200:
            eps = resp.json().get("endpoints") or []
            if eps:
                return model_id, eps[0].get("pricing") or [], str(eps[0].get("provider_name") or "")
    except Exception:
        pass
    return model_id, [], ""


def load_history() -> list[dict[str, Any]]:
    ensure_dirs()
    entries: list[dict[str, Any]] = []
    for item in OUTPUTS_DIR.iterdir():
        if not item.is_dir():
            continue
        meta_path = item / "meta.json"
        if not meta_path.is_file():
            continue
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            entries.append(meta)
        except Exception:
            continue
    entries.sort(key=lambda x: x.get("created_at", ""), reverse=True)
    return entries


class MuseTesterHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:
        sys.stderr.write(f"[{datetime.now().strftime('%H:%M:%S')}] {format % args}\n")

    def _send_json(self, payload: Any, status: int = 200) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_bytes(self, data: bytes, content_type: str, status: int = 200, cache: str = "no-store") -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", cache)
        self.end_headers()
        self.wfile.write(data)

    def _read_json_body(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0:
            return {}
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)

        if path == "/" or path == "/index.html":
            self._serve_file(STATIC_DIR / "index.html")
            return
        if path.startswith("/static/"):
            rel = path[len("/static/"):]
            target = (STATIC_DIR / rel).resolve()
            if STATIC_DIR.resolve() in target.parents and target.is_file():
                self._serve_file(target)
                return
            self._send_json({"error": "Not found"}, 404)
            return
        if path.startswith("/outputs/"):
            rel = urllib.parse.unquote(path[len("/outputs/"):])
            target = (OUTPUTS_DIR / rel).resolve()
            if OUTPUTS_DIR.resolve() in target.parents and target.is_file():
                self._serve_file(target, cache="public, max-age=3600")
                return
            self._send_json({"error": "Not found"}, 404)
            return

        if path == "/api/config":
            cfg = load_config()
            env_key = os.environ.get("OPENROUTER_API_KEY", "").strip()
            effective = cfg.get("api_key", "").strip() or env_key
            env_gkey = (os.environ.get("GEMINI_API_KEY", "") or os.environ.get("GOOGLE_API_KEY", "")).strip()
            effective_g = cfg.get("gemini_api_key", "").strip() or env_gkey
            self._send_json(
                {
                    "has_api_key": bool(effective),
                    "api_key_masked": mask_api_key(effective),
                    "api_key_source": "config" if cfg.get("api_key", "").strip() else ("env" if env_key else "none"),
                    "has_gemini_api_key": bool(effective_g),
                    "gemini_api_key_masked": mask_api_key(effective_g),
                    "gemini_api_key_source": "config" if cfg.get("gemini_api_key", "").strip() else ("env" if env_gkey else "none"),
                    "local_image_dir": cfg.get("local_image_dir", ""),
                    "presets": cfg.get("presets", DEFAULT_PRESETS),
                    "enhancer_model": cfg.get("enhancer_model", "google/gemini-helium"),
                }
            )
            return

        if path == "/api/key-info":
            self._handle_key_info(query)
            return

        if path == "/api/gemini-key-info":
            self._handle_gemini_key_info()
            return

        if path == "/api/models":
            force_refresh = query.get("refresh", ["0"])[0] == "1"
            self._handle_models(force_refresh=force_refresh)
            return

        if path == "/api/gemini-models":
            force_refresh = query.get("refresh", ["0"])[0] == "1"
            self._handle_gemini_models(force_refresh=force_refresh)
            return

        if path == "/api/history":
            self._send_json({"items": load_history()})
            return

        if path == "/api/local-images":
            directory = query.get("dir", [""])[0].strip()
            if not directory:
                directory = load_config().get("local_image_dir", "")
            items = list_local_images(directory)
            self._send_json({"dir": directory, "exists": bool(directory and Path(directory).is_dir()), "items": items})
            return

        if path == "/api/local-thumb":
            file_path = query.get("path", [""])[0]
            self._handle_local_thumb(file_path)
            return

        if path == "/api/local-file":
            file_path = query.get("path", [""])[0]
            self._handle_local_file_as_data_uri(file_path)
            return

        self._send_json({"error": "Unknown endpoint"}, 404)

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        try:
            body = self._read_json_body()
        except Exception as exc:
            self._send_json({"error": f"Invalid JSON body: {exc}"}, 400)
            return

        if path == "/api/config":
            self._handle_save_config(body)
            return
        if path == "/api/generate":
            self._handle_generate(body)
            return
        if path == "/api/enhance-prompt":
            self._handle_enhance_prompt(body)
            return
        if path == "/api/key-info":
            self._handle_key_info({}, body.get("api_key"))
            return
        if path == "/api/gemini-key-info":
            self._handle_gemini_key_info(body.get("gemini_api_key"))
            return

        self._send_json({"error": "Unknown endpoint"}, 404)

    def do_DELETE(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path.startswith("/api/history/"):
            run_id = path[len("/api/history/"):].strip("/")
            if not re.fullmatch(r"[A-Za-z0-9_\-]+", run_id):
                self._send_json({"error": "Invalid run ID"}, 400)
                return
            target = (OUTPUTS_DIR / run_id).resolve()
            if OUTPUTS_DIR.resolve() not in target.parents or not target.is_dir():
                self._send_json({"error": "Run not found"}, 404)
                return
            shutil.rmtree(target, ignore_errors=True)
            self._send_json({"deleted": run_id})
            return
        self._send_json({"error": "Unknown endpoint"}, 404)

    def _serve_file(self, file_path: Path, cache: str = "no-store") -> None:
        mime, _ = mimetypes.guess_type(str(file_path))
        if not mime:
            mime = "application/octet-stream"
        if mime.startswith("text/") or mime in ("application/javascript", "application/json"):
            mime += "; charset=utf-8"
        data = file_path.read_bytes()
        self._send_bytes(data, mime, 200, cache=cache)

    def _handle_save_config(self, body: dict[str, Any]) -> None:
        cfg = load_config()
        if "api_key" in body:
            cfg["api_key"] = str(body["api_key"] or "").strip()
        if "gemini_api_key" in body:
            cfg["gemini_api_key"] = str(body["gemini_api_key"] or "").strip()
            _gemini_models_cache["fetched_at"] = 0.0
            _gemini_models_cache["data"] = None
        if "local_image_dir" in body:
            cfg["local_image_dir"] = str(body["local_image_dir"] or "").strip()
        if "presets" in body and isinstance(body["presets"], list):
            cfg["presets"] = body["presets"]
        if "enhancer_model" in body and isinstance(body["enhancer_model"], str):
            cfg["enhancer_model"] = body["enhancer_model"].strip() or "google/gemini-helium"
        save_config(cfg)
        effective = resolve_api_key()
        effective_g = resolve_gemini_api_key()
        self._send_json(
            {
                "ok": True,
                "has_api_key": bool(effective),
                "api_key_masked": mask_api_key(effective),
                "has_gemini_api_key": bool(effective_g),
                "gemini_api_key_masked": mask_api_key(effective_g),
                "local_image_dir": cfg.get("local_image_dir", ""),
                "presets": cfg.get("presets", DEFAULT_PRESETS),
                "enhancer_model": cfg.get("enhancer_model", "google/gemini-helium"),
            }
        )

    def _fetch_gemini_image_models_live(self, api_key: str) -> list[dict[str, Any]]:
        with httpx.Client(timeout=15.0) as client:
            resp = client.get(
                f"{GEMINI_API_BASE}/models?pageSize=200",
                headers={"x-goog-api-key": api_key},
            )
        if resp.status_code >= 400:
            raise RuntimeError(f"HTTP {resp.status_code}: {resp.text[:300]}")
        raw = resp.json()
        defaults_by_id = {m["id"]: m for m in DEFAULT_GEMINI_MODELS}
        found: list[dict[str, Any]] = []
        for m in raw.get("models", []):
            full_name = str(m.get("name") or "")
            mid = full_name.split("/")[-1]
            disp = str(m.get("displayName") or mid)
            methods = m.get("supportedGenerationMethods") or []
            low = f"{mid} {disp}".lower()
            is_img = ("image" in low or "nano-banana" in low or "banana" in low) and "embed" not in low
            if is_img and ("generateContent" in methods):
                base = dict(defaults_by_id.get(mid, {}))
                found.append(
                    {
                        "id": mid,
                        "name": base.get("name") or f"{disp} (Gemini API)",
                        "created": base.get("created", 0),
                        "created_date": base.get("created_date", ""),
                        "provider_name": "Google Gemini API",
                        "resolutions": base.get("resolutions") or GEMINI_RESOLUTIONS,
                        "aspect_ratios": base.get("aspect_ratios") or GEMINI_ASPECT_RATIOS,
                        "output_formats": ["png", "jpeg", "webp"],
                        "max_references": base.get("max_references", 14),
                        "pricing": [],
                        "price_label": base.get("price_label") or "Gemini公式クレジット消費",
                        "price_detail": base.get("price_detail") or f"Google Gemini API から直接取得 (ID: {mid})",
                        "sort_price": base.get("sort_price"),
                    }
                )
        found.sort(key=lambda x: (-(x["created"] or 0), x["name"]))
        return found

    def _handle_gemini_key_info(self, override_key: str | None = None) -> None:
        api_key = resolve_gemini_api_key(override_key)
        if not api_key:
            self._send_json({"ok": False, "error": "Gemini APIキーが未設定です。"}, 400)
            return
        try:
            models = self._fetch_gemini_image_models_live(api_key)
            if models:
                payload = {"models": models, "source": "gemini", "fetched_at": time.time()}
                _gemini_models_cache["fetched_at"] = payload["fetched_at"]
                _gemini_models_cache["data"] = payload
            self._send_json({"ok": True, "image_model_count": len(models), "models": models})
        except Exception as exc:
            self._send_json({"ok": False, "error": str(exc)}, 400)

    def _handle_gemini_models(self, force_refresh: bool = False) -> None:
        now = time.time()
        if not force_refresh and _gemini_models_cache["data"] and now - _gemini_models_cache["fetched_at"] < 1800:
            self._send_json(_gemini_models_cache["data"])
            return
        api_key = resolve_gemini_api_key()
        if api_key:
            try:
                live = self._fetch_gemini_image_models_live(api_key)
                if live:
                    payload = {"models": live, "source": "gemini", "fetched_at": now}
                    _gemini_models_cache["fetched_at"] = now
                    _gemini_models_cache["data"] = payload
                    self._send_json(payload)
                    return
            except Exception:
                pass
        self._send_json({"models": DEFAULT_GEMINI_MODELS, "source": "fallback", "fetched_at": now})

    def _handle_key_info(self, query: dict[str, list[str]], override_key: str | None = None) -> None:
        api_key = resolve_api_key(override_key)
        if not api_key:
            self._send_json({"ok": False, "error": "OpenRouter APIキーが未設定です。"}, 400)
            return
        try:
            with httpx.Client(timeout=15.0) as client:
                resp = client.get(
                    OPENROUTER_KEY_URL,
                    headers={"Authorization": f"Bearer {api_key}"},
                )
            data = resp.json()
            if resp.status_code >= 400:
                self._send_json({"ok": False, "error": data.get("error", data), "status": resp.status_code}, resp.status_code)
                return
            self._send_json({"ok": True, "info": data.get("data", data)})
        except Exception as exc:
            self._send_json({"ok": False, "error": str(exc)}, 502)

    def _handle_models(self, force_refresh: bool = False) -> None:
        now = time.time()
        if not force_refresh and _models_cache["data"] and now - _models_cache["fetched_at"] < 3600:
            self._send_json(_models_cache["data"])
            return
        if not force_refresh and MODELS_CACHE_FILE.is_file():
            try:
                disk = json.loads(MODELS_CACHE_FILE.read_text(encoding="utf-8"))
                if isinstance(disk, dict) and now - float(disk.get("fetched_at", 0)) < 21600 and disk.get("models"):
                    _models_cache["fetched_at"] = float(disk["fetched_at"])
                    _models_cache["data"] = disk
                    self._send_json(disk)
                    return
            except Exception:
                pass

        fallback = {
            "models": [
                {
                    "id": "meta/muse-image-2",
                    "name": "Meta: Muse Image 2",
                    "created": 1797460676,
                    "created_date": "2026-12-16",
                    "provider_name": "Meta",
                    "resolutions": MUSE_IMAGE_2_RESOLUTIONS,
                    "aspect_ratios": MUSE_IMAGE_2_ASPECT_RATIOS,
                    "output_formats": ["png", "jpeg", "webp"],
                    "max_references": 10,
                    "pricing": [{"billable": "output_image", "unit": "image", "cost_usd": 0.01}],
                    "price_label": "$0.01/枚",
                    "price_detail": "出力画像 標準: $0.01",
                    "sort_price": 0.01,
                },
                {
                    "id": "meta/muse-image",
                    "name": "Meta: Muse Image",
                    "created": 1787764532,
                    "created_date": "2026-08-26",
                    "provider_name": "Meta",
                    "resolutions": [],
                    "aspect_ratios": MUSE_IMAGE_2_ASPECT_RATIOS,
                    "output_formats": ["png", "jpeg", "webp"],
                    "max_references": 10,
                    "pricing": [],
                    "price_label": "価格情報なし",
                    "price_detail": "",
                    "sort_price": None,
                },
            ],
            "source": "fallback",
            "fetched_at": now,
        }
        try:
            with httpx.Client(timeout=12.0) as client:
                resp = client.get(OPENROUTER_MODELS_URL)
                resp.raise_for_status()
                raw = resp.json()

            candidates = []
            for m in raw.get("data", []):
                mid = m.get("id", "")
                arch = m.get("architecture") or {}
                out_mods = [str(x).lower() for x in (arch.get("output_modalities") or [])]
                if "video" in out_mods or (out_mods and "image" not in out_mods):
                    continue
                sp = m.get("supported_parameters") or {}
                refs = sp.get("input_references") or {}
                max_refs = refs.get("max", 0) if isinstance(refs, dict) else 0
                if mid.startswith("meta/muse") or max_refs > 0:
                    candidates.append((m, sp, max_refs))

            pricing_map: dict[str, tuple[list[dict[str, Any]], str]] = {}
            with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
                for mid, pr, pname in pool.map(_fetch_endpoint_pricing, [c[0]["id"] for c in candidates]):
                    pricing_map[mid] = (pr, pname)

            models = []
            for m, sp, max_refs in candidates:
                mid = m.get("id", "")
                created = int(m.get("created") or 0)
                created_date = datetime.fromtimestamp(created).strftime("%Y-%m-%d") if created > 0 else ""
                pr, pname = pricing_map.get(mid, ([], ""))
                price_label, sort_price, price_detail = summarize_pricing(pr)
                models.append(
                    {
                        "id": mid,
                        "name": m.get("name", mid),
                        "created": created,
                        "created_date": created_date,
                        "provider_name": pname,
                        "resolutions": (sp.get("resolution") or {}).get("values", []),
                        "aspect_ratios": (sp.get("aspect_ratio") or {}).get("values", []),
                        "output_formats": (sp.get("output_format") or {}).get("values", ["png", "jpeg", "webp"]),
                        "max_references": max_refs,
                        "pricing": pr,
                        "price_label": price_label,
                        "price_detail": price_detail,
                        "sort_price": sort_price,
                    }
                )
            models.sort(key=lambda x: (0 if x["id"] == "meta/muse-image-2" else (1 if x["id"] == "meta/muse-image" else 2), -(x["created"] or 0), x["id"]))
            payload = {"models": models or fallback["models"], "source": "openrouter", "fetched_at": now}
            _models_cache["fetched_at"] = now
            _models_cache["data"] = payload
            try:
                MODELS_CACHE_FILE.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
            except Exception:
                pass
            self._send_json(payload)
        except Exception:
            self._send_json(fallback)

    def _handle_local_thumb(self, file_path: str) -> None:
        p = Path(file_path)
        if not file_path or not p.is_file() or p.suffix.lower() not in IMAGE_EXTENSIONS:
            self._send_json({"error": "Image not found"}, 404)
            return
        try:
            with Image.open(p) as img:
                img.thumbnail((280, 280), Image.Resampling.LANCZOS)
                work = img.convert("RGB")
                buf = io.BytesIO()
                work.save(buf, format="JPEG", quality=82)
            self._send_bytes(buf.getvalue(), "image/jpeg", 200, cache="public, max-age=600")
        except Exception as exc:
            self._send_json({"error": str(exc)}, 500)

    def _handle_local_file_as_data_uri(self, file_path: str) -> None:
        p = Path(file_path)
        if not file_path or not p.is_file() or p.suffix.lower() not in IMAGE_EXTENSIONS:
            self._send_json({"error": "Image not found"}, 404)
            return
        try:
            raw = p.read_bytes()
            data_uri, w, h, _, _ = prepare_reference_image(raw, max_side=1536)
            self._send_json(
                {
                    "name": p.name,
                    "path": str(p),
                    "width": w,
                    "height": h,
                    "recommended_aspect_ratio": closest_aspect_ratio(w, h),
                    "data_uri": data_uri,
                }
            )
        except Exception as exc:
            self._send_json({"error": str(exc)}, 500)

    def _handle_enhance_prompt(self, body: dict[str, Any]) -> None:
        api_key = resolve_api_key(body.get("api_key"))
        if not api_key:
            self._send_json({"error": "OpenRouter APIキーを設定してください。"}, 400)
            return

        script_text = str(body.get("script", "")).strip()
        scene_text = str(body.get("scene", "")).strip()
        if not script_text and not scene_text:
            self._send_json({"error": "指示書スクリプトまたはシーン指示を入力してください。"}, 400)
            return

        model = str(body.get("model") or load_config().get("enhancer_model") or "google/gemini-helium").strip()
        system_prompt = (
            "You are an expert prompt engineer for Meta Muse Image 2 (image editing and reference-guided scene generation).\n"
            "Given a Japanese or English character consistency script and a new scene instruction for an AI character chat, "
            "rewrite them into ONE clear, natural, vivid English image-editing instruction for Muse Image 2.\n"
            "Rules:\n"
            "- Explicitly state what must be preserved from the reference image(s) (character identity, face, eyes, hair, art style, lineart/shading).\n"
            "- Vividly describe the requested new scene: pose, facial expression, gaze, outfit (keep original unless changed), background, lighting, and camera framing.\n"
            "- Avoid tag soup; use natural plain-language sentences that Muse Image 2 excels at.\n"
            "- Output ONLY the final English prompt text, with no markdown fences or commentary."
        )
        user_msg = f"[Base Instruction Script]\n{script_text}\n\n[New Scene Instruction]\n{scene_text}"

        started = time.perf_counter()
        try:
            with httpx.Client(timeout=45.0) as client:
                resp = client.post(
                    OPENROUTER_CHAT_URL,
                    headers={
                        "Authorization": f"Bearer {api_key}",
                        "Content-Type": "application/json",
                        "HTTP-Referer": "http://127.0.0.1:8766",
                        "X-Title": "LunarTerminal Muse Image 2 Tester",
                    },
                    json={
                        "model": model,
                        "messages": [
                            {"role": "system", "content": system_prompt},
                            {"role": "user", "content": user_msg},
                        ],
                        "temperature": 0.4,
                    },
                )
            data = resp.json()
            if resp.status_code >= 400:
                self._send_json({"error": data.get("error", data)}, resp.status_code)
                return
            content = (
                data.get("choices", [{}])[0]
                .get("message", {})
                .get("content", "")
                .strip()
            )
            elapsed = round(time.perf_counter() - started, 2)
            self._send_json({"prompt": content, "model": model, "elapsed_seconds": elapsed})
        except Exception as exc:
            self._send_json({"error": str(exc)}, 502)

    def _handle_generate(self, body: dict[str, Any]) -> None:
        api_provider = str(body.get("api_provider") or "openrouter").strip().lower()
        if api_provider == "gemini":
            self._handle_generate_gemini(body)
            return

        api_key = resolve_api_key(body.get("api_key"))
        if not api_key:
            self._send_json({"error": "OpenRouter APIキーを設定してください。"}, 400)
            return

        prompt = str(body.get("prompt", "")).strip()
        if not prompt:
            self._send_json({"error": "プロンプトが空です。"}, 400)
            return

        model = str(body.get("model") or "meta/muse-image-2").strip()
        resolution = str(body.get("resolution") or "").strip()
        aspect_ratio = str(body.get("aspect_ratio") or "auto").strip()
        output_format = str(body.get("output_format") or "png").strip().lower()
        n = max(1, min(4, int(body.get("n") or 1)))
        max_ref_side = int(body.get("max_ref_side") or 1536)

        raw_refs = body.get("references") or []
        if len(raw_refs) > 10:
            self._send_json({"error": "参照画像は最大10枚までです。"}, 400)
            return

        ensure_dirs()
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        run_id = f"{ts}_{uuid.uuid4().hex[:6]}"
        run_dir = OUTPUTS_DIR / run_id
        run_dir.mkdir(parents=True, exist_ok=True)

        input_references: list[dict[str, Any]] = []
        saved_refs: list[dict[str, Any]] = []
        first_ref_size: tuple[int, int] | None = None

        try:
            for idx, ref in enumerate(raw_refs):
                name = str(ref.get("name") or f"ref_{idx + 1}.png")
                data_uri = ref.get("data_uri")
                local_path = ref.get("path")
                if data_uri:
                    raw_bytes, _ = decode_data_uri(data_uri)
                elif local_path and Path(local_path).is_file():
                    raw_bytes = Path(local_path).read_bytes()
                else:
                    continue

                prepared_uri, orig_w, orig_h, saved_bytes, ext = prepare_reference_image(
                    raw_bytes, max_side=max_ref_side
                )
                if first_ref_size is None:
                    first_ref_size = (orig_w, orig_h)

                ref_filename = f"ref_{idx + 1}{ext}"
                (run_dir / ref_filename).write_bytes(saved_bytes)
                saved_refs.append(
                    {
                        "name": name,
                        "url": f"/outputs/{run_id}/{ref_filename}",
                        "width": orig_w,
                        "height": orig_h,
                    }
                )
                input_references.append(
                    {
                        "type": "image_url",
                        "image_url": {"url": prepared_uri},
                    }
                )
        except Exception as exc:
            shutil.rmtree(run_dir, ignore_errors=True)
            self._send_json({"error": f"参照画像の読み込みに失敗しました: {exc}"}, 400)
            return

        resolved_aspect = aspect_ratio
        if aspect_ratio == "auto":
            if first_ref_size:
                resolved_aspect = closest_aspect_ratio(first_ref_size[0], first_ref_size[1])
            else:
                resolved_aspect = "1:1"

        payload: dict[str, Any] = {
            "model": model,
            "prompt": prompt,
            "n": n,
            "response_format": "b64_json",
        }
        if resolved_aspect and resolved_aspect != "none":
            payload["aspect_ratio"] = resolved_aspect
        if resolution and resolution != "auto" and model != "meta/muse-image":
            payload["resolution"] = resolution
        if output_format in ("png", "jpeg", "webp"):
            payload["output_format"] = output_format
        if input_references:
            payload["input_references"] = input_references

        debug_request = {
            **payload,
            "input_references": [
                {"type": "image_url", "image_url": {"url": f"<base64 data URI #{i+1} ({len(r['image_url']['url'])} chars)>"}}
                for i, r in enumerate(input_references)
            ],
        }

        started = time.perf_counter()
        try:
            with httpx.Client(timeout=180.0) as client:
                resp = client.post(
                    OPENROUTER_IMAGES_URL,
                    headers={
                        "Authorization": f"Bearer {api_key}",
                        "Content-Type": "application/json",
                        "HTTP-Referer": "http://127.0.0.1:8766",
                        "X-Title": "LunarTerminal Muse Image 2 Tester",
                    },
                    json=payload,
                )
            elapsed = round(time.perf_counter() - started, 2)
            try:
                api_json = resp.json()
            except Exception:
                shutil.rmtree(run_dir, ignore_errors=True)
                self._send_json(
                    {
                        "error": f"OpenRouter API が非JSONレスポンスを返しました (HTTP {resp.status_code})",
                        "raw": resp.text[:1000],
                        "elapsed_seconds": elapsed,
                        "debug_request": debug_request,
                    },
                    502,
                )
                return

            if resp.status_code >= 400:
                shutil.rmtree(run_dir, ignore_errors=True)
                self._send_json(
                    {
                        "error": api_json.get("error", api_json),
                        "status": resp.status_code,
                        "elapsed_seconds": elapsed,
                        "debug_request": debug_request,
                    },
                    resp.status_code,
                )
                return

            items = api_json.get("data") or []
            if not items:
                shutil.rmtree(run_dir, ignore_errors=True)
                self._send_json(
                    {
                        "error": "レスポンスに画像データが含まれていませんでした。",
                        "raw": api_json,
                        "elapsed_seconds": elapsed,
                        "debug_request": debug_request,
                    },
                    502,
                )
                return

            outputs: list[dict[str, Any]] = []
            with httpx.Client(timeout=60.0) as dl_client:
                for idx, item in enumerate(items):
                    img_bytes: bytes | None = None
                    media_type = item.get("media_type") or f"image/{output_format}"
                    if item.get("b64_json"):
                        b64_str = item["b64_json"]
                        if b64_str.startswith("data:"):
                            img_bytes, media_type = decode_data_uri(b64_str)
                        else:
                            img_bytes = base64.b64decode(b64_str)
                    elif item.get("url"):
                        dl_resp = dl_client.get(item["url"])
                        dl_resp.raise_for_status()
                        img_bytes = dl_resp.content
                        if dl_resp.headers.get("content-type"):
                            media_type = dl_resp.headers["content-type"].split(";")[0]

                    if not img_bytes:
                        continue

                    ext = ".png"
                    if "jpeg" in media_type or "jpg" in media_type:
                        ext = ".jpg"
                    elif "webp" in media_type:
                        ext = ".webp"

                    out_name = f"out_{idx + 1}{ext}"
                    out_path = run_dir / out_name
                    out_path.write_bytes(img_bytes)

                    w, h = 0, 0
                    try:
                        with Image.open(io.BytesIO(img_bytes)) as im:
                            w, h = im.size
                    except Exception:
                        pass

                    outputs.append(
                        {
                            "name": out_name,
                            "url": f"/outputs/{run_id}/{out_name}",
                            "path": str(out_path),
                            "width": w,
                            "height": h,
                            "size_bytes": len(img_bytes),
                            "media_type": media_type,
                        }
                    )

            usage = api_json.get("usage") or {}
            debug_response = {
                k: v for k, v in api_json.items() if k != "data"
            }
            debug_response["data_count"] = len(items)

            meta = {
                "id": run_id,
                "api_provider": "openrouter",
                "created_at": datetime.now().isoformat(timespec="seconds"),
                "model": model,
                "prompt": prompt,
                "script": str(body.get("script") or ""),
                "scene": str(body.get("scene") or ""),
                "resolution": resolution,
                "aspect_ratio": resolved_aspect,
                "output_format": output_format,
                "n": n,
                "elapsed_seconds": elapsed,
                "usage": usage,
                "cost": usage.get("cost"),
                "references": saved_refs,
                "outputs": outputs,
                "debug_request": debug_request,
                "debug_response": debug_response,
            }
            (run_dir / "meta.json").write_text(
                json.dumps(meta, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            self._send_json(meta, 200)
        except Exception as exc:
            shutil.rmtree(run_dir, ignore_errors=True)
            self._send_json(
                {
                    "error": f"生成リクエスト中にエラーが発生しました: {exc}",
                    "debug_request": debug_request,
                },
                502,
            )

    def _handle_generate_gemini(self, body: dict[str, Any]) -> None:
        api_key = resolve_gemini_api_key(body.get("gemini_api_key"))
        if not api_key:
            self._send_json({"error": "Gemini APIキーを設定してください。"}, 400)
            return

        prompt = str(body.get("prompt", "")).strip()
        if not prompt:
            self._send_json({"error": "プロンプトが空です。"}, 400)
            return

        model = str(body.get("model") or "gemini-nano-banana-3").strip()
        resolution = str(body.get("resolution") or "").strip()
        aspect_ratio = str(body.get("aspect_ratio") or "auto").strip()
        output_format = str(body.get("output_format") or "png").strip().lower()
        n = max(1, min(4, int(body.get("n") or 1)))
        max_ref_side = int(body.get("max_ref_side") or 1536)

        raw_refs = body.get("references") or []
        if len(raw_refs) > 14:
            self._send_json({"error": "参照画像は最大14枚までです。"}, 400)
            return

        ensure_dirs()
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        run_id = f"{ts}_{uuid.uuid4().hex[:6]}"
        run_dir = OUTPUTS_DIR / run_id
        run_dir.mkdir(parents=True, exist_ok=True)

        content_parts: list[dict[str, Any]] = []
        debug_parts: list[dict[str, Any]] = []
        saved_refs: list[dict[str, Any]] = []
        first_ref_size: tuple[int, int] | None = None

        try:
            for idx, ref in enumerate(raw_refs):
                name = str(ref.get("name") or f"ref_{idx + 1}.png")
                data_uri = ref.get("data_uri")
                local_path = ref.get("path")
                if data_uri:
                    raw_bytes, _ = decode_data_uri(data_uri)
                elif local_path and Path(local_path).is_file():
                    raw_bytes = Path(local_path).read_bytes()
                else:
                    continue

                prepared_uri, orig_w, orig_h, saved_bytes, ext = prepare_reference_image(
                    raw_bytes, max_side=max_ref_side
                )
                if first_ref_size is None:
                    first_ref_size = (orig_w, orig_h)

                ref_filename = f"ref_{idx + 1}{ext}"
                (run_dir / ref_filename).write_bytes(saved_bytes)
                saved_refs.append(
                    {
                        "name": name,
                        "url": f"/outputs/{run_id}/{ref_filename}",
                        "width": orig_w,
                        "height": orig_h,
                    }
                )
                mime_type = "image/png" if ext == ".png" else "image/jpeg"
                b64_data = base64.b64encode(saved_bytes).decode("ascii")
                content_parts.append({"inlineData": {"mimeType": mime_type, "data": b64_data}})
                debug_parts.append({"inlineData": {"mimeType": mime_type, "data": f"<base64 #{idx+1} ({len(b64_data)} chars)>"}})
        except Exception as exc:
            shutil.rmtree(run_dir, ignore_errors=True)
            self._send_json({"error": f"参照画像の読み込みに失敗しました: {exc}"}, 400)
            return

        content_parts.append({"text": prompt})
        debug_parts.append({"text": prompt})

        resolved_aspect = aspect_ratio
        if aspect_ratio == "auto":
            if first_ref_size:
                resolved_aspect = closest_aspect_ratio(first_ref_size[0], first_ref_size[1], GEMINI_ASPECT_RATIOS)
            else:
                resolved_aspect = "1:1"

        image_config: dict[str, Any] = {}
        if resolved_aspect in GEMINI_ASPECT_RATIOS:
            image_config["aspectRatio"] = resolved_aspect
        if resolution in GEMINI_RESOLUTIONS and model != "gemini-2.5-flash-image":
            image_config["imageSize"] = resolution

        gen_config: dict[str, Any] = {"responseModalities": ["IMAGE", "TEXT"]}
        if image_config:
            gen_config["imageConfig"] = image_config

        payload = {
            "contents": [{"role": "user", "parts": content_parts}],
            "generationConfig": gen_config,
        }
        debug_request = {
            "endpoint": f"{GEMINI_API_BASE}/models/{model}:generateContent",
            "contents": [{"role": "user", "parts": debug_parts}],
            "generationConfig": gen_config,
            "n": n,
        }

        outputs: list[dict[str, Any]] = []
        last_usage: dict[str, Any] = {}
        text_notes: list[str] = []
        started = time.perf_counter()

        try:
            with httpx.Client(timeout=180.0) as client:
                for call_idx in range(n):
                    resp = client.post(
                        f"{GEMINI_API_BASE}/models/{model}:generateContent",
                        headers={
                            "x-goog-api-key": api_key,
                            "Content-Type": "application/json",
                        },
                        json=payload,
                    )
                    try:
                        api_json = resp.json()
                    except Exception:
                        shutil.rmtree(run_dir, ignore_errors=True)
                        self._send_json(
                            {
                                "error": f"Gemini API が非JSONレスポンスを返しました (HTTP {resp.status_code})",
                                "raw": resp.text[:1000],
                                "elapsed_seconds": round(time.perf_counter() - started, 2),
                                "debug_request": debug_request,
                            },
                            502,
                        )
                        return

                    if resp.status_code >= 400:
                        if not outputs:
                            shutil.rmtree(run_dir, ignore_errors=True)
                            self._send_json(
                                {
                                    "error": api_json.get("error", api_json),
                                    "status": resp.status_code,
                                    "elapsed_seconds": round(time.perf_counter() - started, 2),
                                    "debug_request": debug_request,
                                },
                                resp.status_code,
                            )
                            return
                        break

                    last_usage = api_json.get("usageMetadata") or last_usage
                    candidates = api_json.get("candidates") or []
                    found_img = False
                    for cand in candidates:
                        parts = (cand.get("content") or {}).get("parts") or []
                        for part in parts:
                            if part.get("text"):
                                text_notes.append(str(part["text"]))
                            inline = part.get("inlineData") or part.get("inline_data")
                            if inline and inline.get("data"):
                                found_img = True
                                media_type = inline.get("mimeType") or inline.get("mime_type") or "image/png"
                                img_bytes = base64.b64decode(inline["data"])
                                ext = ".png"
                                if "jpeg" in media_type or "jpg" in media_type:
                                    ext = ".jpg"
                                elif "webp" in media_type:
                                    ext = ".webp"
                                out_name = f"out_{len(outputs) + 1}{ext}"
                                out_path = run_dir / out_name
                                out_path.write_bytes(img_bytes)
                                w, h = 0, 0
                                try:
                                    with Image.open(io.BytesIO(img_bytes)) as im:
                                        w, h = im.size
                                except Exception:
                                    pass
                                outputs.append(
                                    {
                                        "name": out_name,
                                        "url": f"/outputs/{run_id}/{out_name}",
                                        "path": str(out_path),
                                        "width": w,
                                        "height": h,
                                        "size_bytes": len(img_bytes),
                                        "media_type": media_type,
                                    }
                                )
                    if not found_img and not outputs:
                        block_reason = (api_json.get("promptFeedback") or {}).get("blockReason")
                        finish_reason = (candidates[0].get("finishReason") if candidates else None)
                        shutil.rmtree(run_dir, ignore_errors=True)
                        self._send_json(
                            {
                                "error": {
                                    "message": "Gemini API が画像を返しませんでした。",
                                    "blockReason": block_reason,
                                    "finishReason": finish_reason,
                                    "text": "\n".join(text_notes)[:500],
                                },
                                "elapsed_seconds": round(time.perf_counter() - started, 2),
                                "debug_request": debug_request,
                            },
                            400,
                        )
                        return

            elapsed = round(time.perf_counter() - started, 2)
            meta = {
                "id": run_id,
                "api_provider": "gemini",
                "created_at": datetime.now().isoformat(timespec="seconds"),
                "model": model,
                "prompt": prompt,
                "script": str(body.get("script") or ""),
                "scene": str(body.get("scene") or ""),
                "resolution": resolution,
                "aspect_ratio": resolved_aspect,
                "output_format": output_format,
                "n": n,
                "elapsed_seconds": elapsed,
                "usage": last_usage,
                "cost": None,
                "references": saved_refs,
                "outputs": outputs,
                "debug_request": debug_request,
                "debug_response": {
                    "usageMetadata": last_usage,
                    "text": "\n".join(text_notes)[:500] if text_notes else "",
                    "data_count": len(outputs),
                },
            }
            (run_dir / "meta.json").write_text(
                json.dumps(meta, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            self._send_json(meta, 200)
        except Exception as exc:
            shutil.rmtree(run_dir, ignore_errors=True)
            self._send_json(
                {
                    "error": f"Gemini 生成リクエスト中にエラーが発生しました: {exc}",
                    "debug_request": debug_request,
                },
                502,
            )


def main() -> None:
    parser = argparse.ArgumentParser(description="LunarTerminal Muse Image 2 Tester")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=8766, help="Bind port (default: 8766)")
    args = parser.parse_args()

    ensure_dirs()
    server = ThreadingHTTPServer((args.host, args.port), MuseTesterHandler)
    print(f"LunarTerminal Muse Image 2 Tester running at http://{args.host}:{args.port}/")
    print(f"Outputs saved to: {OUTPUTS_DIR}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down...")
        server.server_close()


if __name__ == "__main__":
    main()
