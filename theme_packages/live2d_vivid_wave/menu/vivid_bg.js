/* VIVID WAVE 45-degree diagonal stripes, floating symbols, hexagons & cyan tech lines background */
(function (global) {
  "use strict";

  class VividWaveBackground {
    constructor(canvas) {
      this.canvas = canvas;
      this.ctx = canvas.getContext("2d", { alpha: false });
      this.rafId = 0;
      this.running = false;
      this.lastTs = 0;
      this.phase = 0;
      this.tone = "dark"; // "dark" | "light"
      this.intensity = 1.0;
      this.width = 0;
      this.height = 0;
      this.dpr = 1;
      this.icons = this._createIcons(16);
      this._boundResize = () => this.resize();
      this._boundTick = (ts) => this._tick(ts);
      window.addEventListener("resize", this._boundResize);
      this.resize();
    }

    _createIcons(count) {
      const kinds = ["hex", "plus", "diamond", "star", "s_badge"];
      const list = [];
      for (let i = 0; i < count; i++) {
        list.push({
          x: Math.random(),
          y: Math.random(),
          size: 10 + Math.random() * 18,
          speedY: 0.014 + Math.random() * 0.026,
          speedX: (Math.random() - 0.5) * 0.012,
          rot: Math.random() * Math.PI * 2,
          rotSpeed: (Math.random() - 0.5) * 0.9,
          kind: kinds[i % kinds.length],
          cyan: i % 4 === 0,
        });
      }
      return list;
    }

    setTone(tone) {
      this.tone = tone === "light" ? "light" : "dark";
    }

    setIntensity(percent) {
      this.intensity = Math.max(0.3, Math.min(1.6, Number(percent || 100) / 100));
    }

    resize() {
      this.dpr = Math.min(window.devicePixelRatio || 1, 2);
      this.width = window.innerWidth || 360;
      this.height = window.innerHeight || 720;
      this.canvas.width = Math.max(1, Math.floor(this.width * this.dpr));
      this.canvas.height = Math.max(1, Math.floor(this.height * this.dpr));
      this.canvas.style.width = `${this.width}px`;
      this.canvas.style.height = `${this.height}px`;
      this.ctx.setTransform(this.dpr, 0, 0, this.dpr, 0, 0);
    }

    start() {
      if (this.running) return;
      this.running = true;
      this.lastTs = performance.now();
      this.rafId = requestAnimationFrame(this._boundTick);
    }

    stop() {
      this.running = false;
      if (this.rafId) {
        cancelAnimationFrame(this.rafId);
        this.rafId = 0;
      }
    }

    _tick(ts) {
      if (!this.running) return;
      const dt = Math.min(0.05, Math.max(0.004, (ts - this.lastTs) / 1000));
      this.lastTs = ts;
      this.phase += dt;
      this._draw(dt);
      this.rafId = requestAnimationFrame(this._boundTick);
    }

    _draw(dt) {
      const ctx = this.ctx;
      const w = this.width;
      const h = this.height;
      const isLight = this.tone === "light";

      // 1. Base background (#0b0b0b dark / #f7f7f7 light)
      ctx.fillStyle = isLight ? "#f7f7f7" : "#0b0b0b";
      ctx.fillRect(0, 0, w, h);

      // 2. Subtle 45-degree diagonal stripes
      ctx.save();
      ctx.translate(w * 0.5, h * 0.5);
      ctx.rotate(-Math.PI / 4);
      const diag = Math.hypot(w, h) * 1.3;
      const sw = 34;
      const shift = (this.phase * 22 * this.intensity) % (sw * 2);
      ctx.fillStyle = isLight ? "rgba(255, 46, 134, 0.085)" : "rgba(255, 46, 134, 0.085)";
      for (let x = -diag - shift; x < diag; x += sw * 2) {
        ctx.fillRect(x, -diag, sw, diag * 2);
      }
      ctx.restore();

      // 3. Lower-right vivid magenta slash
      const grad = ctx.createLinearGradient(0, h * 0.4, w, h);
      if (isLight) {
        grad.addColorStop(0, "rgba(255, 46, 134, 0.22)");
        grad.addColorStop(1, "rgba(255, 122, 184, 0.34)");
      } else {
        grad.addColorStop(0, "rgba(192, 16, 96, 0.28)");
        grad.addColorStop(1, "rgba(255, 46, 134, 0.16)");
      }
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.moveTo(0, h * 0.68);
      ctx.lineTo(w, h * 0.42);
      ctx.lineTo(w, h);
      ctx.lineTo(0, h);
      ctx.closePath();
      ctx.fill();

      // 4. Angled VIVID WAVE background logo band
      ctx.save();
      ctx.translate(w * 0.5, h * 0.56);
      ctx.rotate((-24 * Math.PI) / 180);
      const bandW = diag;
      ctx.fillStyle = isLight ? "rgba(255, 46, 134, 0.14)" : "rgba(255, 46, 134, 0.15)";
      ctx.fillRect(-bandW * 0.5, -24, bandW, 48);
      ctx.fillStyle = "rgba(16, 192, 192, 0.55)";
      ctx.fillRect(-bandW * 0.5, 24, bandW, 3);
      ctx.fillStyle = isLight ? "rgba(192, 16, 96, 0.20)" : "rgba(255, 255, 255, 0.14)";
      ctx.font = "italic 900 28px 'Arial Black', sans-serif";
      const txt = "VIVID WAVE // SOUND VOLTEX // ";
      const tw = ctx.measureText(txt).width || 360;
      const offset = -((this.phase * 48 * this.intensity) % tw);
      for (let x = -bandW * 0.5 + offset; x < bandW * 0.5; x += tw) {
        ctx.fillText(txt, x, 10);
      }
      ctx.restore();

      // 5. Large NEMSYS Hexagon wireframe pulse behind character
      const pulse = 1 + Math.sin(this.phase * 2.1) * 0.03;
      this._drawHex(ctx, w * 0.5, h * 0.43, Math.min(w, h) * 0.34 * pulse, this.phase * 0.12, isLight ? "rgba(255, 46, 134, 0.28)" : "rgba(255, 46, 134, 0.32)", 2);
      this._drawHex(ctx, w * 0.5, h * 0.43, Math.min(w, h) * 0.28 / pulse, -this.phase * 0.18, "rgba(16, 192, 192, 0.34)", 1.5);

      // 6. Floating icons
      for (let i = 0; i < this.icons.length; i++) {
        const it = this.icons[i];
        it.y -= it.speedY * dt * this.intensity;
        it.x += it.speedX * dt;
        it.rot += it.rotSpeed * dt;
        if (it.y < -0.08) {
          it.y = 1.08;
          it.x = Math.random();
        }
        if (it.x < -0.08) it.x = 1.08;
        if (it.x > 1.08) it.x = -0.08;

        const px = it.x * w;
        const py = it.y * h;
        const col = it.cyan
          ? "rgba(16, 192, 192, 0.42)"
          : isLight
            ? "rgba(255, 46, 134, 0.36)"
            : "rgba(255, 122, 184, 0.34)";

        if (it.kind === "hex") {
          this._drawHex(ctx, px, py, it.size, it.rot, col, 1.8);
        } else if (it.kind === "plus") {
          ctx.save();
          ctx.translate(px, py);
          ctx.rotate(it.rot);
          ctx.fillStyle = col;
          const t = it.size * 0.28;
          ctx.fillRect(-it.size * 0.6, -t * 0.5, it.size * 1.2, t);
          ctx.fillRect(-t * 0.5, -it.size * 0.6, t, it.size * 1.2);
          ctx.restore();
        } else {
          ctx.save();
          ctx.translate(px, py);
          ctx.rotate(it.rot);
          ctx.strokeStyle = col;
          ctx.lineWidth = 1.8;
          ctx.beginPath();
          ctx.moveTo(0, -it.size * 0.65);
          ctx.lineTo(it.size * 0.65, 0);
          ctx.lineTo(0, it.size * 0.65);
          ctx.lineTo(-it.size * 0.65, 0);
          ctx.closePath();
          ctx.stroke();
          ctx.restore();
        }
      }
    }

    _drawHex(ctx, cx, cy, r, rot, strokeStyle, lineWidth) {
      ctx.save();
      ctx.translate(cx, cy);
      ctx.rotate(rot);
      ctx.strokeStyle = strokeStyle;
      ctx.lineWidth = lineWidth;
      ctx.beginPath();
      for (let i = 0; i < 6; i++) {
        const a = (i * Math.PI) / 3;
        const x = Math.cos(a) * r;
        const y = Math.sin(a) * r;
        if (i === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      }
      ctx.closePath();
      ctx.stroke();
      ctx.restore();
    }
  }

  global.VividWaveBackground = VividWaveBackground;
})(window);
