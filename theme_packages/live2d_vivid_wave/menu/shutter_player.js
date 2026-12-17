/* Lightweight WebView-side VIVID WAVE shutter player (shutter0 / shutter1 / shutter2 / shutter3) */
(function (global) {
  "use strict";

  class VividShutterPlayer {
    constructor(canvas) {
      this.canvas = canvas;
      this.ctx = canvas.getContext("2d");
      this.manifest = null;
      this.imageCache = new Map();
      this.playing = false;
      this.rafId = 0;
      this._loadManifest();
    }

    async _loadManifest() {
      try {
        const res = await fetch("./assets/shutter/shutter_manifest.json", { cache: "no-cache" });
        if (res.ok) {
          this.manifest = await res.json();
        }
      } catch (_) {
        this.manifest = null;
      }
    }

    _loadImage(relPath) {
      if (!relPath) return Promise.resolve(null);
      if (this.imageCache.has(relPath)) return Promise.resolve(this.imageCache.get(relPath));
      return new Promise((resolve) => {
        const img = new Image();
        img.onload = () => {
          this.imageCache.set(relPath, img);
          resolve(img);
        };
        img.onerror = () => resolve(null);
        img.src = `./${relPath}`;
      });
    }

    async play(animId, opts = {}) {
      if (this.playing) return;
      const spec = (this.manifest && this.manifest.animations && this.manifest.animations[animId]) || {
        style: animId === "shutter2" ? "light_chara" : animId === "shutter1" ? "dark_chara" : "pink_stripe",
        title: "VIVID WAVE",
        subtitle: "LOADING",
        image: animId === "shutter1" ? "assets/shutter/chara_dark.webp" : animId === "shutter2" ? "assets/shutter/chara_light.webp" : "",
      };
      const durationMs = Math.max(400, Number(opts.durationMs || 850));
      const img = await this._loadImage(spec.image);

      this.playing = true;
      this.canvas.classList.remove("hidden");
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const w = window.innerWidth || 360;
      const h = window.innerHeight || 720;
      this.canvas.width = Math.floor(w * dpr);
      this.canvas.height = Math.floor(h * dpr);
      this.ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

      const startTs = performance.now();
      return new Promise((resolve) => {
        const step = (ts) => {
          const elapsed = ts - startTs;
          const t = Math.min(1, elapsed / durationMs);
          this._renderFrame(w, h, spec, img, t);
          if (t < 1) {
            this.rafId = requestAnimationFrame(step);
          } else {
            this.playing = false;
            this.canvas.classList.add("hidden");
            this.ctx.clearRect(0, 0, w, h);
            resolve();
          }
        };
        this.rafId = requestAnimationFrame(step);
      });
    }

    _renderFrame(w, h, spec, img, t) {
      const ctx = this.ctx;
      const inT = Math.min(1, t / 0.25);
      const outT = t > 0.78 ? (t - 0.78) / 0.22 : 0;
      const alpha = (1 - outT * outT) * Math.min(1, inT * 1.4);

      ctx.clearRect(0, 0, w, h);
      ctx.save();
      ctx.globalAlpha = Math.max(0, Math.min(1, alpha));
      if (outT > 0) {
        ctx.translate(w * 0.22 * outT * outT, -h * 0.14 * outT * outT);
      }

      const isLight = spec.style === "light_chara";
      const isStripe = spec.style === "pink_stripe" || spec.style === "pink_wipe";

      ctx.fillStyle = isStripe ? "#ff2e86" : isLight ? "#f7f7f7" : "#0b0b0b";
      ctx.fillRect(0, 0, w, h);

      // 45-degree stripes
      ctx.save();
      ctx.translate(w * 0.5, h * 0.5);
      ctx.rotate(-Math.PI / 4);
      const diag = Math.hypot(w, h) * 1.4;
      const sw = 32;
      const shift = (t * 240) % (sw * 2);
      ctx.fillStyle = isStripe ? "rgba(192,16,96,0.45)" : isLight ? "rgba(255,46,134,0.16)" : "rgba(255,46,134,0.22)";
      for (let x = -diag - shift; x < diag; x += sw * 2) {
        ctx.fillRect(x, -diag, sw, diag * 2);
      }
      ctx.restore();

      if (!isStripe && img) {
        const scale = Math.max(w / img.width, (h * 0.9) / img.height);
        const dw = img.width * scale;
        const dh = img.height * scale;
        ctx.drawImage(img, (w - dw) * 0.5 + (1 - inT) * 40, (h - dh) * 0.35, dw, dh);
      }

      // Diagonal logo band
      ctx.save();
      ctx.translate(w * 0.5, h * 0.76);
      ctx.rotate((-24 * Math.PI) / 180);
      const bw = Math.hypot(w, h) * 1.4;
      ctx.fillStyle = isStripe ? "#111111" : "#ff2e86";
      ctx.fillRect(-bw * 0.5, -28, bw, 56);
      ctx.fillStyle = "#10c0c0";
      ctx.fillRect(-bw * 0.5, 28, bw, 5);
      ctx.fillStyle = "#ffffff";
      ctx.font = "italic 900 30px 'Arial Black', sans-serif";
      ctx.fillText(`${spec.title || "VIVID WAVE"}  //  ${spec.subtitle || "LOADING"}`, -w * 0.45 - t * 90, 10);
      ctx.restore();

      ctx.restore();
    }
  }

  global.VividShutterPlayer = VividShutterPlayer;
})(window);
