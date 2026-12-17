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
  const MANUAL_IDLE = "__manual__";
  const bridge = window.LunarMenu || null;

  const EVENT_SLOTS = [
    {
      id: "onAppOpen",
      label: "キャラ表示時（起動時）",
      desc: "キャラを最初に表示した直後（標準: In → 終了後 Idle）",
      defaultAction: "auto",
    },
    {
      id: "onCharTap",
      label: "キャラをタップしたとき",
      desc: "画面上のキャラクターをタップしたときの反応",
      defaultAction: "auto",
    },
    {
      id: "onConfirm",
      label: "メニュー決定時",
      desc: "下部の機能ボタンをタップして画面を開くとき",
      defaultAction: "auto",
    },
    {
      id: "onResume",
      label: "他画面から戻ったとき",
      desc: "各機能からメニュー画面へ復帰したとき",
      defaultAction: "auto",
    },
  ];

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
    btnOpenRules: document.getElementById("btnOpenRules"),
    btnCloseMotions: document.getElementById("btnCloseMotions"),
    motionChips: document.getElementById("motionChips"),
    rulesModal: document.getElementById("rulesModal"),
    rulesSubtitle: document.getElementById("rulesSubtitle"),
    rulesScopeCharBtn: document.getElementById("rulesScopeCharBtn"),
    rulesScopeGlobalBtn: document.getElementById("rulesScopeGlobalBtn"),
    eventRulesList: document.getElementById("eventRulesList"),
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
    rulesScope: "char",
    layoutAdjustActive: false,
    dragState: null,
    motionQueue: Promise.resolve(),
    motionPlayback: null,
    skipResumeActionUntilMs: 0,
    defaultPartOpacities: null,
    tickerBound: false,
    config: {
      selectedModelId: "",
      tone: "dark",
      globalScale: 100,
      globalOffsetX: 0,
      globalOffsetY: 0,
      perModelScale: {},
      perModelOffsetX: {},
      perModelOffsetY: {},
      globalRules: {},
      perModelRules: {},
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

  const SECTION_CARD_META = {
    VISUAL: {
      title: "VISUAL",
      sub: "GALLERY",
      svg: `<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="square"><rect x="2" y="3" width="12" height="10" rx="1.5"/><path d="M2.5 11l3.2-3.2 2.4 2.4 2.2-2.2 3.2 3"/></svg>`,
    },
    MUSIC: {
      title: "MUSIC",
      sub: "TUNES",
      svg: `<svg viewBox="0 0 16 16" fill="currentColor"><path d="M6 3v7.2a2.2 2.2 0 1 1-1.4-2V4.4L13 3v6.2a2.2 2.2 0 1 1-1.4-2V4.7L6 5.6V3z"/></svg>`,
    },
    DIARY: {
      title: "DIARY",
      sub: "LOG",
      svg: `<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="square"><rect x="2.5" y="3" width="11" height="10.5" rx="1.5"/><path d="M5.5 1.8v2.4M10.5 1.8v2.4M2.5 6.5h11"/></svg>`,
    },
    SCRIPTS: {
      title: "SCRIPTS",
      sub: "TERMINAL",
      svg: `<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="square"><path d="M3 4.5L7 8l-4 3.5M8.5 11.5H13"/></svg>`,
    },
    SETTINGS: {
      title: "SETTINGS",
      sub: "CONFIG",
      svg: `<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.8"><polygon points="8,1.8 13.4,4.9 13.4,11.1 8,14.2 2.6,11.1 2.6,4.9"/><circle cx="8" cy="8" r="2.2"/></svg>`,
    },
  };

  function renderSections() {
    els.carouselTrack.innerHTML = "";
    const list = state.sections.length > 0 ? state.sections : [
      { key: "VISUAL" },
      { key: "MUSIC" },
      { key: "DIARY" },
      { key: "SCRIPTS" },
      { key: "SETTINGS" },
    ];
    list.forEach((sec) => {
      const key = String(sec.key || "VISUAL").toUpperCase();
      const meta = SECTION_CARD_META[key] || {
        title: key,
        sub: "MENU",
        svg: `<svg viewBox="0 0 16 16" fill="currentColor"><polygon points="8,2 14,8 8,14 2,8"/></svg>`,
      };
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "sec-btn";
      btn.dataset.sec = key;
      btn.setAttribute("aria-label", meta.title);
      btn.innerHTML = `
        <span class="sec-card-body">
          <span class="sec-card-notch" aria-hidden="true">${meta.svg}</span>
          <span class="sec-title">${meta.title}</span>
        </span>
        <span class="sec-card-foot">
          <span class="sec-foot-dot" aria-hidden="true"></span>
          <span class="sec-sub">${meta.sub}</span>
        </span>
      `;
      btn.addEventListener("click", () => {
        if (state.sectionLaunching) return;
        state.sectionLaunching = true;
        let launched = false;
        let safetyTimer = null;
        const proceed = () => {
          if (launched) return;
          launched = true;
          if (safetyTimer) {
            clearTimeout(safetyTimer);
            safetyTimer = null;
          }
          if (bridge && typeof bridge.openSection === "function") {
            bridge.openSection(sec.key);
          } else if (state.shutter) {
            state.shutter.play("shutter0", { durationMs: 700 });
            showToast(`${meta.title} LAUNCH`);
          }
          setTimeout(() => { state.sectionLaunching = false; }, 600);
        };
        const played = triggerEventAction("onConfirm", undefined, {
          nextGroup: "",
          forceOneShot: true,
          onComplete: proceed,
        });
        if (played) {
          state.playedOutMotion = true;
          safetyTimer = setTimeout(proceed, 1800);
        } else {
          proceed();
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
        triggers: Array.isArray(item.triggers) ? item.triggers : [],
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
        triggers: Array.isArray(m.triggers) ? m.triggers : [],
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

  function runTextureGcOnly() {
    try {
      if (state.pixiApp && state.pixiApp.renderer && state.pixiApp.renderer.textureGC) {
        state.pixiApp.renderer.textureGC.run();
      }
    } catch (_) {}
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
      runTextureGcOnly();
    } catch (_) {}
  }

  function isGlContextLost() {
    try {
      const gl = state.pixiApp && state.pixiApp.renderer && state.pixiApp.renderer.gl;
      return Boolean(gl && typeof gl.isContextLost === "function" && gl.isContextLost());
    } catch (_) {
      return false;
    }
  }

  function isModelRenderable() {
    if (!state.model || state.model.destroyed) return false;
    if (!state.pixiApp || !state.pixiApp.renderer || isGlContextLost()) return false;
    const candidates = [];
    if (Array.isArray(state.model.textures)) candidates.push(...state.model.textures);
    if (state.model.internalModel && Array.isArray(state.model.internalModel.textures)) {
      candidates.push(...state.model.internalModel.textures);
    }
    for (const tex of candidates) {
      if (!tex) continue;
      if (tex.destroyed === true) return false;
      if (tex.baseTexture && tex.baseTexture.destroyed === true) return false;
    }
    return true;
  }

  function pauseRendering() {
    if (state.bg) state.bg.stop();
    if (state.pixiApp && state.pixiApp.ticker && state.pixiApp.ticker.started) {
      state.pixiApp.ticker.stop();
    }
  }

  function resumeRendering() {
    if (state.bg) state.bg.start();
    if (state.pixiApp && state.pixiApp.ticker && !state.pixiApp.ticker.started) {
      state.pixiApp.ticker.start();
    }
  }

  function ensureActiveModelVisible() {
    if (!state.activeModel || state.isLoadingModel) return false;
    if (isGlContextLost()) {
      state.needsModelReload = true;
      return false;
    }
    if (state.needsModelReload || !isModelRenderable()) {
      state.needsModelReload = false;
      loadModel(state.activeModel);
      return true;
    }
    return false;
  }

  function disposeModel() {
    state.motionPlayback = null;
    state.motionQueue = Promise.resolve();
    state.defaultPartOpacities = null;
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
    runTextureGcOnly();
  }

  function ensurePixiApp() {
    if (state.pixiApp) {
      if (!state.pixiApp.renderer || !state.pixiApp.stage || isGlContextLost()) {
        try {
          if (state.pixiApp.ticker && state.tickerBound) {
            state.pixiApp.ticker.remove(onPixiTick);
          }
          state.pixiApp.destroy(false, { children: true, texture: false, baseTexture: false });
        } catch (_) {}
        state.pixiApp = null;
        state.tickerBound = false;
      } else {
        return state.pixiApp;
      }
    }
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
      if (!state.tickerBound && state.pixiApp && state.pixiApp.ticker) {
        state.tickerBound = true;
        state.pixiApp.ticker.add(onPixiTick);
      }
      if (els.live2dCanvas && !els.live2dCanvas.__vwContextBound) {
        els.live2dCanvas.__vwContextBound = true;
        els.live2dCanvas.addEventListener("webglcontextlost", (ev) => {
          ev.preventDefault();
          state.needsModelReload = Boolean(state.activeModel);
          disposeModel();
          setFallbackVisible(true);
          els.motionBadge.textContent = "WEBGL RECOVERING";
        });
        els.live2dCanvas.addEventListener("webglcontextrestored", () => {
          if (state.needsModelReload && state.activeModel && !state.isLoadingModel) {
            state.needsModelReload = false;
            loadModel(state.activeModel);
          }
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

  function ensureRuleConfigMaps() {
    if (!state.config.globalRules || typeof state.config.globalRules !== "object") state.config.globalRules = {};
    if (!state.config.perModelRules || typeof state.config.perModelRules !== "object") state.config.perModelRules = {};
  }

  function getModelMotionGroups() {
    const model = state.model;
    if (!model || !model.internalModel || !model.internalModel.motionManager) return [];
    const defs = model.internalModel.motionManager.definitions || {};
    return Object.keys(defs);
  }

  function findMotionGroupCI(targetName) {
    if (!targetName) return "";
    const groups = getModelMotionGroups();
    if (groups.includes(targetName)) return targetName;
    const lower = String(targetName).toLowerCase();
    return groups.find((g) => g.toLowerCase() === lower) || "";
  }

  function isIdleGroupName(groupName) {
    const lower = String(groupName || "").toLowerCase();
    return lower === "idle" || lower.includes("idle");
  }

  function resolveIdleGroup() {
    const groups = getModelMotionGroups();
    return findMotionGroupCI("Idle") || groups.find((g) => isIdleGroupName(g)) || "";
  }

  function snapshotDefaultPartOpacities(model) {
    try {
      const core = model && model.internalModel && model.internalModel.coreModel;
      if (!core) return null;
      if (typeof core.getPartCount === "function" && typeof core.getPartOpacityByIndex === "function") {
        const count = core.getPartCount();
        const arr = new Array(count);
        for (let i = 0; i < count; i++) arr[i] = core.getPartOpacityByIndex(i);
        return arr;
      }
      if (core._partOpacities && core._partOpacities.length) {
        return Array.from(core._partOpacities);
      }
    } catch (_) {}
    return null;
  }

  function resetModelParametersToDefault() {
    try {
      const internal = state.model && state.model.internalModel;
      if (internal && internal.motionManager && typeof internal.motionManager.stopAllMotions === "function") {
        internal.motionManager.stopAllMotions();
      }
      const core = internal && internal.coreModel;
      if (core) {
        if (typeof core.getParameterCount === "function" && typeof core.getParameterDefaultValue === "function") {
          const pCount = core.getParameterCount();
          for (let i = 0; i < pCount; i++) {
            core.setParameterValueByIndex(i, core.getParameterDefaultValue(i));
          }
        } else if (core._parameterDefaultValues && core._parameterValues) {
          const len = Math.min(core._parameterDefaultValues.length, core._parameterValues.length);
          for (let i = 0; i < len; i++) {
            core._parameterValues[i] = core._parameterDefaultValues[i];
          }
        }
        const savedParts = Array.isArray(state.defaultPartOpacities) ? state.defaultPartOpacities : null;
        if (typeof core.getPartCount === "function" && typeof core.setPartOpacityByIndex === "function") {
          const partCount = core.getPartCount();
          for (let i = 0; i < partCount; i++) {
            const val = savedParts && typeof savedParts[i] === "number" ? savedParts[i] : 1;
            core.setPartOpacityByIndex(i, val);
          }
        } else if (core._partOpacities) {
          for (let i = 0; i < core._partOpacities.length; i++) {
            core._partOpacities[i] = savedParts && typeof savedParts[i] === "number" ? savedParts[i] : 1;
          }
        }
        if (typeof core.update === "function") {
          core.update();
        }
      }
    } catch (_) {}
    if (state.model) {
      state.model.visible = true;
      state.model.alpha = 1;
    }
  }

  function playMotionGroup(groupName, opts = {}) {
    const actualGroup = findMotionGroupCI(groupName);
    if (!actualGroup || !state.model) return false;
    const token = state.loadingToken;
    const loop = opts.loop !== undefined ? Boolean(opts.loop) : isIdleGroupName(actualGroup);
    const nextGroup = opts.nextGroup !== undefined ? opts.nextGroup : (loop ? "" : resolveIdleGroup());
    const pendingSteps = Array.isArray(opts.pendingSteps) ? opts.pendingSteps.slice() : [];
    const onComplete = typeof opts.onComplete === "function" ? opts.onComplete : null;

    els.motionBadge.textContent = `MOTION: ${actualGroup}${loop ? " · LOOP" : ""}`;
    state.motionPlayback = {
      token,
      group: actualGroup,
      loop,
      nextGroup,
      pendingSteps,
      onComplete,
      started: false,
      elapsedSec: 0,
      minHoldSec: 0.22,
    };

    state.motionQueue = state.motionQueue
      .then(async () => {
        if (token !== state.loadingToken || !state.model) return;
        const manager = state.model.internalModel && state.model.internalModel.motionManager;
        if (!manager) return;
        const motion = await manager.loadMotion(actualGroup, 0);
        if (token !== state.loadingToken || !state.model || !motion) return;
        try {
          if (typeof motion.setIsLoop === "function") motion.setIsLoop(loop);
        } catch (_) {}
        manager.stopAllMotions();
        const priority = (window.PIXI && window.PIXI.live2d && window.PIXI.live2d.MotionPriority && window.PIXI.live2d.MotionPriority.FORCE) || 3;
        await manager.startMotion(actualGroup, 0, priority);
        if (state.motionPlayback && state.motionPlayback.token === token && state.motionPlayback.group === actualGroup) {
          state.motionPlayback.started = true;
          state.motionPlayback.elapsedSec = 0;
        }
      })
      .catch(() => {});
    return true;
  }

  function onPixiTick() {
    const pb = state.motionPlayback;
    if (!pb || pb.loop || !pb.started || !state.model) return;
    if (pb.token !== state.loadingToken) {
      state.motionPlayback = null;
      return;
    }
    const dt = state.pixiApp && state.pixiApp.ticker ? Math.min(state.pixiApp.ticker.deltaMS / 1000, 0.25) : 0.016;
    pb.elapsedSec += dt;
    if (pb.elapsedSec < pb.minHoldSec) return;
    const manager = state.model.internalModel && state.model.internalModel.motionManager;
    if (!manager || typeof manager.isFinished !== "function") return;
    if (manager.isFinished()) {
      const steps = pb.pendingSteps;
      const next = pb.nextGroup;
      const onComplete = pb.onComplete;
      state.motionPlayback = null;
      if (steps && steps.length > 0) {
        const first = steps[0];
        playMotionGroup(first.group, {
          loop: Boolean(first.loop),
          pendingSteps: steps.slice(1),
          nextGroup: next,
          onComplete,
        });
      } else {
        if (onComplete) {
          try { onComplete(); } catch (_) {}
        }
        if (next) {
          playMotionGroup(next, { loop: true, nextGroup: "" });
        }
      }
    }
  }

  function playTriggerAction(trigKey, extraOpts = {}) {
    const entry = state.activeModel;
    if (!entry || !Array.isArray(entry.triggers)) return false;
    const trig = entry.triggers.find(
      (t) => String(t.param1) === String(trigKey) || t.name === trigKey
    );
    if (!trig || !Array.isArray(trig.steps) || trig.steps.length === 0) return false;
    const first = trig.steps[0];
    return playMotionGroup(first.group, {
      loop: Boolean(first.loop),
      pendingSteps: trig.steps.slice(1),
      nextGroup: extraOpts.nextGroup !== undefined ? extraOpts.nextGroup : resolveIdleGroup(),
      onComplete: extraOpts.onComplete,
    });
  }

  function resolveRuleValue(eventId) {
    ensureRuleConfigMaps();
    const modelId = getActiveModelId();
    const perModel = (modelId && state.config.perModelRules[modelId]) || {};
    if (perModel[eventId] && perModel[eventId] !== "inherit") {
      return perModel[eventId];
    }
    const globalVal = state.config.globalRules[eventId];
    if (globalVal) return globalVal;
    const slot = EVENT_SLOTS.find((s) => s.id === eventId);
    return slot ? slot.defaultAction : "auto";
  }

  function playRandomMotion() {
    const groups = getModelMotionGroups();
    if (groups.length === 0) return false;
    const nonIdle = groups.filter((g) => !isIdleGroupName(g));
    const pool = nonIdle.length > 0 ? nonIdle : groups;
    const pick = pool[Math.floor(Math.random() * pool.length)];
    return playMotionGroup(pick, { loop: isIdleGroupName(pick), nextGroup: resolveIdleGroup() });
  }

  function triggerEventAction(eventId, forcedValue, extraOpts = {}) {
    if (!state.model || !state.activeModel) return false;
    const action = forcedValue || resolveRuleValue(eventId);
    if (!action || action === "none") return false;

    const nextFallback = extraOpts.nextGroup !== undefined ? extraOpts.nextGroup : resolveIdleGroup();
    const onComplete = extraOpts.onComplete;

    if (action === "random") {
      const groups = getModelMotionGroups().filter((g) => !isIdleGroupName(g));
      if (groups.length > 0) {
        const pick = groups[Math.floor(Math.random() * groups.length)];
        return playMotionGroup(pick, { loop: false, nextGroup: nextFallback, onComplete });
      }
      return playRandomMotion();
    }
    if (action.startsWith("group:")) {
      const grp = action.slice(6);
      return playMotionGroup(grp, {
        loop: extraOpts.forceOneShot ? false : isIdleGroupName(grp),
        nextGroup: nextFallback,
        onComplete,
      });
    }
    if (action.startsWith("trigger:")) {
      return playTriggerAction(action.slice(8), extraOpts);
    }

    // action === "auto"
    const inGroup = findMotionGroupCI("In");
    const idleGroup = resolveIdleGroup();
    if (eventId === "onAppOpen") {
      if (inGroup) {
        return playMotionGroup(inGroup, { loop: false, nextGroup: idleGroup, onComplete });
      }
      if (idleGroup) {
        return playMotionGroup(idleGroup, { loop: true, nextGroup: "" });
      }
      return playRandomMotion();
    }
    if (eventId === "onResume") {
      if (idleGroup) {
        return playMotionGroup(idleGroup, { loop: true, nextGroup: "" });
      }
      return inGroup ? playMotionGroup(inGroup, { loop: false, nextGroup: "" }) : false;
    }
    if (eventId === "onConfirm") {
      const outGroup = findMotionGroupCI("Out")
        || findMotionGroupCI("Exit")
        || findMotionGroupCI("Ok")
        || findMotionGroupCI("Confirm");
      if (outGroup) {
        return playMotionGroup(outGroup, {
          loop: false,
          nextGroup: extraOpts.nextGroup !== undefined ? extraOpts.nextGroup : idleGroup,
          onComplete,
        });
      }
      return false;
    }
    if (eventId === "onCharTap") {
      const preferred = ["Ok", "TapBody", "R_Verygood", "R_Good", "In"]
        .map((g) => findMotionGroupCI(g))
        .filter(Boolean);
      if (preferred.length > 0) {
        const pick = preferred[Math.floor(Math.random() * preferred.length)];
        return playMotionGroup(pick, { loop: false, nextGroup: idleGroup });
      }
      return playRandomMotion();
    }
    return false;
  }

  function renderRulesList() {
    if (!els.eventRulesList) return;
    ensureRuleConfigMaps();
    els.eventRulesList.innerHTML = "";
    const active = state.activeModel;
    const isCharScope = state.rulesScope === "char" && Boolean(active);
    els.rulesScopeCharBtn.classList.toggle("active", isCharScope);
    els.rulesScopeGlobalBtn.classList.toggle("active", !isCharScope);
    els.rulesScopeCharBtn.disabled = !active;
    els.rulesSubtitle.textContent = isCharScope
      ? `対象: ${active.name}（個別設定）`
      : "対象: 全キャラ共通のデフォルト設定";

    const currentMap = isCharScope
      ? (state.config.perModelRules[active.id] || {})
      : state.config.globalRules;

    EVENT_SLOTS.forEach((slot) => {
      const card = document.createElement("div");
      card.className = "rule-card";

      const head = document.createElement("div");
      head.className = "rule-head";
      const left = document.createElement("div");
      left.innerHTML = `<div class="rule-label"></div><div class="rule-desc"></div>`;
      left.querySelector(".rule-label").textContent = slot.label;
      left.querySelector(".rule-desc").textContent = slot.desc;

      const testBtn = document.createElement("button");
      testBtn.type = "button";
      testBtn.className = "chip-btn pink";
      testBtn.textContent = "TEST";
      testBtn.addEventListener("click", () => {
        if (!state.model) {
          showToast("先にLive2Dキャラを読み込んでください");
          return;
        }
        const ok = triggerEventAction(slot.id);
        if (!ok) showToast("「再生しない」または該当モーションがありません");
      });
      head.appendChild(left);
      head.appendChild(testBtn);

      const select = document.createElement("select");
      select.className = "rule-select";
      const options = [];
      if (isCharScope) {
        options.push({ value: "inherit", label: "共通デフォルトに従う" });
      }
      options.push(
        { value: "auto", label: "自動（標準モーション）" },
        { value: "none", label: "再生しない" },
        { value: "random", label: "ランダム再生" }
      );

      if (isCharScope && state.model) {
        getModelMotionGroups().forEach((g) => {
          options.push({ value: `group:${g}`, label: `モーション: ${g}` });
        });
        if (active && Array.isArray(active.triggers)) {
          active.triggers.forEach((t) => {
            options.push({
              value: `trigger:${t.param1}`,
              label: `特殊演出: ${String(t.name || t.param1).replace(/^LIVE2D_/, "")}`,
            });
          });
        }
      } else {
        ["In", "Idle", "Ok", "Out", "R_Verygood", "R_Good", "R_Bad"].forEach((g) => {
          options.push({ value: `group:${g}`, label: `標準モーション: ${g}` });
        });
      }

      options.forEach((opt) => {
        const el = document.createElement("option");
        el.value = opt.value;
        el.textContent = opt.label;
        select.appendChild(el);
      });

      const savedVal = currentMap[slot.id] || (isCharScope ? "inherit" : slot.defaultAction);
      select.value = options.some((o) => o.value === savedVal) ? savedVal : options[0].value;

      select.addEventListener("change", () => {
        ensureRuleConfigMaps();
        if (isCharScope && active) {
          if (!state.config.perModelRules[active.id]) {
            state.config.perModelRules[active.id] = {};
          }
          state.config.perModelRules[active.id][slot.id] = select.value;
        } else {
          state.config.globalRules[slot.id] = select.value;
        }
        saveConfig();
      });

      card.appendChild(head);
      card.appendChild(select);
      els.eventRulesList.appendChild(card);
    });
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
        playMotionGroup(group, { loop: isIdleGroupName(group), nextGroup: resolveIdleGroup() });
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
    state.isLoadingModel = true;
    state.needsModelReload = false;
    state.playedOutMotion = false;
    state.skipResumeActionUntilMs = 0;
    state.motionQueue = Promise.resolve();
    resumeRendering();
    disposeModel();
    try {
      const rel = entry.modelRelPath.replace(/^\/+/, "");
      const url = `${LIVE2D_BASE}${rel}`;
      const loaded = await window.PIXI.live2d.Live2DModel.from(url, {
        autoInteract: false,
        autoUpdate: true,
        idleMotionGroup: MANUAL_IDLE,
        motionPreload: "NONE",
      });
      if (token !== state.loadingToken) {
        try {
          loaded.destroy({ children: true, texture: true, baseTexture: true });
        } catch (_) {}
        runTextureGcOnly();
        return;
      }
      state.isLoadingModel = false;
      state.model = loaded;
      state.activeModel = entry;
      state.defaultPartOpacities = snapshotDefaultPartOpacities(loaded);
      state.config.selectedModelId = entry.id;
      saveConfig();
      loaded.visible = true;
      loaded.alpha = 1;
      app.stage.addChild(loaded);
      fitModel();
      resumeRendering();
      if (state.layoutAdjustActive) renderLayoutControls();
      setFallbackVisible(false);
      els.charNameLabel.textContent = entry.name;
      els.motionBadge.textContent = "LIVE2D ACTIVE";
      renderMotionChips();
      if (els.rulesModal && !els.rulesModal.classList.contains("hidden")) renderRulesList();
      triggerEventAction("onAppOpen");
    } catch (err) {
      if (token === state.loadingToken) state.isLoadingModel = false;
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
    if (els.btnOpenRules) {
      els.btnOpenRules.addEventListener("click", () => {
        els.motionPanel.classList.add("hidden");
        if (!state.activeModel) state.rulesScope = "global";
        renderRulesList();
        els.rulesModal.classList.remove("hidden");
      });
    }
    if (els.rulesScopeCharBtn) {
      els.rulesScopeCharBtn.addEventListener("click", () => {
        if (!state.activeModel) return;
        state.rulesScope = "char";
        renderRulesList();
      });
    }
    if (els.rulesScopeGlobalBtn) {
      els.rulesScopeGlobalBtn.addEventListener("click", () => {
        state.rulesScope = "global";
        renderRulesList();
      });
    }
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
        triggerEventAction("onCharTap");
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
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) {
      pauseRendering();
    } else {
      state.sectionLaunching = false;
      resumeRendering();
      if (!ensureActiveModelVisible()) {
        recoverFromOutIfNeeded();
      }
    }
  });
  function recoverFromOutIfNeeded() {
    if (!state.playedOutMotion || !state.model) return false;
    state.playedOutMotion = false;
    state.skipResumeActionUntilMs = Date.now() + 2500;
    state.motionPlayback = null;
    state.motionQueue = Promise.resolve();
    resetModelParametersToDefault();
    fitModel();
    const inGroup = findMotionGroupCI("In");
    const idleGroup = resolveIdleGroup();
    if (inGroup) {
      playMotionGroup(inGroup, { loop: false, nextGroup: idleGroup });
    } else if (idleGroup) {
      playMotionGroup(idleGroup, { loop: true, nextGroup: "" });
    }
    return true;
  }

  window.onLunarMenuResume = function (payload) {
    state.sectionLaunching = false;
    resumeRendering();
    if (payload && Array.isArray(payload.sections)) {
      state.sections = payload.sections;
      renderSections();
    }
    if (ensureActiveModelVisible()) return;
    if (recoverFromOutIfNeeded()) return;
    if (state.model) {
      fitModel();
      const inCooldown = Date.now() < (state.skipResumeActionUntilMs || 0);
      const playingOneShot = Boolean(state.motionPlayback && !state.motionPlayback.loop);
      if (!inCooldown && !playingOneShot) {
        state.model.visible = true;
        state.model.alpha = 1;
        triggerEventAction("onResume");
      }
    }
  };
  window.onLunarMenuPause = function () {
    pauseRendering();
  };
  window.onLunarMenuTrimMemory = function () {
    runTextureGcOnly();
  };
  window.handleLunarBack = function () {
    if (state.layoutAdjustActive) {
      closeLayoutAdjust();
      return true;
    }
    if (els.rulesModal && !els.rulesModal.classList.contains("hidden")) {
      els.rulesModal.classList.add("hidden");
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
          globalRules: rawCfg.globalRules && typeof rawCfg.globalRules === "object" ? { ...rawCfg.globalRules } : {},
          perModelRules: rawCfg.perModelRules && typeof rawCfg.perModelRules === "object" ? { ...rawCfg.perModelRules } : {},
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
