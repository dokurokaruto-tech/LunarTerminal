/*
 * VIVID WAVE Stage v1.0 — LunarTerminal Custom Menu Theme
 *
 * - Follows live2d_disco JS bridge (window.LunarMenu) & /live2d/... catalog architecture
 * - Vivid pink (#ff2e86) / cyan (#10c0c0) / dark & light high-contrast styling
 * - Graceful static illustration fallback when Live2D models are not yet downloaded
 * - Integrates shutter0..3 Web preview + native TransitionOverlayManager triggers
 */
(function () {
  "use strict";

  const LIVE2D_BASE = "https://lunar.local/live2d/";
  const bridge = window.LunarMenu || null;

  const els = {
    vividBg: document.getElementById("vividBg"),
    fallbackStage: document.getElementById("fallbackStage"),
    fallbackArt: document.getElementById("fallbackArt"),
    live2dCanvas: document.getElementById("live2dCanvas"),
    stageTapLayer: document.getElementById("stageTapLayer"),
    btnPrevChar: document.getElementById("btnPrevChar"),
    btnNextChar: document.getElementById("btnNextChar"),
    btnCharPicker: document.getElementById("btnCharPicker"),
    btnQuickAiChat: document.getElementById("btnQuickAiChat"),
    btnRailCast: document.getElementById("btnRailCast"),
    btnToggleMotions: document.getElementById("btnToggleMotions"),
    btnLayoutAdjust: document.getElementById("btnLayoutAdjust"),
    btnOpenOverlay: document.getElementById("btnOpenOverlay"),
    layoutGuide: document.getElementById("layoutGuide"),
    layoutDock: document.getElementById("layoutDock"),
    layoutDockSub: document.getElementById("layoutDockSub"),
    btnCloseLayout: document.getElementById("btnCloseLayout"),
    layoutScopeCharBtn: document.getElementById("layoutScopeCharBtn"),
    layoutScopeGlobalBtn: document.getElementById("layoutScopeGlobalBtn"),
    rangeScale: document.getElementById("rangeScale"),
    rangeOffsetX: document.getElementById("rangeOffsetX"),
    rangeOffsetY: document.getElementById("rangeOffsetY"),
    valScale: document.getElementById("valScale"),
    valOffsetX: document.getElementById("valOffsetX"),
    valOffsetY: document.getElementById("valOffsetY"),
    btnResetLayout: document.getElementById("btnResetLayout"),
    btnToggleTone: document.getElementById("btnToggleTone"),
    btnOpenTheme: document.getElementById("btnOpenTheme"),
    charNameLabel: document.getElementById("charNameLabel"),
    motionBadge: document.getElementById("motionBadge"),
    syncOverlay: document.getElementById("syncOverlay"),
    syncTitle: document.getElementById("syncTitle"),
    syncSub: document.getElementById("syncSub"),
    syncProgressWrap: document.getElementById("syncProgressWrap"),
    syncProgressBar: document.getElementById("syncProgressBar"),
    btnCancelSync: document.getElementById("btnCancelSync"),
    motionPanel: document.getElementById("motionPanel"),
    btnCloseMotions: document.getElementById("btnCloseMotions"),
    motionChips: document.getElementById("motionChips"),
    carouselTrack: document.getElementById("carouselTrack"),
    btnNativeHomeOrder: document.getElementById("btnNativeHomeOrder"),
    btnNativeCloudSync: document.getElementById("btnNativeCloudSync"),
    btnNativeDefaultMenu: document.getElementById("btnNativeDefaultMenu"),
    charModal: document.getElementById("charModal"),
    charCountSub: document.getElementById("charCountSub"),
    charSearchInput: document.getElementById("charSearchInput"),
    charList: document.getElementById("charList"),
    btnSyncCatalog: document.getElementById("btnSyncCatalog"),
    btnDownloadAll: document.getElementById("btnDownloadAll"),
    shutterCanvas: document.getElementById("shutterCanvas"),
    toast: document.getElementById("toast"),
  };

  const state = {
    bg: null,
    shutter: null,
    pixiApp: null,
    model: null,
    sections: [],
    models: [],
    catalogRawModels: [],
    localRawModels: [],
    downloadedFolders: new Set(),
    activeModel: null,
    loadingToken: 0,
    layoutScope: "char",
    layoutAdjustActive: false,
    dragState: null,
    config: {
      selectedModelId: "",
      tone: "dark",
      globalScale: 100,
      globalOffsetX: 0,
      globalOffsetY: 0,
      perModelScale: {},
      perModelOffsetX: {},
      perModelOffsetY: {},
    },
    toastTimer: null,
    swipeStartY: null,
    swipeStartX: null,
  };

  function showToast(msg) {
    if (!msg) return;
    els.toast.textContent = msg;
    els.toast.classList.remove("hidden");
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => els.toast.classList.add("hidden"), 2200);
  }

  function applyInsets(insets) {
    if (!insets) return;
    if (typeof insets.top === "number") {
      document.documentElement.style.setProperty("--inset-top", `${Math.max(12, insets.top)}px`);
    }
    if (typeof insets.bottom === "number") {
      document.documentElement.style.setProperty("--inset-bottom", `${Math.max(8, insets.bottom)}px`);
    }
  }

  function saveConfig() {
    if (!bridge || typeof bridge.saveConfigJson !== "function") return;
    try {
      bridge.saveConfigJson(JSON.stringify(state.config));
    } catch (_) {}
  }

  function applyTone(tone) {
    const clean = tone === "light" ? "light" : "dark";
    state.config.tone = clean;
    document.body.classList.toggle("tone-light", clean === "light");
    document.body.classList.toggle("tone-dark", clean !== "light");
    if (state.bg) state.bg.setTone(clean);
    if (els.fallbackArt) {
      els.fallbackArt.src = clean === "light"
        ? "./assets/shutter/chara_light.webp"
        : "./assets/shutter/chara_dark.webp";
    }
  }

  function setFallbackVisible(visible) {
    if (!els.fallbackStage) return;
    els.fallbackStage.classList.toggle("is-hidden", !visible);
  }

  function renderSections() {
    els.carouselTrack.innerHTML = "";
    const list = state.sections.length > 0 ? state.sections : [
      { key: "VISUAL", label: "ビジュアル", icon: "◆" },
      { key: "MUSIC", label: "音楽", icon: "♪" },
      { key: "DIARY", label: "日記", icon: "✦" },
      { key: "SCRIPTS", label: "スクリプト", icon: "⌘" },
      { key: "SETTINGS", label: "設定", icon: "⚙" },
    ];
    list.forEach((sec) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "sec-btn";
      btn.innerHTML = `
        <span class="unskew sec-btn-inner">
          <span class="sec-icon">${sec.icon || "◆"}</span>
          <span class="sec-label">${sec.label || sec.key}</span>
          <span class="sec-en">${sec.key}</span>
        </span>
      `;
      btn.addEventListener("click", () => {
        if (bridge && typeof bridge.openSection === "function") {
          bridge.openSection(sec.key);
        } else if (state.shutter) {
          state.shutter.play("shutter0", { durationMs: 700 });
          showToast(`${sec.label || sec.key} を起動`);
        }
      });
      els.carouselTrack.appendChild(btn);
    });
  }

  function launchAiChat() {
    if (bridge && typeof bridge.openAiChat === "function") {
      bridge.openAiChat();
    } else if (state.shutter) {
      state.shutter.play("shutter1", { durationMs: 900 });
      showToast("AI CHAT SHUTTER PREVIEW");
    }
  }

  function formatModelDisplayName(raw, id, folder) {
    const explicit = String((raw && (raw.displayName || raw.name)) || "").trim();
    if (explicit) return explicit;
    const cleanFolder = folder.replace(/[_-]+/g, " ").trim();
    if (id.includes("/")) {
      const stem = id.split("/").slice(1).join("/").trim();
      if (stem && stem !== "_incomplete" && stem.toLowerCase() !== folder.toLowerCase()) {
        return `${cleanFolder} (${stem})`;
      }
    }
    return cleanFolder || id;
  }

  function rebuildModels() {
    const list = [];
    const byEntry = new Map();
    const byIdLower = new Map();

    state.catalogRawModels.forEach((item) => {
      if (!item || typeof item !== "object") return;
      const rawId = String(item.id || item.folder || "").trim();
      const folder = String(item.folder || (rawId.includes("/") ? rawId.split("/")[0] : rawId)).trim();
      const id = rawId || folder;
      const modelRel = String(item.entry || item.modelRelPath || item.modelJson || item.path || "").trim();
      if (!id || !folder) return;
      const entryObj = {
        id: id,
        name: formatModelDisplayName(item, id, folder),
        folder: folder,
        modelRelPath: modelRel,
        downloaded: state.downloadedFolders.has(folder) && Boolean(modelRel),
        incomplete: false,
      };
      list.push(entryObj);
      if (modelRel) byEntry.set(modelRel.toLowerCase(), entryObj);
      byIdLower.set(id.toLowerCase(), entryObj);
    });

    state.localRawModels.forEach((m) => {
      if (!m || typeof m !== "object") return;
      const rawId = String(m.id || m.folder || "").trim();
      const folder = String(m.folder || (rawId.includes("/") ? rawId.split("/")[0] : rawId)).trim();
      const id = rawId || folder;
      const modelRel = String(m.entry || m.modelRelPath || m.modelJson || m.path || "").trim();
      if (!id || !folder) return;
      const incomplete = Boolean(m.incomplete) || !modelRel;
      const existing = (modelRel && byEntry.get(modelRel.toLowerCase())) || byIdLower.get(id.toLowerCase());
      if (existing) {
        if (modelRel && !existing.modelRelPath) existing.modelRelPath = modelRel;
        existing.incomplete = incomplete;
        existing.downloaded = !incomplete;
        if (!incomplete) state.downloadedFolders.add(folder);
        return;
      }
      const entryObj = {
        id: id,
        name: formatModelDisplayName(m, id, folder),
        folder: folder,
        modelRelPath: modelRel,
        downloaded: !incomplete,
        incomplete: incomplete,
      };
      list.push(entryObj);
      if (modelRel) byEntry.set(modelRel.toLowerCase(), entryObj);
      byIdLower.set(id.toLowerCase(), entryObj);
      if (!incomplete) state.downloadedFolders.add(folder);
    });

    list.sort((a, b) => {
      const rankA = a.downloaded && !a.incomplete ? 0 : 1;
      const rankB = b.downloaded && !b.incomplete ? 0 : 1;
      if (rankA !== rankB) return rankA - rankB;
      return a.name.localeCompare(b.name, "ja");
    });

    state.models = list;
  }

  function parseLive2dStatus(status) {
    state.downloadedFolders = new Set(Array.isArray(status && status.downloadedFolders) ? status.downloadedFolders : []);
    state.localRawModels = Array.isArray(status && status.localModels) ? status.localModels : [];
    rebuildModels();
  }

  async function tryFetchCatalog() {
    const urls = [`${LIVE2D_BASE}catalog/live2d_catalog.json`, `${LIVE2D_BASE}catalog.json`];
    for (const url of urls) {
      try {
        const res = await fetch(url, { cache: "no-store" });
        if (!res.ok) continue;
        const json = await res.json();
        const arr = Array.isArray(json && json.models) ? json.models : Array.isArray(json) ? json : [];
        if (arr.length > 0) {
          state.catalogRawModels = arr;
          rebuildModels();
          return;
        }
      } catch (_) {
        // 次の候補URLを試す
      }
    }
    rebuildModels();
  }

  function purgePixiTextureCaches() {
    try {
      if (window.PIXI && window.PIXI.utils) {
        if (typeof window.PIXI.utils.destroyTextureCache === "function") {
          window.PIXI.utils.destroyTextureCache();
        }
        if (typeof window.PIXI.utils.clearTextureCache === "function") {
          window.PIXI.utils.clearTextureCache();
        }
      }
      if (state.pixiApp && state.pixiApp.renderer && state.pixiApp.renderer.textureGC) {
        state.pixiApp.renderer.textureGC.run();
      }
    } catch (_) {}
  }

  function disposeModel() {
    if (!state.model) return;
    const model = state.model;
    state.model = null;
    try {
      if (model.internalModel && model.internalModel.motionManager) {
        model.internalModel.motionManager.stopAllMotions();
      }
      if (state.pixiApp && state.pixiApp.stage) {
        state.pixiApp.stage.removeChild(model);
      }
      model.destroy({ children: true, texture: true, baseTexture: true });
    } catch (_) {}
    purgePixiTextureCaches();
  }

  function ensurePixiApp() {
    if (state.pixiApp) return state.pixiApp;
    if (!window.PIXI || !window.PIXI.live2d || !window.PIXI.live2d.Live2DModel) {
      return null;
    }
    try {
      state.pixiApp = new window.PIXI.Application({
        view: els.live2dCanvas,
        autoStart: true,
        transparent: true,
        backgroundAlpha: 0,
        antialias: true,
        resolution: Math.min(window.devicePixelRatio || 1, 2),
        resizeTo: window,
      });
      if (els.live2dCanvas && !els.live2dCanvas.__vwContextBound) {
        els.live2dCanvas.__vwContextBound = true;
        els.live2dCanvas.addEventListener("webglcontextlost", (ev) => {
          ev.preventDefault();
          disposeModel();
          setFallbackVisible(true);
          els.motionBadge.textContent = "WEBGL RECOVERING";
        });
      }
    } catch (_) {
      state.pixiApp = null;
    }
    return state.pixiApp;
  }

  function clampScale(v) {
    return Math.max(50, Math.min(180, Math.round(Number(v) || 100)));
  }

  function clampOffset(v) {
    return Math.max(-50, Math.min(50, Math.round(Number(v) || 0)));
  }

  function ensureLayoutConfigMaps() {
    if (!state.config.perModelScale || typeof state.config.perModelScale !== "object") state.config.perModelScale = {};
    if (!state.config.perModelOffsetX || typeof state.config.perModelOffsetX !== "object") state.config.perModelOffsetX = {};
    if (!state.config.perModelOffsetY || typeof state.config.perModelOffsetY !== "object") state.config.perModelOffsetY = {};
  }

  function getActiveModelId() {
    return state.activeModel ? state.activeModel.id : "";
  }

  function getEffectiveScalePercent() {
    ensureLayoutConfigMaps();
    const id = getActiveModelId();
    if (id && typeof state.config.perModelScale[id] === "number") {
      return clampScale(state.config.perModelScale[id]);
    }
    return clampScale(state.config.globalScale);
  }

  function getEffectiveOffsetX() {
    ensureLayoutConfigMaps();
    const id = getActiveModelId();
    if (id && typeof state.config.perModelOffsetX[id] === "number") {
      return clampOffset(state.config.perModelOffsetX[id]);
    }
    return clampOffset(state.config.globalOffsetX);
  }

  function getEffectiveOffsetY() {
    ensureLayoutConfigMaps();
    const id = getActiveModelId();
    if (id && typeof state.config.perModelOffsetY[id] === "number") {
      return clampOffset(state.config.perModelOffsetY[id]);
    }
    return clampOffset(state.config.globalOffsetY);
  }

  function formatOffsetX(v) {
    if (v === 0) return "中央";
    return v < 0 ? `左 ${Math.abs(v)}%` : `右 ${v}%`;
  }

  function formatOffsetY(v) {
    if (v === 0) return "中央";
    return v < 0 ? `上 ${Math.abs(v)}%` : `下 ${v}%`;
  }

  function renderLayoutControls() {
    if (!els.layoutDock) return;
    ensureLayoutConfigMaps();
    const active = state.activeModel;
    const isCharScope = state.layoutScope === "char" && Boolean(active);
    const gScale = clampScale(state.config.globalScale);
    const gX = clampOffset(state.config.globalOffsetX);
    const gY = clampOffset(state.config.globalOffsetY);

    let scaleVal = gScale;
    let xVal = gX;
    let yVal = gY;

    if (isCharScope) {
      const id = active.id;
      const hasS = typeof state.config.perModelScale[id] === "number";
      const hasX = typeof state.config.perModelOffsetX[id] === "number";
      const hasY = typeof state.config.perModelOffsetY[id] === "number";
      const hasCustom = hasS || hasX || hasY;
      scaleVal = hasS ? clampScale(state.config.perModelScale[id]) : gScale;
      xVal = hasX ? clampOffset(state.config.perModelOffsetX[id]) : gX;
      yVal = hasY ? clampOffset(state.config.perModelOffsetY[id]) : gY;
      els.layoutDockSub.textContent = hasCustom
        ? `対象: ${active.name}（個別設定中）`
        : `対象: ${active.name}（共通設定を継承中）`;
      els.btnResetLayout.innerHTML = `<span class="unskew">共通に戻す</span>`;
      els.btnResetLayout.disabled = !hasCustom;
      els.btnResetLayout.style.opacity = hasCustom ? "1" : "0.45";
    } else {
      els.layoutDockSub.textContent = "対象: 全キャラ共通（個別未設定のキャラに適用）";
      const isDefault = scaleVal === 100 && xVal === 0 && yVal === 0;
      els.btnResetLayout.innerHTML = `<span class="unskew">初期位置へ</span>`;
      els.btnResetLayout.disabled = isDefault;
      els.btnResetLayout.style.opacity = isDefault ? "0.45" : "1";
    }

    els.layoutScopeCharBtn.classList.toggle("active", isCharScope);
    els.layoutScopeGlobalBtn.classList.toggle("active", !isCharScope);
    els.layoutScopeCharBtn.disabled = !active;

    els.rangeScale.value = String(scaleVal);
    els.rangeOffsetX.value = String(xVal);
    els.rangeOffsetY.value = String(yVal);
    els.valScale.textContent = `${scaleVal}%`;
    els.valOffsetX.textContent = formatOffsetX(xVal);
    els.valOffsetY.textContent = formatOffsetY(yVal);
  }

  function openLayoutAdjust() {
    els.motionPanel.classList.add("hidden");
    els.charModal.classList.add("hidden");
    state.layoutAdjustActive = true;
    if (!state.activeModel) state.layoutScope = "global";
    document.body.classList.add("layout-adjust-mode");
    els.layoutGuide.classList.remove("hidden");
    els.layoutDock.classList.remove("hidden");
    renderLayoutControls();
  }

  function closeLayoutAdjust() {
    state.layoutAdjustActive = false;
    state.dragState = null;
    document.body.classList.remove("layout-adjust-mode");
    els.layoutGuide.classList.add("hidden");
    els.layoutDock.classList.add("hidden");
  }

  function fitModel() {
    const app = state.pixiApp;
    const model = state.model;
    if (!app || !model) return;
    model.scale.set(1);
    model.anchor.set(0.5, 0.5);
    const sw = app.renderer.width / app.renderer.resolution;
    const sh = app.renderer.height / app.renderer.resolution;
    const baseW = model.width || (model.internalModel ? model.internalModel.width : 800) || 1;
    const baseH = model.height || (model.internalModel ? model.internalModel.height : 1000) || 1;
    const topSafe = 74;
    const bottomSafe = 170;
    const availH = Math.max(220, sh - topSafe - bottomSafe);
    const userScaleMul = getEffectiveScalePercent() / 100;
    const offsetXNorm = getEffectiveOffsetX() / 100;
    const offsetYNorm = getEffectiveOffsetY() / 100;
    const scale = Math.min((sw * 1.06) / baseW, (availH * 1.12) / baseH) * userScaleMul;
    model.scale.set(Math.max(0.02, scale));
    model.position.set(
      sw * (0.5 + offsetXNorm),
      topSafe + availH * 0.52 + sh * offsetYNorm
    );
  }

  function renderMotionChips() {
    els.motionChips.innerHTML = "";
    const model = state.model;
    if (!model || !model.internalModel || !model.internalModel.motionManager) {
      els.motionChips.innerHTML = `<span class="char-row-sub">Live2D モデル読み込み後にモーション一覧が表示されます</span>`;
      return;
    }
    const defs = model.internalModel.motionManager.definitions || {};
    const groups = Object.keys(defs);
    if (groups.length === 0) {
      els.motionChips.innerHTML = `<span class="char-row-sub">利用可能なモーショングループがありません</span>`;
      return;
    }
    groups.forEach((group) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "chip-btn";
      btn.textContent = group;
      btn.addEventListener("click", () => {
        try {
          model.motion(group);
          els.motionBadge.textContent = `MOTION: ${group}`;
        } catch (_) {}
      });
      els.motionChips.appendChild(btn);
    });
  }

  async function loadModel(entry) {
    const token = ++state.loadingToken;
    if (!entry || !entry.downloaded || !entry.modelRelPath) {
      setFallbackVisible(true);
      els.charNameLabel.textContent = "STANDBY ART";
      els.motionBadge.textContent = "FALLBACK MODE";
      renderMotionChips();
      return;
    }
    const app = ensurePixiApp();
    if (!app) {
      setFallbackVisible(true);
      els.motionBadge.textContent = "WEBGL FALLBACK";
      return;
    }

    els.motionBadge.textContent = "LOADING MODEL...";
    disposeModel();
    try {
      const rel = entry.modelRelPath.replace(/^\/+/, "");
      const url = `${LIVE2D_BASE}${rel}`;
      const loaded = await window.PIXI.live2d.Live2DModel.from(url, {
        autoInteract: false,
        autoUpdate: true,
        motionPreload: "NONE",
      });
      if (token !== state.loadingToken) {
        try {
          loaded.destroy({ children: true, texture: true, baseTexture: true });
        } catch (_) {}
        purgePixiTextureCaches();
        return;
      }
      state.model = loaded;
      state.activeModel = entry;
      state.config.selectedModelId = entry.id;
      saveConfig();
      app.stage.addChild(loaded);
      fitModel();
      if (state.layoutAdjustActive) renderLayoutControls();
      setFallbackVisible(false);
      els.charNameLabel.textContent = entry.name;
      els.motionBadge.textContent = "LIVE2D ACTIVE";
      renderMotionChips();
    } catch (err) {
      setFallbackVisible(true);
      els.charNameLabel.textContent = "STANDBY ART";
      els.motionBadge.textContent = "FALLBACK MODE";
      showToast(`Live2D読込失敗: ${err && err.message ? err.message : "FALLBACK"}`);
    }
  }

  function renderCharModalList() {
    const q = (els.charSearchInput.value || "").trim().toLowerCase();
    els.charCountSub.textContent = `${state.models.length} モデル（ローカル ${state.downloadedFolders.size} 件）`;
    els.charList.innerHTML = "";
    const filtered = state.models.filter((m) =>
      !q || m.name.toLowerCase().includes(q) || m.id.toLowerCase().includes(q)
    );
    if (filtered.length === 0) {
      els.charList.innerHTML = `<div class="char-row-sub">モデルが見つかりません。「カタログ更新」から Drive の Live2D モデルを同期できます（未取得でも静止画フォールバックで動作します）。</div>`;
      return;
    }
    filtered.forEach((m) => {
      const row = document.createElement("div");
      row.className = `char-row ${state.activeModel && state.activeModel.id === m.id ? "active" : ""}`;
      row.innerHTML = `
        <div>
          <div class="char-row-name">${m.name}</div>
          <div class="char-row-sub">${m.id} ・ ${m.incomplete ? "INCOMPLETE" : m.downloaded ? "LOCAL READY" : "DRIVE"}</div>
        </div>
      `;
      const actionBtn = document.createElement("button");
      actionBtn.type = "button";
      actionBtn.className = `chip-btn ${m.downloaded && !m.incomplete ? "cyan" : "pink"}`;
      actionBtn.textContent = m.downloaded && !m.incomplete ? "召喚" : (m.incomplete ? "再DL" : "DL");
      actionBtn.addEventListener("click", () => {
        if (m.downloaded && !m.incomplete) {
          els.charModal.classList.add("hidden");
          loadModel(m);
        } else if (bridge && typeof bridge.downloadLive2dFolder === "function") {
          bridge.downloadLive2dFolder(m.folder);
        }
      });
      row.appendChild(actionBtn);
      els.charList.appendChild(row);
    });
  }

  function stepModel(delta) {
    const downloaded = state.models.filter((m) => m.downloaded && m.modelRelPath);
    if (downloaded.length === 0) {
      showToast("ローカルLive2Dモデルがありません（CASTから取得できます）");
      return;
    }
    const idx = state.activeModel ? downloaded.findIndex((m) => m.id === state.activeModel.id) : -1;
    const next = downloaded[(idx + delta + downloaded.length) % downloaded.length];
    loadModel(next);
  }

  function bindEvents() {
    els.btnPrevChar.addEventListener("click", () => stepModel(-1));
    els.btnNextChar.addEventListener("click", () => stepModel(1));
    els.btnCharPicker.addEventListener("click", () => {
      renderCharModalList();
      els.charModal.classList.remove("hidden");
    });
    els.btnRailCast.addEventListener("click", () => {
      renderCharModalList();
      els.charModal.classList.remove("hidden");
    });
    els.btnToggleMotions.addEventListener("click", () => {
      els.motionPanel.classList.toggle("hidden");
    });
    if (els.btnLayoutAdjust) {
      els.btnLayoutAdjust.addEventListener("click", openLayoutAdjust);
    }
    if (els.btnCloseLayout) {
      els.btnCloseLayout.addEventListener("click", closeLayoutAdjust);
    }
    if (els.layoutScopeCharBtn) {
      els.layoutScopeCharBtn.addEventListener("click", () => {
        if (!state.activeModel) return;
        state.layoutScope = "char";
        renderLayoutControls();
      });
    }
    if (els.layoutScopeGlobalBtn) {
      els.layoutScopeGlobalBtn.addEventListener("click", () => {
        state.layoutScope = "global";
        renderLayoutControls();
      });
    }

    const applyLayoutSlider = (kind, rawVal) => {
      ensureLayoutConfigMaps();
      const isCharScope = state.layoutScope === "char" && Boolean(state.activeModel);
      if (kind === "scale") {
        const v = clampScale(rawVal);
        if (isCharScope) state.config.perModelScale[state.activeModel.id] = v;
        else state.config.globalScale = v;
      } else if (kind === "x") {
        const v = clampOffset(rawVal);
        if (isCharScope) state.config.perModelOffsetX[state.activeModel.id] = v;
        else state.config.globalOffsetX = v;
      } else if (kind === "y") {
        const v = clampOffset(rawVal);
        if (isCharScope) state.config.perModelOffsetY[state.activeModel.id] = v;
        else state.config.globalOffsetY = v;
      }
      renderLayoutControls();
      fitModel();
      saveConfig();
    };

    if (els.rangeScale) els.rangeScale.addEventListener("input", () => applyLayoutSlider("scale", els.rangeScale.value));
    if (els.rangeOffsetX) els.rangeOffsetX.addEventListener("input", () => applyLayoutSlider("x", els.rangeOffsetX.value));
    if (els.rangeOffsetY) els.rangeOffsetY.addEventListener("input", () => applyLayoutSlider("y", els.rangeOffsetY.value));
    if (els.btnResetLayout) {
      els.btnResetLayout.addEventListener("click", () => {
        ensureLayoutConfigMaps();
        const isCharScope = state.layoutScope === "char" && Boolean(state.activeModel);
        if (isCharScope) {
          delete state.config.perModelScale[state.activeModel.id];
          delete state.config.perModelOffsetX[state.activeModel.id];
          delete state.config.perModelOffsetY[state.activeModel.id];
        } else {
          state.config.globalScale = 100;
          state.config.globalOffsetX = 0;
          state.config.globalOffsetY = 0;
        }
        renderLayoutControls();
        fitModel();
        saveConfig();
      });
    }
    els.btnCloseMotions.addEventListener("click", () => {
      els.motionPanel.classList.add("hidden");
    });
    els.btnOpenOverlay.addEventListener("click", () => {
      if (bridge && typeof bridge.openOverlaySettings === "function") {
        bridge.openOverlaySettings();
      } else {
        els.motionPanel.classList.remove("hidden");
      }
    });
    els.btnToggleTone.addEventListener("click", () => {
      const next = state.config.tone === "light" ? "dark" : "light";
      applyTone(next);
      saveConfig();
      showToast(next === "light" ? "LIGHT TONE (SHUTTER 2)" : "DARK TONE (SHUTTER 1)");
    });
    els.btnOpenTheme.addEventListener("click", () => {
      if (bridge && typeof bridge.openThemePicker === "function") bridge.openThemePicker();
    });
    els.btnQuickAiChat.addEventListener("click", launchAiChat);

    els.btnNativeHomeOrder.addEventListener("click", () => {
      if (bridge && typeof bridge.openHomeSettings === "function") bridge.openHomeSettings();
    });
    els.btnNativeCloudSync.addEventListener("click", () => {
      if (bridge && typeof bridge.openCloudSyncSettings === "function") bridge.openCloudSyncSettings();
    });
    els.btnNativeDefaultMenu.addEventListener("click", () => {
      if (bridge && typeof bridge.openDefaultMenu === "function") bridge.openDefaultMenu();
    });

    els.btnSyncCatalog.addEventListener("click", () => {
      if (bridge && typeof bridge.syncLive2dCatalog === "function") bridge.syncLive2dCatalog();
    });
    els.btnDownloadAll.addEventListener("click", () => {
      if (bridge && typeof bridge.downloadAllLive2dModels === "function") bridge.downloadAllLive2dModels();
    });
    els.btnCancelSync.addEventListener("click", () => {
      if (bridge && typeof bridge.cancelLive2dDownload === "function") bridge.cancelLive2dDownload();
    });
    els.charSearchInput.addEventListener("input", renderCharModalList);

    document.querySelectorAll("[data-close-modal]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const id = btn.getAttribute("data-close-modal");
        const target = id ? document.getElementById(id) : null;
        if (target) target.classList.add("hidden");
      });
    });

    document.querySelectorAll("[data-shutter]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const animId = btn.getAttribute("data-shutter") || "shutter0";
        els.motionPanel.classList.add("hidden");
        if (bridge && typeof bridge.previewOverlayAnimation === "function") {
          bridge.previewOverlayAnimation(animId);
        } else if (state.shutter) {
          state.shutter.play(animId, { durationMs: 950 });
        }
      });
    });

    // Stage tap (random Live2D motion), swipe-up (AI Chat), or drag-to-position in layout mode
    els.stageTapLayer.addEventListener("pointerdown", (e) => {
      if (state.layoutAdjustActive) {
        state.dragState = {
          pointerId: e.pointerId,
          startX: e.clientX,
          startY: e.clientY,
          baseX: getEffectiveOffsetX(),
          baseY: getEffectiveOffsetY(),
        };
        try { els.stageTapLayer.setPointerCapture(e.pointerId); } catch (_) {}
        return;
      }
      state.swipeStartX = e.clientX;
      state.swipeStartY = e.clientY;
    });
    els.stageTapLayer.addEventListener("pointermove", (e) => {
      if (!state.layoutAdjustActive || !state.dragState || e.pointerId !== state.dragState.pointerId) return;
      ensureLayoutConfigMaps();
      const sw = Math.max(1, window.innerWidth || 360);
      const sh = Math.max(1, window.innerHeight || 720);
      const dxPct = Math.round(((e.clientX - state.dragState.startX) / sw) * 100);
      const dyPct = Math.round(((e.clientY - state.dragState.startY) / sh) * 100);
      const nextX = clampOffset(state.dragState.baseX + dxPct);
      const nextY = clampOffset(state.dragState.baseY + dyPct);
      const isCharScope = state.layoutScope === "char" && Boolean(state.activeModel);
      if (isCharScope) {
        state.config.perModelOffsetX[state.activeModel.id] = nextX;
        state.config.perModelOffsetY[state.activeModel.id] = nextY;
      } else {
        state.config.globalOffsetX = nextX;
        state.config.globalOffsetY = nextY;
      }
      renderLayoutControls();
      fitModel();
    });
    const endLayoutDrag = (e) => {
      if (!state.dragState || e.pointerId !== state.dragState.pointerId) return;
      state.dragState = null;
      saveConfig();
    };
    els.stageTapLayer.addEventListener("pointercancel", endLayoutDrag);
    els.stageTapLayer.addEventListener("pointerup", (e) => {
      if (state.layoutAdjustActive) {
        endLayoutDrag(e);
        return;
      }
      if (state.swipeStartY !== null) {
        const dy = state.swipeStartY - e.clientY;
        const dx = Math.abs((state.swipeStartX || 0) - e.clientX);
        state.swipeStartY = null;
        state.swipeStartX = null;
        if (dy > 72 && dy > dx * 1.3) {
          launchAiChat();
          return;
        }
      }
      if (state.model) {
        try {
          const defs = (state.model.internalModel && state.model.internalModel.motionManager && state.model.internalModel.motionManager.definitions) || {};
          const groups = Object.keys(defs);
          let targetGroup = groups.includes("TapBody") ? "TapBody" : "";
          if (!targetGroup && groups.length > 0) {
            const nonIdle = groups.filter((g) => !g.toLowerCase().includes("idle"));
            const pool = nonIdle.length > 0 ? nonIdle : groups;
            targetGroup = pool[Math.floor(Math.random() * pool.length)];
          }
          if (targetGroup) {
            state.model.motion(targetGroup);
            els.motionBadge.textContent = `MOTION: ${targetGroup}`;
          }
        } catch (_) {}
      }
    });

    window.addEventListener("resize", fitModel);
  }

  // Native callbacks expected by MenuThemeActivity
  window.onLunarMenuInsets = function (insets) {
    applyInsets(insets);
  };
  window.onLunarMenuSectionsUpdated = function (payload) {
    if (payload && Array.isArray(payload.sections)) {
      state.sections = payload.sections;
      renderSections();
    }
  };
  window.onLunarMenuResume = function (payload) {
    if (state.bg) state.bg.start();
    if (payload && Array.isArray(payload.sections)) {
      state.sections = payload.sections;
      renderSections();
    }
  };
  window.onLunarMenuPause = function () {
    if (state.bg) state.bg.stop();
  };
  window.onLunarMenuTrimMemory = function () {
    purgePixiTextureCaches();
  };
  window.handleLunarBack = function () {
    if (state.layoutAdjustActive) {
      closeLayoutAdjust();
      return true;
    }
    if (!els.charModal.classList.contains("hidden")) {
      els.charModal.classList.add("hidden");
      return true;
    }
    if (!els.motionPanel.classList.contains("hidden")) {
      els.motionPanel.classList.add("hidden");
      return true;
    }
    return false;
  };
  window.onLunarLive2dEvent = async function (evt) {
    if (!evt) return;
    const type = evt.type || "";
    if (type === "catalog_start" || type === "folder_start" || type === "bulk_start") {
      els.syncOverlay.classList.remove("hidden");
      els.btnCancelSync.classList.remove("hidden");
      els.syncTitle.textContent = "LIVE2D SYNCHRONIZING";
      els.syncSub.textContent = evt.message || "";
    } else if (type === "progress" || type === "bulk_progress") {
      els.syncSub.textContent = evt.message || "";
      if (typeof evt.done === "number" && typeof evt.total === "number" && evt.total > 0) {
        els.syncProgressWrap.classList.remove("hidden");
        els.syncProgressBar.style.width = `${Math.round((evt.done / evt.total) * 100)}%`;
      }
    } else if (type === "catalog_done" || type === "folder_done" || type === "bulk_done" || type === "cancelled" || type === "error") {
      els.syncOverlay.classList.add("hidden");
      els.syncProgressWrap.classList.add("hidden");
      if (evt.status) {
        parseLive2dStatus(evt.status);
        await tryFetchCatalog();
        renderCharModalList();
        if (type === "folder_done" && evt.folder) {
          const picked = state.models.find((m) => m.folder === evt.folder);
          if (picked) loadModel(picked);
        }
      }
      if (evt.message) showToast(evt.message);
    }
  };

  async function init() {
    try {
      renderSections();
    } catch (_) {}
    try {
      bindEvents();
    } catch (_) {}
    try {
      if (window.VividWaveBackground && els.vividBg) {
        state.bg = new window.VividWaveBackground(els.vividBg);
        state.bg.start();
      }
    } catch (_) {}
    try {
      if (window.VividShutterPlayer && els.shutterCanvas) {
        state.shutter = new window.VividShutterPlayer(els.shutterCanvas);
      }
    } catch (_) {}

    let initData = null;
    if (bridge && typeof bridge.getInitStateJson === "function") {
      try {
        initData = JSON.parse(bridge.getInitStateJson());
      } catch (_) {}
    }

    if (initData) {
      applyInsets(initData.insets);
      if (Array.isArray(initData.sections)) state.sections = initData.sections;
      if (initData.config && typeof initData.config === "object") {
        const rawCfg = initData.config;
        state.config = {
          ...state.config,
          ...rawCfg,
          globalScale: typeof rawCfg.globalScale === "number" ? clampScale(rawCfg.globalScale) : state.config.globalScale,
          globalOffsetX: typeof rawCfg.globalOffsetX === "number" ? clampOffset(rawCfg.globalOffsetX) : state.config.globalOffsetX,
          globalOffsetY: typeof rawCfg.globalOffsetY === "number" ? clampOffset(rawCfg.globalOffsetY) : state.config.globalOffsetY,
          perModelScale: rawCfg.perModelScale && typeof rawCfg.perModelScale === "object" ? { ...rawCfg.perModelScale } : {},
          perModelOffsetX: rawCfg.perModelOffsetX && typeof rawCfg.perModelOffsetX === "object" ? { ...rawCfg.perModelOffsetX } : {},
          perModelOffsetY: rawCfg.perModelOffsetY && typeof rawCfg.perModelOffsetY === "object" ? { ...rawCfg.perModelOffsetY } : {},
        };
      }
      if (initData.live2d) parseLive2dStatus(initData.live2d);
    }

    applyTone(state.config.tone);
    renderSections();
    await tryFetchCatalog();

    const preferred = state.models.find((m) => m.id === state.config.selectedModelId && m.downloaded)
      || state.models.find((m) => m.downloaded && m.modelRelPath);
    if (preferred) {
      loadModel(preferred);
    } else {
      setFallbackVisible(true);
    }
  }

  init();
})();
