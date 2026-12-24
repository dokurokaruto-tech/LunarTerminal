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
    stageWrap: document.getElementById("stageWrap"),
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
    btnOpenDiag: document.getElementById("btnOpenDiag"),
    diagModal: document.getElementById("diagModal"),
    diagSummary: document.getElementById("diagSummary"),
    diagLogPre: document.getElementById("diagLogPre"),
    btnDiagCopy: document.getElementById("btnDiagCopy"),
    btnDiagRecover: document.getElementById("btnDiagRecover"),
    btnDiagClear: document.getElementById("btnDiagClear"),
    btnOpenThumbStudio: document.getElementById("btnOpenThumbStudio"),
    thumbStudio: document.getElementById("thumbStudio"),
    studioCharTitle: document.getElementById("studioCharTitle"),
    btnCloseStudio: document.getElementById("btnCloseStudio"),
    studioFrame: document.getElementById("studioFrame"),
    studioTimeBadge: document.getElementById("studioTimeBadge"),
    studioMotionStatus: document.getElementById("studioMotionStatus"),
    studioMotionChips: document.getElementById("studioMotionChips"),
    studioTimeReadout: document.getElementById("studioTimeReadout"),
    btnStudioPlayPause: document.getElementById("btnStudioPlayPause"),
    btnStudioStepBackFast: document.getElementById("btnStudioStepBackFast"),
    btnStudioStepBack: document.getElementById("btnStudioStepBack"),
    btnStudioStepFwd: document.getElementById("btnStudioStepFwd"),
    btnStudioStepFwdFast: document.getElementById("btnStudioStepFwdFast"),
    studioTimeSlider: document.getElementById("studioTimeSlider"),
    studioZoomSlider: document.getElementById("studioZoomSlider"),
    studioPanXSlider: document.getElementById("studioPanXSlider"),
    studioPanYSlider: document.getElementById("studioPanYSlider"),
    studioZoomVal: document.getElementById("studioZoomVal"),
    studioPanXVal: document.getElementById("studioPanXVal"),
    studioPanYVal: document.getElementById("studioPanYVal"),
    btnStudioCapture: document.getElementById("btnStudioCapture"),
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
    pendingReloadModelId: null,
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
      perModelOutTimings: {},
    },
    outTimings: {},
    thumbnails: {},
    rosterFilter: "all",
    selectedGroupVariant: {},
    autoThumbAttempted: new Set(),
    autoThumbTimer: null,
    studio: {
      active: false,
      group: "",
      durationSec: 4.0,
      timeSec: 0,
      frozen: false,
      zoom: 135,
      panX: 0,
      panY: 14,
      bgMode: "theme",
      drag: null,
      seekToken: 0,
      pendingEntry: null,
    },
    toastTimer: null,
    toastHideAtMs: 0,
    swipeStartY: null,
    swipeStartX: null,
    lastFitRendererW: 0,
    lastFitRendererH: 0,
    lastObservedInnerW: 0,
    lastObservedInnerH: 0,
    relayoutRafId: 0,
    relayoutTimers: [],
    stageResizeObserver: null,
  };

  function hideToast() {
    clearTimeout(state.toastTimer);
    state.toastTimer = null;
    state.toastHideAtMs = 0;
    if (els.toast) {
      els.toast.classList.add("hidden");
      els.toast.style.display = "none";
      els.toast.textContent = "";
    }
  }

  function showToast(msg) {
    if (!msg || !els.toast) return;
    els.toast.textContent = String(msg);
    els.toast.style.display = "";
    els.toast.classList.remove("hidden");
    clearTimeout(state.toastTimer);
    state.toastHideAtMs = Date.now() + 2400;
    state.toastTimer = setTimeout(hideToast, 2400);
  }

  function applyInsets(insets) {
    if (!insets) return;
    if (typeof insets.top === "number") {
      document.documentElement.style.setProperty("--inset-top", `${Math.max(12, insets.top)}px`);
    }
    if (typeof insets.bottom === "number") {
      document.documentElement.style.setProperty("--inset-bottom", `${Math.max(8, insets.bottom)}px`);
    }
    if (state.pixiApp && state.model && typeof scheduleViewportRelayout === "function") {
      scheduleViewportRelayout();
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
    if (bridge && typeof bridge.setSystemBarTone === "function") {
      try { bridge.setSystemBarTone(clean); } catch (_) {}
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
          diagLog("OPEN_SECTION", `key=${sec.key} active=${state.activeModel ? state.activeModel.id : "none"}`);
          if (bridge && typeof bridge.openSection === "function") {
            bridge.openSection(sec.key);
          } else if (state.shutter) {
            state.shutter.play("shutter0", { durationMs: 700 });
            showToast(`${meta.title} LAUNCH`);
          }
          setTimeout(() => { state.sectionLaunching = false; }, 600);
        };
        const outEndSec = getEffectiveOutEndSec(state.activeModel);
        const played = triggerEventAction("onConfirm", undefined, {
          nextGroup: "",
          forceOneShot: true,
          maxDurationSec: outEndSec || 0,
          onComplete: proceed,
        });
        if (played) {
          state.playedOutMotion = true;
          const safetyMs = outEndSec ? Math.max(400, Math.round(outEndSec * 1000) + 350) : 1800;
          safetyTimer = setTimeout(proceed, safetyMs);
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
      const displayName = formatModelDisplayName(item, id, folder);
      const entryObj = {
        id: id,
        name: displayName,
        folder: folder,
        rigGroupId: String(item.rigGroupId || folder).trim() || folder,
        rigGroupName: String(item.rigGroupName || displayName).trim() || displayName,
        variantLabel: String(item.variantLabel || "").trim(),
        isDefaultVariant: item.isDefaultVariant !== false,
        modelRelPath: modelRel,
        // ローカルスキャン結果がある場合はフォルダ単位ではなく model3.json 実在単位で判定する
        // （既存フォルダに新衣装が追加された際に未DLの衣装をLOCAL誤認しないため）
        downloaded: (state.localRawModels.length === 0) && state.downloadedFolders.has(folder) && Boolean(modelRel),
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
      const displayName = formatModelDisplayName(m, id, folder);
      const entryObj = {
        id: id,
        name: displayName,
        folder: folder,
        rigGroupId: String(m.rigGroupId || folder).trim() || folder,
        rigGroupName: String(m.rigGroupName || displayName).trim() || displayName,
        variantLabel: String(m.variantLabel || "").trim(),
        isDefaultVariant: m.isDefaultVariant !== false,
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
    if (status && status.thumbnails && typeof status.thumbnails === "object") {
      state.thumbnails = status.thumbnails;
    }
    if (status && status.outTimings && typeof status.outTimings === "object") {
      state.outTimings = mergeOutTimingMaps(state.outTimings, status.outTimings);
      if (state.config && typeof state.config === "object") {
        state.config.perModelOutTimings = mergeOutTimingMaps(state.config.perModelOutTimings, state.outTimings);
      }
    }
    rebuildModels();
  }

  function getThumbnailUrlForModel(entry) {
    if (!entry || !state.thumbnails) return "";
    const idKey = String(entry.id || "").toLowerCase();
    const folderKey = String(entry.folder || "").toLowerCase();
    const hit = (idKey && state.thumbnails[idKey]) || (folderKey && state.thumbnails[folderKey]);
    if (!hit || !hit.path) return "";
    const clean = String(hit.path).replace(/^\/+/, "");
    const ver = hit.mtime ? `?v=${hit.mtime}` : "";
    return `${LIVE2D_BASE}${clean}${ver}`;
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

  const DIAG_STORAGE_KEY = "vw_live2d_diag_v1";
  const DIAG_MAX_ENTRIES = 160;
  const LOAD_WATCHDOG_MS = 10000;
  const diagEntries = (() => {
    try {
      const raw = localStorage.getItem(DIAG_STORAGE_KEY);
      const arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr.slice(-DIAG_MAX_ENTRIES) : [];
    } catch (_) {
      return [];
    }
  })();
  let diagSaveTimer = null;

  function formatDiagTime(date) {
    const pad = (n, len = 2) => String(n).padStart(len, "0");
    return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}.${pad(date.getMilliseconds(), 3)}`;
  }

  function getPixiCacheStats() {
    try {
      const u = window.PIXI && window.PIXI.utils;
      const texKeys = u && u.TextureCache ? Object.keys(u.TextureCache) : [];
      const baseKeys = u && u.BaseTextureCache ? Object.keys(u.BaseTextureCache) : [];
      let destroyedBase = 0;
      for (const k of baseKeys) {
        const bt = u.BaseTextureCache[k];
        if (!bt || bt.destroyed || !bt.valid) destroyedBase++;
      }
      return { tex: texKeys.length, base: baseKeys.length, invalidBase: destroyedBase };
    } catch (_) {
      return { tex: -1, base: -1, invalidBase: -1 };
    }
  }

  function diagLog(tag, detail) {
    try {
      const ts = formatDiagTime(new Date());
      const msg = typeof detail === "string" ? detail : JSON.stringify(detail || {});
      diagEntries.push(`[${ts}] ${tag} | ${msg}`);
      if (diagEntries.length > DIAG_MAX_ENTRIES) {
        diagEntries.splice(0, diagEntries.length - DIAG_MAX_ENTRIES);
      }
      if (!diagSaveTimer) {
        diagSaveTimer = setTimeout(() => {
          diagSaveTimer = null;
          try {
            localStorage.setItem(DIAG_STORAGE_KEY, JSON.stringify(diagEntries.slice(-DIAG_MAX_ENTRIES)));
          } catch (_) {}
        }, 400);
      }
      if (els.diagModal && !els.diagModal.classList.contains("hidden")) {
        renderDiagModal();
      }
    } catch (_) {}
  }

  function buildDiagSummaryLine() {
    const cache = getPixiCacheStats();
    const glLost = isGlContextLost();
    const tickerStarted = Boolean(state.pixiApp && state.pixiApp.ticker && state.pixiApp.ticker.started);
    const sharedStarted = Boolean(window.PIXI && window.PIXI.Ticker && window.PIXI.Ticker.shared && window.PIXI.Ticker.shared.started);
    const activeId = state.activeModel ? state.activeModel.id : "none";
    return `active=${activeId} | loading=${state.isLoadingModel} | glLost=${glLost} | ticker=${tickerStarted}/${sharedStarted} | hidden=${document.hidden} | cache=${cache.tex}/${cache.base}(bad:${cache.invalidBase})`;
  }

  function buildDiagReportText() {
    const header = [
      `=== VIVID WAVE Live2D Diagnostics ===`,
      `Time: ${new Date().toISOString()}`,
      `Summary: ${buildDiagSummaryLine()}`,
      `UA: ${navigator.userAgent}`,
      `--- Recent Events (${diagEntries.length}) ---`,
    ];
    return header.concat(diagEntries).join("\n");
  }

  function renderDiagModal() {
    if (els.diagSummary) {
      els.diagSummary.textContent = buildDiagSummaryLine();
    }
    if (els.diagLogPre) {
      els.diagLogPre.textContent = diagEntries.length
        ? diagEntries.slice().reverse().join("\n")
        : "(ログはまだありません)";
    }
  }

  function openDiagModal() {
    if (!els.diagModal) return;
    renderDiagModal();
    els.diagModal.classList.remove("hidden");
  }

  function purgeStalePixiCaches(folderName, forceAllLive2d) {
    let removed = 0;
    try {
      const u = window.PIXI && window.PIXI.utils;
      if (!u) return 0;
      const folderNeedle = folderName ? `/live2d/${folderName}/` : "";
      if (u.TextureCache) {
        for (const key of Object.keys(u.TextureCache)) {
          const tex = u.TextureCache[key];
          const bt = tex && tex.baseTexture;
          const isStale = !tex || tex.destroyed || !bt || bt.destroyed || !bt.valid;
          const matchesTarget = (folderNeedle && key.includes(folderNeedle)) || (forceAllLive2d && key.includes("/live2d/"));
          if (isStale || matchesTarget) {
            try {
              if (tex && !tex.destroyed) tex.destroy(false);
            } catch (_) {}
            delete u.TextureCache[key];
            removed++;
          }
        }
      }
      if (u.BaseTextureCache) {
        for (const key of Object.keys(u.BaseTextureCache)) {
          const bt = u.BaseTextureCache[key];
          const isStale = !bt || bt.destroyed || !bt.valid;
          const matchesTarget = (folderNeedle && key.includes(folderNeedle)) || (forceAllLive2d && key.includes("/live2d/"));
          if (isStale || matchesTarget) {
            try {
              if (bt && !bt.destroyed) bt.destroy();
            } catch (_) {}
            delete u.BaseTextureCache[key];
            removed++;
          }
        }
      }
    } catch (_) {}
    return removed;
  }

  function forceRecreatePixiApp(reason) {
    diagLog("PIXI_RECREATE", reason || "manual");
    disposeModel();
    purgeStalePixiCaches("", true);
    if (state.pixiApp) {
      try {
        if (state.pixiApp.ticker && state.tickerBound) {
          state.pixiApp.ticker.remove(onPixiTick);
        }
        state.pixiApp.destroy(false, { children: true, texture: false, baseTexture: false });
      } catch (_) {}
      state.pixiApp = null;
      state.tickerBound = false;
    }
    return ensurePixiApp();
  }

  window.addEventListener("error", (ev) => {
    diagLog("JS_ERROR", `${ev.message || "error"} @ ${ev.filename || ""}:${ev.lineno || 0}`);
  });
  window.addEventListener("unhandledrejection", (ev) => {
    const r = ev && ev.reason;
    diagLog("UNHANDLED_REJ", r && r.message ? r.message : String(r || "unknown"));
  });

  let initialContentReadySent = false;
  function notifyMenuContentReady(reason) {
    if (initialContentReadySent) return;
    initialContentReadySent = true;
    diagLog("CONTENT_READY", reason || "ready");
    const fire = () => {
      try {
        if (bridge && typeof bridge.notifyContentReady === "function") {
          bridge.notifyContentReady();
        }
      } catch (_) {}
    };
    if (typeof requestAnimationFrame === "function") {
      requestAnimationFrame(() => requestAnimationFrame(fire));
    } else {
      setTimeout(fire, 32);
    }
  }

  function setModelAutoUpdate(model, enabled) {
    if (!model) return;
    const next = Boolean(enabled);
    if (Boolean(model.autoUpdate) === next) return;
    model.autoUpdate = next;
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
    diagLog("DISPOSE", `active=${state.activeModel ? state.activeModel.id : "none"}`);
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
      const initDims = getStageViewportSize();
      state.pixiApp = new window.PIXI.Application({
        view: els.live2dCanvas,
        width: initDims.w,
        height: initDims.h,
        autoStart: true,
        transparent: true,
        backgroundAlpha: 0,
        antialias: true,
        preserveDrawingBuffer: false,
        resolution: Math.min(window.devicePixelRatio || 1, 2),
      });
      syncPixiRendererSize();
      if (!state.tickerBound && state.pixiApp && state.pixiApp.ticker) {
        state.tickerBound = true;
        state.pixiApp.ticker.add(onPixiTick);
      }
      if (els.live2dCanvas && !els.live2dCanvas.__vwContextBound) {
        els.live2dCanvas.__vwContextBound = true;
        els.live2dCanvas.addEventListener("webglcontextlost", (ev) => {
          ev.preventDefault();
          diagLog("GL_LOST", `loading=${state.isLoadingModel} active=${state.activeModel ? state.activeModel.id : "none"}`);
          state.loadingToken++;
          state.isLoadingModel = false;
          state.needsModelReload = Boolean(state.activeModel);
          disposeModel();
          setFallbackVisible(true);
          els.motionBadge.textContent = "WEBGL RECOVERING";
        });
        els.live2dCanvas.addEventListener("webglcontextrestored", () => {
          diagLog("GL_RESTORED", `needsReload=${state.needsModelReload} active=${state.activeModel ? state.activeModel.id : "none"}`);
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
    return Math.max(50, Math.min(300, Math.round(Number(v) || 100)));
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

  function findRigGroupLayoutValue(map, entry) {
    if (!map || !entry) return undefined;
    if (entry.id && typeof map[entry.id] === "number") {
      return { value: map[entry.id], inheritedFromRig: false };
    }
    const gid = entry.rigGroupId;
    if (gid) {
      for (const m of state.models) {
        if (m.rigGroupId === gid && m.id !== entry.id && typeof map[m.id] === "number") {
          return { value: map[m.id], inheritedFromRig: true };
        }
      }
    }
    return undefined;
  }

  function getEffectiveScalePercent() {
    ensureLayoutConfigMaps();
    const hit = findRigGroupLayoutValue(state.config.perModelScale, state.activeModel);
    if (hit) return clampScale(hit.value);
    return clampScale(state.config.globalScale);
  }

  function getEffectiveOffsetX() {
    ensureLayoutConfigMaps();
    const hit = findRigGroupLayoutValue(state.config.perModelOffsetX, state.activeModel);
    if (hit) return clampOffset(hit.value);
    return clampOffset(state.config.globalOffsetX);
  }

  function getEffectiveOffsetY() {
    ensureLayoutConfigMaps();
    const hit = findRigGroupLayoutValue(state.config.perModelOffsetY, state.activeModel);
    if (hit) return clampOffset(hit.value);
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
      const hitS = findRigGroupLayoutValue(state.config.perModelScale, active);
      const hitX = findRigGroupLayoutValue(state.config.perModelOffsetX, active);
      const hitY = findRigGroupLayoutValue(state.config.perModelOffsetY, active);
      const hasOwnCustom = typeof state.config.perModelScale[id] === "number"
        || typeof state.config.perModelOffsetX[id] === "number"
        || typeof state.config.perModelOffsetY[id] === "number";
      const hasRigInherited = !hasOwnCustom && Boolean(
        (hitS && hitS.inheritedFromRig) || (hitX && hitX.inheritedFromRig) || (hitY && hitY.inheritedFromRig)
      );
      const hasCustom = hasOwnCustom;
      scaleVal = hitS ? clampScale(hitS.value) : gScale;
      xVal = hitX ? clampOffset(hitX.value) : gX;
      yVal = hitY ? clampOffset(hitY.value) : gY;
      els.layoutDockSub.textContent = hasOwnCustom
        ? `対象: ${active.name}（個別設定中）`
        : hasRigInherited
          ? `対象: ${active.name}（同骨格から継承中）`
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
    state.pinchState = null;
    if (state.layoutPointers) state.layoutPointers.clear();
    document.body.classList.remove("layout-adjust-mode");
    els.layoutGuide.classList.add("hidden");
    els.layoutDock.classList.add("hidden");
  }

  function getStageViewportSize() {
    const wrap = els.stageWrap;
    let w = 0;
    let h = 0;
    if (wrap && typeof wrap.getBoundingClientRect === "function") {
      const rect = wrap.getBoundingClientRect();
      if (rect.width >= 1 && rect.height >= 1) {
        w = Math.round(rect.width);
        h = Math.round(rect.height);
      }
    }
    if (w <= 0 || h <= 0) {
      w = Math.round(window.innerWidth || document.documentElement.clientWidth || 360);
      h = Math.round(window.innerHeight || document.documentElement.clientHeight || 720);
    }
    return { w: Math.max(1, w), h: Math.max(1, h) };
  }

  function syncPixiRendererSize() {
    const app = state.pixiApp;
    if (!app || !app.renderer) return null;
    const { w: targetW, h: targetH } = getStageViewportSize();
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const curRes = app.renderer.resolution || 1;
    const curW = Math.round(app.renderer.width / curRes);
    const curH = Math.round(app.renderer.height / curRes);
    const resChanged = Math.abs(curRes - dpr) > 0.01;
    if (resChanged) {
      try { app.renderer.resolution = dpr; } catch (_) {}
    }
    if (curW !== targetW || curH !== targetH || resChanged) {
      try {
        app.renderer.resize(targetW, targetH);
      } catch (_) {}
    }
    const sw = app.renderer.width / (app.renderer.resolution || 1);
    const sh = app.renderer.height / (app.renderer.resolution || 1);
    state.lastFitRendererW = app.renderer.width;
    state.lastFitRendererH = app.renderer.height;
    state.lastObservedInnerW = Math.round(window.innerWidth || document.documentElement.clientWidth || 0);
    state.lastObservedInnerH = Math.round(window.innerHeight || document.documentElement.clientHeight || 0);
    return { sw, sh };
  }

  function applyActiveStageLayout() {
    if (state.bg && typeof state.bg.resize === "function") {
      try { state.bg.resize(); } catch (_) {}
    }
    if (!state.pixiApp) return;
    syncPixiRendererSize();
    if (state.model) {
      if (state.studio.active) {
        studioApplyFraming();
      } else {
        fitModel();
      }
    }
  }

  function scheduleViewportRelayout() {
    applyActiveStageLayout();
    if (state.relayoutRafId) {
      cancelAnimationFrame(state.relayoutRafId);
      state.relayoutRafId = 0;
    }
    if (state.relayoutTimers && state.relayoutTimers.length) {
      for (const id of state.relayoutTimers) clearTimeout(id);
      state.relayoutTimers.length = 0;
    }
    state.relayoutRafId = requestAnimationFrame(() => {
      state.relayoutRafId = 0;
      applyActiveStageLayout();
    });
    for (const delayMs of [120, 320]) {
      const tId = setTimeout(() => {
        applyActiveStageLayout();
      }, delayMs);
      state.relayoutTimers.push(tId);
    }
  }

  function fitModel() {
    const app = state.pixiApp;
    const model = state.model;
    if (!app || !model) return;
    const dims = syncPixiRendererSize();
    if (!dims) return;
    model.scale.set(1);
    model.anchor.set(0.5, 0.5);
    const sw = dims.sw;
    const sh = dims.sh;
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
    try {
      if (app.stage && app.renderer && (!app.ticker || !app.ticker.started)) {
        app.renderer.render(app.stage);
      }
    } catch (_) {}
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
    const raw = String(targetName).trim();
    if (!raw) return "";
    const groups = getModelMotionGroups();
    if (groups.includes(raw)) return raw;
    const lower = raw.toLowerCase();
    return groups.find((g) => String(g).trim().toLowerCase() === lower) || "";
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

  function sanitizeOutEndSec(raw) {
    if (raw === null || raw === undefined || raw === "") return null;
    const n = Number(raw);
    if (!Number.isFinite(n) || n <= 0) return null;
    const clamped = Math.max(0.15, Math.min(10.0, n));
    return Math.round(clamped * 100) / 100;
  }

  function mergeOutTimingMaps(baseMap, incomingMap) {
    const out = {};
    const srcA = baseMap && typeof baseMap === "object" ? baseMap : {};
    const srcB = incomingMap && typeof incomingMap === "object" ? incomingMap : {};
    const keys = new Set([...Object.keys(srcA), ...Object.keys(srcB)]);
    keys.forEach((k) => {
      if (!k) return;
      const a = srcA[k] && typeof srcA[k] === "object" ? srcA[k] : null;
      const b = srcB[k] && typeof srcB[k] === "object" ? srcB[k] : null;
      let winner = null;
      if (!a) winner = b;
      else if (!b) winner = a;
      else {
        const tsA = Number(a.updatedAt) || 0;
        const tsB = Number(b.updatedAt) || 0;
        if (tsA > tsB) winner = a;
        else if (tsB > tsA) winner = b;
        else winner = sanitizeOutEndSec(a.outEndSec) !== null ? a : b;
      }
      if (winner) {
        const sec = sanitizeOutEndSec(winner.outEndSec);
        const ts = Math.max(0, Math.round(Number(winner.updatedAt) || 0));
        if (ts > 0 || sec !== null) {
          out[k] = { outEndSec: sec, updatedAt: ts };
        }
      }
    });
    return out;
  }

  function getEffectiveOutEndSec(entry) {
    if (!entry || !entry.id) return null;
    const rec = state.outTimings && state.outTimings[entry.id];
    if (!rec || typeof rec !== "object") return null;
    return sanitizeOutEndSec(rec.outEndSec);
  }

  function getOutMotionDurationSec(entry) {
    const outGrp = findMotionGroupCI("Out") || findMotionGroupCI("Exit") || findMotionGroupCI("Ok");
    if (entry && outGrp) {
      const dur = getCatalogMotionDuration(entry, outGrp);
      if (Number.isFinite(dur) && dur > 0.25) return Math.round(dur * 100) / 100;
    }
    return 2.0;
  }

  function commitOutTiming(modelId, outEndSec) {
    if (!modelId) return;
    const safeSec = sanitizeOutEndSec(outEndSec);
    const ts = Date.now();
    const patch = { [modelId]: { outEndSec: safeSec, updatedAt: ts } };
    state.outTimings = mergeOutTimingMaps(state.outTimings, patch);
    if (!state.config.perModelOutTimings || typeof state.config.perModelOutTimings !== "object") {
      state.config.perModelOutTimings = {};
    }
    state.config.perModelOutTimings = mergeOutTimingMaps(state.config.perModelOutTimings, patch);
    saveConfig();
    if (bridge && typeof bridge.saveLive2dOutTiming === "function") {
      bridge.saveLive2dOutTiming(modelId, safeSec !== null ? safeSec : -1, ts);
    } else {
      const label = safeSec !== null ? `${safeSec.toFixed(2)}秒` : "標準（最後まで再生）";
      showToast(`Out終了タイミング(${label})を端末に保存しました`);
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

    setModelAutoUpdate(state.model, true);
    state.model.visible = true;
    state.model.alpha = 1;
    resumeRendering();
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
      minHoldSec: 0.12,
      maxDurationSec: (typeof opts.maxDurationSec === "number" && Number.isFinite(opts.maxDurationSec) && opts.maxDurationSec > 0)
        ? opts.maxDurationSec
        : 0,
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
    if (state.toastHideAtMs && Date.now() >= state.toastHideAtMs) {
      hideToast();
    }
    if (state.pixiApp && state.pixiApp.renderer && state.model) {
      const vw = Math.round(window.innerWidth || document.documentElement.clientWidth || 0);
      const vh = Math.round(window.innerHeight || document.documentElement.clientHeight || 0);
      if (
        (vw > 0 && vh > 0 && (vw !== state.lastObservedInnerW || vh !== state.lastObservedInnerH)) ||
        state.pixiApp.renderer.width !== state.lastFitRendererW ||
        state.pixiApp.renderer.height !== state.lastFitRendererH
      ) {
        applyActiveStageLayout();
      }
    }
    if (state.studio.active && !state.studio.frozen && state.model) {
      const dt = state.pixiApp && state.pixiApp.ticker ? Math.min(state.pixiApp.ticker.deltaMS / 1000, 0.25) : 0.016;
      const dur = Math.max(0.2, state.studio.durationSec || 4.0);
      state.studio.timeSec = (state.studio.timeSec + dt) % dur;
      if (els.studioTimeSlider) els.studioTimeSlider.value = state.studio.timeSec.toFixed(2);
      if (els.studioTimeReadout) els.studioTimeReadout.textContent = `${state.studio.timeSec.toFixed(2)}s / ${dur.toFixed(2)}s`;
      if (els.studioTimeBadge) els.studioTimeBadge.textContent = `${state.studio.group || "IDLE"} · ${state.studio.timeSec.toFixed(2)}s`;
      return;
    }
    const pb = state.motionPlayback;
    if (!pb || pb.loop || !pb.started || !state.model) return;
    if (pb.token !== state.loadingToken) {
      state.motionPlayback = null;
      return;
    }
    const dt = state.pixiApp && state.pixiApp.ticker ? Math.min(state.pixiApp.ticker.deltaMS / 1000, 0.25) : 0.016;
    pb.elapsedSec += dt;
    const hitCutoff = pb.maxDurationSec > 0 && pb.elapsedSec >= pb.maxDurationSec;
    if (!hitCutoff && pb.elapsedSec < pb.minHoldSec) return;
    const manager = state.model.internalModel && state.model.internalModel.motionManager;
    if (!manager || typeof manager.isFinished !== "function") return;
    if (hitCutoff || manager.isFinished()) {
      if (hitCutoff) {
        try { manager.stopAllMotions(); } catch (_) {}
      }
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

  function getEffectiveTriggers(entry) {
    if (!entry) return [];
    if (Array.isArray(entry.triggers) && entry.triggers.length > 0) return entry.triggers;
    const raw = state.catalogRawModels.find(
      (c) => String(c.id || "").toLowerCase() === String(entry.id || "").toLowerCase()
        || String(c.folder || "").toLowerCase() === String(entry.folder || "").toLowerCase()
    );
    return (raw && Array.isArray(raw.triggers)) ? raw.triggers : [];
  }

  function playTriggerAction(trigKey, extraOpts = {}) {
    const entry = state.activeModel;
    const triggers = getEffectiveTriggers(entry);
    if (triggers.length === 0) return false;
    const keyStr = String(trigKey || "").trim();
    const trig = triggers.find(
      (t) => String(t.param1) === keyStr || String(t.name || "") === keyStr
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
    const maxDurationSec = (eventId === "onConfirm" && typeof extraOpts.maxDurationSec === "number" && extraOpts.maxDurationSec > 0)
      ? extraOpts.maxDurationSec
      : 0;

    if (action === "random") {
      const groups = getModelMotionGroups().filter((g) => !isIdleGroupName(g));
      if (groups.length > 0) {
        const pick = groups[Math.floor(Math.random() * groups.length)];
        return playMotionGroup(pick, { loop: false, nextGroup: nextFallback, onComplete, maxDurationSec });
      }
      return playRandomMotion();
    }
    if (action.startsWith("group:")) {
      const grp = action.slice(6);
      return playMotionGroup(grp, {
        loop: extraOpts.forceOneShot ? false : isIdleGroupName(grp),
        nextGroup: nextFallback,
        onComplete,
        maxDurationSec,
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
          maxDurationSec,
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
        const activeTriggers = getEffectiveTriggers(active);
        if (activeTriggers.length > 0) {
          activeTriggers.forEach((t) => {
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

      const commitRuleSelection = () => {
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
      };
      select.addEventListener("change", commitRuleSelection);
      select.addEventListener("input", commitRuleSelection);

      testBtn.addEventListener("click", () => {
        if (!state.model) {
          showToast("先にLive2Dキャラを読み込んでください");
          return;
        }
        commitRuleSelection();
        const forced = select.value === "inherit" ? undefined : select.value;
        const ok = triggerEventAction(slot.id, forced);
        if (!ok) {
          if (forced && forced.startsWith("group:")) {
            showToast(`このキャラには「${forced.slice(6)}」がありません`);
          } else {
            showToast("「再生しない」または該当モーションがありません");
          }
        }
      });

      card.appendChild(head);
      card.appendChild(select);
      els.eventRulesList.appendChild(card);
    });

    if (isCharScope && active) {
      const rawOutDur = getOutMotionDurationSec(active);
      const maxSliderSec = Math.max(0.5, Math.min(6.0, Math.ceil(rawOutDur * 20) / 20));
      const savedOutSec = getEffectiveOutEndSec(active);
      const initialVal = savedOutSec !== null ? Math.min(maxSliderSec, savedOutSec) : maxSliderSec;

      const outCard = document.createElement("div");
      outCard.className = "rule-card out-timing-card";

      const outHead = document.createElement("div");
      outHead.className = "rule-head";
      const outLeft = document.createElement("div");
      outLeft.innerHTML = `<div class="rule-label">Out 演出の終了タイミング（早切り）</div><div class="rule-desc"></div>`;
      const descEl = outLeft.querySelector(".rule-desc");
      const updateDesc = (secVal, isCustom) => {
        descEl.textContent = isCustom
          ? `元の長さ: 約${rawOutDur.toFixed(2)}秒 ／ ${secVal.toFixed(2)}秒で即画面切替（Drive同期対象）`
          : `元の長さ: 約${rawOutDur.toFixed(2)}秒 ／ 現在: 標準（最後まで再生）`;
      };
      updateDesc(initialVal, savedOutSec !== null);

      const testOutBtn = document.createElement("button");
      testOutBtn.type = "button";
      testOutBtn.className = "chip-btn pink";
      testOutBtn.textContent = "テスト再生";

      outHead.appendChild(outLeft);
      outHead.appendChild(testOutBtn);

      const sliderRow = document.createElement("div");
      sliderRow.className = "out-timing-row";
      const slider = document.createElement("input");
      slider.type = "range";
      slider.className = "out-timing-slider";
      slider.min = "0.15";
      slider.max = maxSliderSec.toFixed(2);
      slider.step = "0.05";
      slider.value = initialVal.toFixed(2);

      const valBadge = document.createElement("span");
      valBadge.className = "slider-val";
      valBadge.textContent = savedOutSec !== null ? `${savedOutSec.toFixed(2)}s` : "標準";

      sliderRow.appendChild(slider);
      sliderRow.appendChild(valBadge);

      const actionsRow = document.createElement("div");
      actionsRow.className = "out-timing-actions";
      const resetOutBtn = document.createElement("button");
      resetOutBtn.type = "button";
      resetOutBtn.className = "chip-btn";
      resetOutBtn.textContent = "標準に戻す";
      resetOutBtn.disabled = savedOutSec === null;
      resetOutBtn.style.opacity = savedOutSec === null ? "0.45" : "1";
      actionsRow.appendChild(resetOutBtn);

      slider.addEventListener("input", () => {
        const v = Number(slider.value);
        valBadge.textContent = `${v.toFixed(2)}s`;
        updateDesc(v, true);
      });
      slider.addEventListener("change", () => {
        const v = Number(slider.value);
        commitOutTiming(active.id, v);
        resetOutBtn.disabled = false;
        resetOutBtn.style.opacity = "1";
      });

      resetOutBtn.addEventListener("click", () => {
        commitOutTiming(active.id, null);
        slider.value = maxSliderSec.toFixed(2);
        valBadge.textContent = "標準";
        updateDesc(maxSliderSec, false);
        resetOutBtn.disabled = true;
        resetOutBtn.style.opacity = "0.45";
      });

      testOutBtn.addEventListener("click", () => {
        if (!state.model) {
          showToast("先にLive2Dキャラを読み込んでください");
          return;
        }
        const isCustom = valBadge.textContent !== "標準";
        const previewSec = isCustom ? Number(slider.value) : 0;
        if (els.rulesModal) els.rulesModal.classList.add("hidden");
        const played = triggerEventAction("onConfirm", undefined, {
          nextGroup: "",
          forceOneShot: true,
          maxDurationSec: previewSec,
          onComplete: () => {
            showToast(previewSec > 0 ? `ここでロード画面へ移行 (${previewSec.toFixed(2)}秒)` : "Out 終了（標準）");
            setTimeout(() => {
              resetModelParametersToDefault();
              fitModel();
              const idle = resolveIdleGroup();
              if (idle) playMotionGroup(idle, { loop: true, nextGroup: "" });
              if (els.rulesModal) els.rulesModal.classList.remove("hidden");
            }, 450);
          },
        });
        if (!played) {
          if (els.rulesModal) els.rulesModal.classList.remove("hidden");
          showToast("このキャラには再生可能な Out モーションがありません");
        }
      });

      outCard.appendChild(outHead);
      outCard.appendChild(sliderRow);
      outCard.appendChild(actionsRow);
      els.eventRulesList.appendChild(outCard);
    }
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

  function loadLive2dWithWatchdog(url, token, entry, attempt) {
    return new Promise((resolve, reject) => {
      const startedAt = performance.now();
      let settled = false;
      let lastStage = "init";
      let model = null;
      const stageMarks = [];

      const markStage = (name) => {
        const dt = Math.round(performance.now() - startedAt);
        lastStage = name;
        stageMarks.push(`${name}@${dt}ms`);
        diagLog("LOAD_STAGE", `id=${entry.id} a=${attempt} ${name} (${dt}ms)`);
      };

      const finish = (err, result) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        if (err) {
          try {
            if (model && !model.destroyed) {
              model.destroy({ children: true, texture: true, baseTexture: true });
            }
          } catch (_) {}
          reject(err);
        } else {
          resolve(result);
        }
      };

      const timer = setTimeout(() => {
        const summary = buildDiagSummaryLine();
        diagLog("LOAD_TIMEOUT", `id=${entry.id} a=${attempt} lastStage=${lastStage} marks=[${stageMarks.join(",")}] ${summary}`);
        const err = new Error(`読込タイムアウト (${lastStage}で停止)`);
        err.lastStage = lastStage;
        finish(err);
      }, LOAD_WATCHDOG_MS);

      try {
        const Live2DModel = window.PIXI.live2d.Live2DModel;
        if (typeof Live2DModel.fromSync === "function") {
          model = Live2DModel.fromSync(url, {
            autoInteract: false,
            autoUpdate: true,
            idleMotionGroup: MANUAL_IDLE,
            motionPreload: "NONE",
            onLoad: () => {
              markStage("onLoad");
              finish(null, model);
            },
            onError: (e) => {
              const msg = e && e.message ? e.message : String(e || "load error");
              diagLog("LOAD_ONERROR", `id=${entry.id} a=${attempt} lastStage=${lastStage} err=${msg}`);
              finish(e instanceof Error ? e : new Error(msg));
            },
          });
          if (model && typeof model.once === "function") {
            ["settingsJSONLoaded", "settingsLoaded", "modelLoaded", "textureLoaded", "ready"].forEach((evName) => {
              model.once(evName, () => markStage(evName));
            });
          }
        } else {
          Live2DModel.from(url, {
            autoInteract: false,
            autoUpdate: true,
            idleMotionGroup: MANUAL_IDLE,
            motionPreload: "NONE",
          }).then((m) => {
            model = m;
            markStage("fromResolved");
            finish(null, m);
          }).catch((e) => finish(e));
        }
      } catch (syncErr) {
        finish(syncErr);
      }
    });
  }

  async function loadModel(entry, retryCount = 0, options = null) {
    const token = ++state.loadingToken;
    if (!entry || !entry.downloaded || !entry.modelRelPath) {
      setFallbackVisible(true);
      els.charNameLabel.textContent = "STANDBY ART";
      els.motionBadge.textContent = "FALLBACK MODE";
      renderMotionChips();
      notifyMenuContentReady("fallback_no_model");
      return;
    }
    let app = ensurePixiApp();
    if (!app) {
      diagLog("LOAD_NO_PIXI", `id=${entry.id}`);
      setFallbackVisible(true);
      els.motionBadge.textContent = "WEBGL FALLBACK";
      return;
    }

    els.charNameLabel.textContent = entry.name;
    els.motionBadge.textContent = retryCount > 0 ? "RETRYING MODEL..." : "LOADING MODEL...";
    state.isLoadingModel = true;
    state.loadingModelId = entry.id;
    state.needsModelReload = false;
    state.playedOutMotion = false;
    state.skipResumeActionUntilMs = 0;
    state.motionQueue = Promise.resolve();
    resumeRendering();
    disposeModel();

    const purged = purgeStalePixiCaches(retryCount > 0 ? entry.folder : "", retryCount > 0);
    const cacheStats = getPixiCacheStats();
    const rel = entry.modelRelPath.replace(/^\/+/, "");
    const url = `${LIVE2D_BASE}${rel}`;
    diagLog(
      "LOAD_START",
      `id=${entry.id} a=${retryCount} purged=${purged} cache=${cacheStats.tex}/${cacheStats.base}(bad:${cacheStats.invalidBase}) glLost=${isGlContextLost()} hidden=${document.hidden}`
    );

    const t0 = performance.now();
    try {
      const loaded = await loadLive2dWithWatchdog(url, token, entry, retryCount);
      if (token !== state.loadingToken) {
        diagLog("LOAD_STALE_TOKEN", `id=${entry.id} a=${retryCount}`);
        try {
          loaded.destroy({ children: true, texture: true, baseTexture: true });
        } catch (_) {}
        runTextureGcOnly();
        return;
      }
      state.isLoadingModel = false;
      state.loadingModelId = "";
      state.model = loaded;
      state.activeModel = entry;
      state.defaultPartOpacities = snapshotDefaultPartOpacities(loaded);
      state.config.selectedModelId = entry.id;
      if (!(options && options.skipSaveConfig)) {
        saveConfig();
      }
      saveFastBootModel(entry);
      loaded.visible = true;
      loaded.alpha = 1;
      app.stage.addChild(loaded);
      fitModel();
      resumeRendering();
      if (state.layoutAdjustActive) renderLayoutControls();
      setFallbackVisible(false);
      els.charNameLabel.textContent = entry.name;
      els.motionBadge.textContent = "LIVE2D ACTIVE";
      diagLog("LOAD_OK", `id=${entry.id} a=${retryCount} total=${Math.round(performance.now() - t0)}ms`);
      renderMotionChips();
      if (els.rulesModal && !els.rulesModal.classList.contains("hidden")) renderRulesList();
      if (!initialContentReadySent) {
        notifyMenuContentReady(`live2d_loaded_${entry.id}`);
      }
      triggerEventAction("onAppOpen");
      if (state.studio.pendingEntry && state.studio.pendingEntry.id === entry.id) {
        const pending = state.studio.pendingEntry;
        state.studio.pendingEntry = null;
        setTimeout(() => openThumbStudio(pending), 350);
      } else {
        scheduleAutoThumbnailCapture(entry, token);
      }
    } catch (err) {
      const msg = err && err.message ? err.message : "FALLBACK";
      diagLog("LOAD_ERR", `id=${entry.id} a=${retryCount} err=${msg}`);
      if (token !== state.loadingToken) return;
      if (retryCount < 1) {
        const needRecreate = isGlContextLost() || !state.pixiApp || !state.pixiApp.renderer;
        diagLog("LOAD_RETRY", `id=${entry.id} recreatingPixi=${needRecreate}`);
        if (needRecreate) {
          forceRecreatePixiApp(`load_retry_${entry.id}`);
        } else {
          purgeStalePixiCaches(entry.folder, true);
        }
        return loadModel(entry, retryCount + 1, options);
      }
      state.isLoadingModel = false;
      state.loadingModelId = "";
      setFallbackVisible(true);
      els.charNameLabel.textContent = "STANDBY ART";
      els.motionBadge.textContent = "LOAD FAILED";
      showToast(`Live2D読込失敗: ${msg}`);
      notifyMenuContentReady("load_failed");
    }
  }

  function getInitials(name) {
    const clean = String(name || "?").replace(/[^A-Za-z0-9ぁ-んァ-ヶ一-龠 ]/g, " ").trim();
    const parts = clean.split(/\s+/).filter(Boolean);
    if (parts.length >= 2) return (parts[0][0] + parts[1][0]).toUpperCase();
    return clean.slice(0, 2).toUpperCase() || "L2";
  }

  function buildRigGroups() {
    const groupMap = new Map();
    state.models.forEach((m) => {
      const gid = m.rigGroupId || m.folder || m.id;
      let g = groupMap.get(gid);
      if (!g) {
        g = {
          id: gid,
          name: m.rigGroupName || m.name,
          variants: [],
        };
        groupMap.set(gid, g);
      }
      g.variants.push(m);
    });
    const groups = Array.from(groupMap.values());
    groups.forEach((g) => {
      g.variants.sort((a, b) => {
        if (a.isDefaultVariant !== b.isDefaultVariant) return a.isDefaultVariant ? -1 : 1;
        return a.id.localeCompare(b.id, "en");
      });
    });
    groups.sort((a, b) => {
      const aActive = state.activeModel && a.variants.some((v) => v.id === state.activeModel.id) ? 0 : 1;
      const bActive = state.activeModel && b.variants.some((v) => v.id === state.activeModel.id) ? 0 : 1;
      if (aActive !== bActive) return aActive - bActive;
      const aReady = a.variants.some((v) => v.downloaded && !v.incomplete) ? 0 : 1;
      const bReady = b.variants.some((v) => v.downloaded && !v.incomplete) ? 0 : 1;
      if (aReady !== bReady) return aReady - bReady;
      return a.name.localeCompare(b.name, "ja");
    });
    return groups;
  }

  function pickSelectedVariantForGroup(group) {
    const rememberedId = state.selectedGroupVariant[group.id];
    if (rememberedId) {
      const found = group.variants.find((v) => v.id === rememberedId);
      if (found) return found;
    }
    if (state.activeModel) {
      const activeHit = group.variants.find((v) => v.id === state.activeModel.id);
      if (activeHit) return activeHit;
    }
    if (state.rosterFilter === "cloud") {
      const cloudHit = group.variants.find((v) => !v.downloaded || v.incomplete);
      if (cloudHit) return cloudHit;
    }
    const readyHit = group.variants.find((v) => v.downloaded && !v.incomplete);
    if (readyHit) return readyHit;
    return group.variants.find((v) => v.isDefaultVariant) || group.variants[0];
  }

  function renderCharModalList() {
    const q = (els.charSearchInput.value || "").trim().toLowerCase();
    const allGroups = buildRigGroups();
    const readyModelCount = state.models.filter((m) => m.downloaded && !m.incomplete).length;
    const thumbCount = state.models.filter((m) => Boolean(getThumbnailUrlForModel(m))).length;
    els.charCountSub.textContent = `${allGroups.length} 枠 / ${state.models.length} モデル（保存済 ${readyModelCount} / サムネ ${thumbCount}）`;
    els.charList.innerHTML = "";

    const filteredGroups = allGroups.filter((g) => {
      const hasReady = g.variants.some((v) => v.downloaded && !v.incomplete);
      const hasCloud = g.variants.some((v) => !v.downloaded || v.incomplete);
      if (state.rosterFilter === "local" && !hasReady) return false;
      if (state.rosterFilter === "cloud" && !hasCloud) return false;
      if (q) {
        const hitGroup = g.name.toLowerCase().includes(q) || g.id.toLowerCase().includes(q);
        const hitVariant = g.variants.some((v) =>
          v.name.toLowerCase().includes(q) ||
          v.id.toLowerCase().includes(q) ||
          (v.variantLabel && v.variantLabel.toLowerCase().includes(q))
        );
        if (!hitGroup && !hitVariant) return false;
      }
      return true;
    });

    if (filteredGroups.length === 0) {
      els.charList.innerHTML = `<div class="char-row-sub" style="grid-column:1/-1;padding:12px 4px;">該当するモデルが見つかりません。「カタログ更新」から Drive の Live2D モデル・サムネイルを同期できます。</div>`;
      return;
    }

    filteredGroups.forEach((group) => {
      const m = pickSelectedVariantForGroup(group);
      const isMulti = group.variants.length > 1;
      const isGroupActive = Boolean(state.activeModel && group.variants.some((v) => v.id === state.activeModel.id));
      const isActive = Boolean(state.activeModel && state.activeModel.id === m.id);
      const isReady = Boolean(m.downloaded && !m.incomplete);
      const thumbUrl = getThumbnailUrlForModel(m);
      const readyInGroup = group.variants.filter((v) => v.downloaded && !v.incomplete).length;

      const card = document.createElement("div");
      card.className = `char-card ${isGroupActive ? "active" : ""} ${isMulti ? "is-grouped" : ""}`;

      const media = document.createElement("div");
      media.className = "char-card-media";
      if (thumbUrl) {
        const img = document.createElement("img");
        img.className = "char-card-img";
        img.src = thumbUrl;
        img.alt = m.name;
        img.loading = "lazy";
        img.onerror = () => {
          img.remove();
          const ph = document.createElement("div");
          ph.className = "char-card-placeholder";
          ph.innerHTML = `<div class="char-card-initials">${getInitials(m.name)}</div><div class="char-card-ph-hint">${isReady ? "召喚で自動撮影" : "未撮影"}</div>`;
          media.prepend(ph);
        };
        media.appendChild(img);
      } else {
        const ph = document.createElement("div");
        ph.className = "char-card-placeholder";
        ph.innerHTML = `<div class="char-card-initials">${getInitials(m.name)}</div><div class="char-card-ph-hint">${isReady ? "召喚で自動撮影" : "未撮影"}</div>`;
        media.appendChild(ph);
      }

      const badge = document.createElement("span");
      badge.className = `char-card-badge ${isActive ? "active" : isReady ? "local" : "cloud"}`;
      badge.textContent = isActive ? "使用中" : m.incomplete ? "不完全" : isReady ? "LOCAL" : "CLOUD";
      media.appendChild(badge);

      if (isMulti) {
        const groupPill = document.createElement("span");
        const statusWord = readyInGroup === group.variants.length
          ? "全済"
          : readyInGroup > 0
            ? `${readyInGroup}済`
            : "未DL";
        groupPill.className = `char-card-group-pill ${readyInGroup === group.variants.length ? "all-local" : readyInGroup > 0 ? "partial" : "none-local"}`;
        groupPill.textContent = `${group.variants.length}衣装 · ${statusWord}`;
        media.appendChild(groupPill);
      }

      if (isReady) {
        const camBtn = document.createElement("button");
        camBtn.type = "button";
        camBtn.className = "char-card-cam-btn";
        camBtn.title = "サムネイル撮影スタジオを開く";
        camBtn.innerHTML = `<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2"><path d="M4 7h4l2-2h4l2 2h4v12H4z"/><circle cx="12" cy="13" r="3.5"/></svg>`;
        camBtn.addEventListener("click", (ev) => {
          ev.stopPropagation();
          els.charModal.classList.add("hidden");
          if (state.activeModel && state.activeModel.id === m.id && state.model) {
            openThumbStudio(m);
          } else {
            state.studio.pendingEntry = m;
            loadModel(m);
          }
        });
        media.appendChild(camBtn);
      }

      const triggerMain = () => {
        if (isReady) {
          els.charModal.classList.add("hidden");
          loadModel(m);
        } else if (bridge && typeof bridge.downloadLive2dFolder === "function") {
          bridge.downloadLive2dFolder(m.folder);
        }
      };
      media.addEventListener("click", triggerMain);

      const body = document.createElement("div");
      body.className = "char-card-body";
      const nameEl = document.createElement("div");
      nameEl.className = "char-card-name";
      nameEl.textContent = isMulti ? group.name : m.name;
      body.appendChild(nameEl);

      if (isMulti) {
        const strip = document.createElement("div");
        strip.className = "char-variant-strip";
        group.variants.forEach((v) => {
          const vReady = Boolean(v.downloaded && !v.incomplete);
          const vActive = Boolean(state.activeModel && state.activeModel.id === v.id);
          const vSelected = v.id === m.id;
          const vChip = document.createElement("button");
          vChip.type = "button";
          vChip.className = [
            "char-variant-chip",
            vActive ? "is-active" : vReady ? "is-local" : v.incomplete ? "is-incomplete" : "is-cloud",
            vSelected ? "is-selected" : "",
          ].filter(Boolean).join(" ");
          const icon = vActive ? "●" : vReady ? "✓" : v.incomplete ? "!" : "↓";
          const label = v.variantLabel || v.name;
          vChip.title = `${v.name}（${vActive ? "使用中" : vReady ? "ダウンロード済" : v.incomplete ? "不完全" : "未ダウンロード"}）`;
          vChip.innerHTML = `<span class="cv-dot">${icon}</span><span class="cv-txt">${label}</span>`;
          vChip.addEventListener("click", (ev) => {
            ev.stopPropagation();
            if (vSelected && vReady && !vActive) {
              els.charModal.classList.add("hidden");
              loadModel(v);
              return;
            }
            state.selectedGroupVariant[group.id] = v.id;
            renderCharModalList();
          });
          strip.appendChild(vChip);
        });
        body.appendChild(strip);
      }

      const actions = document.createElement("div");
      actions.className = "char-card-actions";
      const actionBtn = document.createElement("button");
      actionBtn.type = "button";
      actionBtn.className = `chip-btn ${isReady ? "cyan" : "pink"}`;
      actionBtn.textContent = isActive ? "表示中" : isReady ? "召喚" : (m.incomplete ? "再DL" : "DL");
      actionBtn.addEventListener("click", triggerMain);
      actions.appendChild(actionBtn);

      if ((isReady || m.incomplete) && bridge && typeof bridge.downloadLive2dFolder === "function") {
        const updBtn = document.createElement("button");
        updBtn.type = "button";
        updBtn.className = "chip-btn cyan char-card-del-btn char-card-upd-btn";
        updBtn.title = "Googleドライブから差分更新（最新データに置き換え）";
        updBtn.setAttribute("aria-label", `${m.name} を最新データに更新`);
        updBtn.innerHTML = `<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><polyline points="23 4 23 10 17 10"/><polyline points="1 20 1 14 7 14"/><path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"/></svg>`;
        updBtn.addEventListener("click", (ev) => {
          ev.stopPropagation();
          state.pendingReloadModelId = m.id;
          bridge.downloadLive2dFolder(m.folder);
        });
        actions.appendChild(updBtn);
      }

      if ((isReady || m.incomplete) && bridge && typeof bridge.deleteLocalLive2dFolder === "function") {
        const delBtn = document.createElement("button");
        delBtn.type = "button";
        delBtn.className = "chip-btn char-card-del-btn";
        delBtn.title = "端末ローカルのデータを削除";
        delBtn.setAttribute("aria-label", `${m.name} のローカルデータを削除`);
        delBtn.innerHTML = `<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2.2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg>`;
        delBtn.addEventListener("click", (ev) => {
          ev.stopPropagation();
          const sameFolderCount = state.models.filter((x) => x.folder === m.folder && (x.downloaded || x.incomplete)).length;
          const extraNote = sameFolderCount > 1
            ? `\n（※同じフォルダ内の関連モデル ${sameFolderCount} 件もまとめて端末から削除されます）`
            : "";
          const ok = window.confirm(`「${m.name}」のローカルデータを端末から削除しますか？${extraNote}\n（Googleドライブのデータは消えません）`);
          if (!ok) return;
          if (state.activeModel && state.activeModel.folder === m.folder) {
            disposeModel();
            state.activeModel = null;
            try { window.localStorage.removeItem("vw_fast_boot_model_v1"); } catch (_) {}
          }
          bridge.deleteLocalLive2dFolder(m.folder);
        });
        actions.appendChild(delBtn);
      }
      body.appendChild(actions);

      card.appendChild(media);
      card.appendChild(body);
      els.charList.appendChild(card);
    });
  }

  // =========================================================
  // Photographer / Designer Thumbnail Studio & Auto-Capture
  // =========================================================
  function getCatalogMotionDuration(entry, groupName) {
    if (!entry || !groupName) return 4.0;
    const raw = state.catalogRawModels.find((c) => String(c.id || "").toLowerCase() === String(entry.id || "").toLowerCase());
    if (raw && Array.isArray(raw.motions)) {
      const m = raw.motions.find((item) => String(item.group || "").toLowerCase() === String(groupName).toLowerCase());
      if (m && typeof m.duration === "number" && m.duration > 0.2) return m.duration;
    }
    return 4.5;
  }

  function studioApplyFraming() {
    const app = state.pixiApp;
    const model = state.model;
    if (!app || !model || !state.studio.active) return;
    const dims = syncPixiRendererSize();
    if (!dims) return;
    model.scale.set(1);
    model.anchor.set(0.5, 0.5);
    const sw = dims.sw;
    const sh = dims.sh;
    const baseW = model.width || (model.internalModel ? model.internalModel.width : 800) || 1;
    const baseH = model.height || (model.internalModel ? model.internalModel.height : 1000) || 1;
    const zoomMul = Math.max(0.6, Math.min(2.8, state.studio.zoom / 100));
    const scale = Math.min((sw * 1.04) / baseW, (sh * 0.88) / baseH) * zoomMul;
    model.scale.set(Math.max(0.02, scale));
    model.position.set(
      sw * (0.5 + state.studio.panX / 100),
      sh * (0.36 + state.studio.panY / 100)
    );
    if (els.studioZoomSlider) els.studioZoomSlider.value = String(Math.round(state.studio.zoom));
    if (els.studioPanXSlider) els.studioPanXSlider.value = String(Math.round(state.studio.panX));
    if (els.studioPanYSlider) els.studioPanYSlider.value = String(Math.round(state.studio.panY));
    if (els.studioZoomVal) els.studioZoomVal.textContent = `${Math.round(state.studio.zoom)}%`;
    if (els.studioPanXVal) els.studioPanXVal.textContent = `${Math.round(state.studio.panX)}%`;
    if (els.studioPanYVal) els.studioPanYVal.textContent = `${Math.round(state.studio.panY)}%`;
    try {
      app.renderer.render(app.stage);
    } catch (_) {}
  }

  async function studioSeekTo(targetSec, freezeAfter = true) {
    if (!state.studio.active || !state.model || !state.pixiApp) return;
    const seekToken = ++state.studio.seekToken;
    const dur = Math.max(0.2, state.studio.durationSec || 4.0);
    const clamped = Math.max(0, Math.min(dur, Number(targetSec) || 0));
    state.studio.timeSec = clamped;
    state.studio.frozen = Boolean(freezeAfter);
    if (els.studioTimeSlider) els.studioTimeSlider.value = clamped.toFixed(2);
    if (els.studioTimeReadout) els.studioTimeReadout.textContent = `${clamped.toFixed(2)}s / ${dur.toFixed(2)}s`;
    if (els.studioTimeBadge) els.studioTimeBadge.textContent = `${state.studio.group || "IDLE"} · ${freezeAfter ? "FREEZE" : "PLAY"} ${clamped.toFixed(2)}s`;
    if (els.btnStudioPlayPause) els.btnStudioPlayPause.textContent = freezeAfter ? "再生" : "一時停止";

    const internal = state.model.internalModel;
    const manager = internal && internal.motionManager;
    if (!manager) return;

    setModelAutoUpdate(state.model, false);
    try {
      resetModelParametersToDefault();
      const group = state.studio.group || resolveIdleGroup() || getModelMotionGroups()[0];
      if (group) {
        const motion = await manager.loadMotion(group, 0);
        if (seekToken !== state.studio.seekToken || !state.studio.active || !state.model) return;
        try { if (motion && typeof motion.setIsLoop === "function") motion.setIsLoop(true); } catch (_) {}
        const priority = (window.PIXI && window.PIXI.live2d && window.PIXI.live2d.MotionPriority && window.PIXI.live2d.MotionPriority.FORCE) || 3;
        await manager.startMotion(group, 0, priority);
        if (seekToken !== state.studio.seekToken || !state.studio.active || !state.model) return;
        const stepMs = 1000 / 60;
        const steps = Math.min(720, Math.max(1, Math.round((clamped * 1000) / stepMs)));
        let fakeNow = performance.now();
        for (let i = 0; i < steps; i++) {
          fakeNow += stepMs;
          internal.update(stepMs, fakeNow);
        }
      }
      state.model.visible = true;
      state.model.alpha = 1;
      studioApplyFraming();
      if (!freezeAfter) {
        setModelAutoUpdate(state.model, true);
        resumeRendering();
      }
    } catch (_) {}
  }

  function studioSelectMotion(groupName) {
    const actual = findMotionGroupCI(groupName) || groupName;
    if (!actual || !state.model) return;
    state.studio.group = actual;
    state.studio.durationSec = getCatalogMotionDuration(state.activeModel, actual);
    state.studio.timeSec = 0;
    if (els.studioMotionStatus) els.studioMotionStatus.textContent = actual;
    if (els.studioTimeSlider) {
      els.studioTimeSlider.max = state.studio.durationSec.toFixed(2);
      els.studioTimeSlider.value = "0";
    }
    if (els.studioMotionChips) {
      Array.from(els.studioMotionChips.children).forEach((btn) => {
        btn.classList.toggle("active", btn.dataset.group === actual);
      });
    }
    studioSeekTo(0, state.studio.frozen);
  }

  function openThumbStudio(entry) {
    if (!state.model || !state.activeModel) {
      showToast("先にLive2Dキャラを読み込んでください");
      return;
    }
    closeLayoutAdjust();
    els.motionPanel.classList.add("hidden");
    els.charModal.classList.add("hidden");
    if (els.rulesModal) els.rulesModal.classList.add("hidden");

    state.studio.active = true;
    state.studio.frozen = false;
    state.studio.zoom = 135;
    state.studio.panX = 0;
    state.studio.panY = 14;
    state.studio.bgMode = "theme";
    state.studio.group = resolveIdleGroup() || getModelMotionGroups()[0] || "";
    state.studio.durationSec = getCatalogMotionDuration(state.activeModel, state.studio.group);
    state.studio.timeSec = 0;

    document.body.classList.add("thumb-studio-mode");
    els.thumbStudio.classList.remove("hidden");
    els.studioCharTitle.textContent = `${(entry && entry.name) || state.activeModel.name}`;

    // Render motion chips
    els.studioMotionChips.innerHTML = "";
    getModelMotionGroups().forEach((g) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = `chip-btn ${g === state.studio.group ? "active" : ""}`;
      btn.dataset.group = g;
      btn.textContent = g;
      btn.addEventListener("click", () => studioSelectMotion(g));
      els.studioMotionChips.appendChild(btn);
    });

    document.querySelectorAll("[data-studio-bg]").forEach((b) => {
      b.classList.toggle("active", b.dataset.studioBg === state.studio.bgMode);
    });
    if (els.studioTimeSlider) {
      els.studioTimeSlider.max = state.studio.durationSec.toFixed(2);
      els.studioTimeSlider.value = "0";
    }
    if (els.btnStudioPlayPause) els.btnStudioPlayPause.textContent = "一時停止";
    studioApplyFraming();
    if (state.studio.group) {
      studioSeekTo(0.25, false);
    }
  }

  function closeThumbStudio() {
    if (!state.studio.active) return;
    state.studio.active = false;
    state.studio.frozen = false;
    state.studio.drag = null;
    document.body.classList.remove("thumb-studio-mode");
    els.thumbStudio.classList.add("hidden");
    if (state.model) {
      setModelAutoUpdate(state.model, true);
      state.model.visible = true;
      state.model.alpha = 1;
    }
    fitModel();
    resumeRendering();
    const idle = resolveIdleGroup();
    if (idle) playMotionGroup(idle, { loop: true, nextGroup: "" });
  }

  function captureThumbnailDataUrl(opts = {}) {
    const app = state.pixiApp;
    const model = state.model;
    const canvas = els.live2dCanvas;
    if (!app || !model || !canvas || isGlContextLost()) return "";
    try {
      app.renderer.render(app.stage);
      const outW = 320;
      const outH = 400;
      const out = document.createElement("canvas");
      out.width = outW;
      out.height = outH;
      const ctx = out.getContext("2d");
      if (!ctx) return "";

      const bgMode = opts.bgMode || "theme";
      if (bgMode === "theme") {
        const grad = ctx.createLinearGradient(0, 0, outW, outH);
        grad.addColorStop(0, "#241132");
        grad.addColorStop(0.52, "#12182b");
        grad.addColorStop(1, "#0d2934");
        ctx.fillStyle = grad;
        ctx.fillRect(0, 0, outW, outH);
        ctx.fillStyle = "rgba(255, 46, 134, 0.16)";
        ctx.beginPath();
        ctx.arc(outW * 0.82, outH * 0.18, 120, 0, Math.PI * 2);
        ctx.fill();
        ctx.fillStyle = "rgba(16, 192, 192, 0.14)";
        ctx.beginPath();
        ctx.arc(outW * 0.18, outH * 0.86, 110, 0, Math.PI * 2);
        ctx.fill();
      } else if (bgMode === "dark") {
        ctx.fillStyle = "#11131e";
        ctx.fillRect(0, 0, outW, outH);
      } else if (bgMode === "light") {
        ctx.fillStyle = "#f2f4fa";
        ctx.fillRect(0, 0, outW, outH);
      }

      const canvasRect = canvas.getBoundingClientRect();
      if (canvasRect.width <= 0 || canvasRect.height <= 0) return "";
      const dprX = canvas.width / canvasRect.width;
      const dprY = canvas.height / canvasRect.height;

      let sx = 0, sy = 0, sw = canvas.width, sh = canvas.height;
      if (opts.useStudioFrame && els.studioFrame) {
        const frameRect = els.studioFrame.getBoundingClientRect();
        sx = (frameRect.left - canvasRect.left) * dprX;
        sy = (frameRect.top - canvasRect.top) * dprY;
        sw = frameRect.width * dprX;
        sh = frameRect.height * dprY;
      } else {
        // Auto bust-up crop centered on upper body of the Live2D model
        const b = model.getBounds();
        const cropW = Math.max(140, Math.min(canvasRect.width * 0.85, b.width * 0.62));
        const cropH = cropW * (outH / outW);
        const cx = b.x + b.width * 0.5;
        const topY = Math.max(0, b.y + b.height * 0.04);
        sx = (cx - cropW * 0.5) * dprX;
        sy = topY * dprY;
        sw = cropW * dprX;
        sh = cropH * dprY;
      }

      ctx.drawImage(canvas, sx, sy, sw, sh, 0, 0, outW, outH);
      let dataUrl = out.toDataURL("image/webp", 0.88);
      if (!dataUrl || !dataUrl.startsWith("data:image/webp")) {
        dataUrl = out.toDataURL("image/png");
      }
      return dataUrl && dataUrl.length > 800 ? dataUrl : "";
    } catch (_) {
      return "";
    }
  }

  function scheduleAutoThumbnailCapture(entry, token) {
    clearTimeout(state.autoThumbTimer);
    if (!entry || !entry.id || !bridge || typeof bridge.saveLive2dThumbnail !== "function") return;
    if (getThumbnailUrlForModel(entry)) return;
    if (state.autoThumbAttempted.has(entry.id)) return;
    state.autoThumbTimer = setTimeout(() => {
      if (token !== state.loadingToken || !state.model || !state.activeModel || state.activeModel.id !== entry.id) return;
      if (state.studio.active || document.hidden || getThumbnailUrlForModel(entry)) return;
      state.autoThumbAttempted.add(entry.id);
      const dataUrl = captureThumbnailDataUrl({ bgMode: "theme", useStudioFrame: false });
      if (dataUrl) {
        bridge.saveLive2dThumbnail(entry.id, entry.folder, dataUrl, false);
      }
    }, 1600);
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

    document.querySelectorAll("[data-roster-filter]").forEach((tab) => {
      tab.addEventListener("click", () => {
        state.rosterFilter = tab.dataset.rosterFilter || "all";
        document.querySelectorAll("[data-roster-filter]").forEach((t) => {
          t.classList.toggle("active", t === tab);
        });
        renderCharModalList();
      });
    });

    if (els.btnOpenThumbStudio) {
      els.btnOpenThumbStudio.addEventListener("click", () => {
        if (!state.model || !state.activeModel) {
          showToast("先にキャラを召喚してください");
          return;
        }
        openThumbStudio(state.activeModel);
      });
    }
    if (els.btnCloseStudio) {
      els.btnCloseStudio.addEventListener("click", closeThumbStudio);
    }
    if (els.btnStudioPlayPause) {
      els.btnStudioPlayPause.addEventListener("click", () => {
        if (!state.studio.active) return;
        if (state.studio.frozen) {
          studioSeekTo(state.studio.timeSec, false);
        } else {
          state.studio.frozen = true;
          if (state.model) setModelAutoUpdate(state.model, false);
          els.btnStudioPlayPause.textContent = "再生";
          if (els.studioTimeBadge) els.studioTimeBadge.textContent = `${state.studio.group || "IDLE"} · FREEZE ${state.studio.timeSec.toFixed(2)}s`;
        }
      });
    }
    const stepStudio = (delta) => {
      if (!state.studio.active) return;
      const dur = Math.max(0.2, state.studio.durationSec || 4.0);
      const next = Math.max(0, Math.min(dur, state.studio.timeSec + delta));
      studioSeekTo(next, true);
    };
    if (els.btnStudioStepBackFast) els.btnStudioStepBackFast.addEventListener("click", () => stepStudio(-0.10));
    if (els.btnStudioStepBack) els.btnStudioStepBack.addEventListener("click", () => stepStudio(-0.03));
    if (els.btnStudioStepFwd) els.btnStudioStepFwd.addEventListener("click", () => stepStudio(0.03));
    if (els.btnStudioStepFwdFast) els.btnStudioStepFwdFast.addEventListener("click", () => stepStudio(0.10));
    if (els.studioTimeSlider) {
      els.studioTimeSlider.addEventListener("input", () => {
        studioSeekTo(parseFloat(els.studioTimeSlider.value) || 0, true);
      });
    }
    if (els.studioZoomSlider) {
      els.studioZoomSlider.addEventListener("input", () => {
        state.studio.zoom = Number(els.studioZoomSlider.value) || 135;
        studioApplyFraming();
      });
    }
    if (els.studioPanXSlider) {
      els.studioPanXSlider.addEventListener("input", () => {
        state.studio.panX = Number(els.studioPanXSlider.value) || 0;
        studioApplyFraming();
      });
    }
    if (els.studioPanYSlider) {
      els.studioPanYSlider.addEventListener("input", () => {
        state.studio.panY = Number(els.studioPanYSlider.value) || 0;
        studioApplyFraming();
      });
    }
    document.querySelectorAll("[data-studio-preset]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const p = btn.dataset.studioPreset;
        if (p === "face") {
          state.studio.zoom = 205;
          state.studio.panX = 0;
          state.studio.panY = 34;
        } else if (p === "bust") {
          state.studio.zoom = 135;
          state.studio.panX = 0;
          state.studio.panY = 14;
        } else {
          state.studio.zoom = 82;
          state.studio.panX = 0;
          state.studio.panY = 0;
        }
        studioApplyFraming();
      });
    });
    document.querySelectorAll("[data-studio-bg]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.studio.bgMode = btn.dataset.studioBg || "theme";
        document.querySelectorAll("[data-studio-bg]").forEach((b) => {
          b.classList.toggle("active", b === btn);
        });
      });
    });
    if (els.studioFrame) {
      els.studioFrame.addEventListener("pointerdown", (ev) => {
        if (!state.studio.active) return;
        els.studioFrame.setPointerCapture(ev.pointerId);
        state.studio.drag = {
          x: ev.clientX,
          y: ev.clientY,
          panX: state.studio.panX,
          panY: state.studio.panY,
        };
      });
      els.studioFrame.addEventListener("pointermove", (ev) => {
        if (!state.studio.drag || !state.studio.active) return;
        const dx = ((ev.clientX - state.studio.drag.x) / Math.max(1, window.innerWidth)) * 100;
        const dy = ((ev.clientY - state.studio.drag.y) / Math.max(1, window.innerHeight)) * 100;
        state.studio.panX = Math.max(-50, Math.min(50, Math.round(state.studio.drag.panX + dx)));
        state.studio.panY = Math.max(-60, Math.min(60, Math.round(state.studio.drag.panY + dy)));
        studioApplyFraming();
      });
      const endStudioDrag = () => { state.studio.drag = null; };
      els.studioFrame.addEventListener("pointerup", endStudioDrag);
      els.studioFrame.addEventListener("pointercancel", endStudioDrag);
    }
    if (els.btnStudioCapture) {
      els.btnStudioCapture.addEventListener("click", () => {
        if (!state.activeModel || !state.model) return;
        const dataUrl = captureThumbnailDataUrl({ bgMode: state.studio.bgMode, useStudioFrame: true });
        if (!dataUrl) {
          showToast("撮影に失敗しました（WebGL描画を確認してください）");
          return;
        }
        if (bridge && typeof bridge.saveLive2dThumbnail === "function") {
          showToast("サムネイルを保存＆Drive同期中...");
          bridge.saveLive2dThumbnail(state.activeModel.id, state.activeModel.folder, dataUrl, true);
        } else {
          showToast("サムネイルを撮影しました（プレビュー環境）");
        }
      });
    }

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

    // Stage tap (random Live2D motion), swipe-up (AI Chat), or drag/pinch in layout mode
    if (!state.layoutPointers) state.layoutPointers = new Map();
    const beginPinchFromPointers = () => {
      const entries = Array.from(state.layoutPointers.entries());
      if (entries.length < 2) return;
      const [id1, p1] = entries[0];
      const [id2, p2] = entries[1];
      state.pinchState = {
        id1,
        id2,
        startDist: Math.max(12, Math.hypot(p2.x - p1.x, p2.y - p1.y)),
        startMidX: (p1.x + p2.x) * 0.5,
        startMidY: (p1.y + p2.y) * 0.5,
        baseScale: getEffectiveScalePercent(),
        baseX: getEffectiveOffsetX(),
        baseY: getEffectiveOffsetY(),
      };
      state.dragState = null;
    };
    els.stageTapLayer.addEventListener("pointerdown", (e) => {
      if (state.layoutAdjustActive) {
        state.layoutPointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
        try { els.stageTapLayer.setPointerCapture(e.pointerId); } catch (_) {}
        if (state.layoutPointers.size >= 2) {
          beginPinchFromPointers();
        } else {
          state.pinchState = null;
          state.dragState = {
            pointerId: e.pointerId,
            startX: e.clientX,
            startY: e.clientY,
            baseX: getEffectiveOffsetX(),
            baseY: getEffectiveOffsetY(),
          };
        }
        return;
      }
      state.swipeStartX = e.clientX;
      state.swipeStartY = e.clientY;
    });
    els.stageTapLayer.addEventListener("pointermove", (e) => {
      if (!state.layoutAdjustActive) return;
      if (state.layoutPointers.has(e.pointerId)) {
        state.layoutPointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
      }
      const sw = Math.max(1, window.innerWidth || 360);
      const sh = Math.max(1, window.innerHeight || 720);
      const isCharScope = state.layoutScope === "char" && Boolean(state.activeModel);

      if (state.pinchState) {
        const p1 = state.layoutPointers.get(state.pinchState.id1);
        const p2 = state.layoutPointers.get(state.pinchState.id2);
        if (!p1 || !p2) return;
        ensureLayoutConfigMaps();
        const curDist = Math.hypot(p2.x - p1.x, p2.y - p1.y);
        const ratio = curDist / state.pinchState.startDist;
        const nextScale = clampScale(state.pinchState.baseScale * ratio);
        const curMidX = (p1.x + p2.x) * 0.5;
        const curMidY = (p1.y + p2.y) * 0.5;
        const dxPct = Math.round(((curMidX - state.pinchState.startMidX) / sw) * 100);
        const dyPct = Math.round(((curMidY - state.pinchState.startMidY) / sh) * 100);
        const nextX = clampOffset(state.pinchState.baseX + dxPct);
        const nextY = clampOffset(state.pinchState.baseY + dyPct);
        if (isCharScope) {
          state.config.perModelScale[state.activeModel.id] = nextScale;
          state.config.perModelOffsetX[state.activeModel.id] = nextX;
          state.config.perModelOffsetY[state.activeModel.id] = nextY;
        } else {
          state.config.globalScale = nextScale;
          state.config.globalOffsetX = nextX;
          state.config.globalOffsetY = nextY;
        }
        renderLayoutControls();
        fitModel();
        return;
      }

      if (!state.dragState || e.pointerId !== state.dragState.pointerId) return;
      ensureLayoutConfigMaps();
      const dxPct = Math.round(((e.clientX - state.dragState.startX) / sw) * 100);
      const dyPct = Math.round(((e.clientY - state.dragState.startY) / sh) * 100);
      const nextX = clampOffset(state.dragState.baseX + dxPct);
      const nextY = clampOffset(state.dragState.baseY + dyPct);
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
    const endLayoutPointer = (e) => {
      const hadPointer = state.layoutPointers.delete(e.pointerId);
      if (!hadPointer && !state.dragState && !state.pinchState) return;
      if (state.layoutPointers.size >= 2) {
        beginPinchFromPointers();
        saveConfig();
        return;
      }
      if (state.layoutPointers.size === 1) {
        const [[remId, remPos]] = Array.from(state.layoutPointers.entries());
        state.pinchState = null;
        state.dragState = {
          pointerId: remId,
          startX: remPos.x,
          startY: remPos.y,
          baseX: getEffectiveOffsetX(),
          baseY: getEffectiveOffsetY(),
        };
        saveConfig();
        return;
      }
      state.pinchState = null;
      state.dragState = null;
      saveConfig();
    };
    els.stageTapLayer.addEventListener("pointercancel", endLayoutPointer);
    els.stageTapLayer.addEventListener("pointerup", (e) => {
      if (state.layoutAdjustActive) {
        endLayoutPointer(e);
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

    if (els.btnOpenDiag) {
      els.btnOpenDiag.addEventListener("click", () => {
        openDiagModal();
      });
    }
    if (els.btnDiagCopy) {
      els.btnDiagCopy.addEventListener("click", async () => {
        const text = buildDiagReportText();
        try {
          if (bridge && typeof bridge.copyToClipboard === "function" && bridge.copyToClipboard(text)) {
            showToast("診断ログをコピーしました");
            return;
          }
        } catch (_) {}
        try {
          if (navigator.clipboard && navigator.clipboard.writeText) {
            await navigator.clipboard.writeText(text);
            showToast("診断ログをコピーしました");
            return;
          }
        } catch (_) {}
        try {
          const ta = document.createElement("textarea");
          ta.value = text;
          ta.style.position = "fixed";
          ta.style.opacity = "0";
          document.body.appendChild(ta);
          ta.select();
          document.execCommand("copy");
          document.body.removeChild(ta);
          showToast("診断ログをコピーしました");
        } catch (_) {
          showToast("コピーできませんでした（ログ画面から選択してください）");
        }
      });
    }
    if (els.btnDiagRecover) {
      els.btnDiagRecover.addEventListener("click", () => {
        if (els.diagModal) els.diagModal.classList.add("hidden");
        const target = state.activeModel || state.models.find((m) => m.id === state.config.selectedModelId) || state.models.find((m) => m.downloaded);
        diagLog("RECOVER_FORCE", `target=${target ? target.id : "none"}`);
        forceRecreatePixiApp("user_force_recover");
        if (target) {
          loadModel(target, 0);
        } else {
          showToast("再読込するモデルがありません");
        }
      });
    }
    if (els.btnDiagClear) {
      els.btnDiagClear.addEventListener("click", () => {
        diagEntries.length = 0;
        try { localStorage.removeItem(DIAG_STORAGE_KEY); } catch (_) {}
        renderDiagModal();
        showToast("診断ログを消去しました");
      });
    }

    window.addEventListener("resize", scheduleViewportRelayout);
    window.addEventListener("orientationchange", scheduleViewportRelayout);
    if (window.visualViewport && typeof window.visualViewport.addEventListener === "function") {
      window.visualViewport.addEventListener("resize", scheduleViewportRelayout);
    }
    if (typeof ResizeObserver === "function" && els.stageWrap && !state.stageResizeObserver) {
      try {
        state.stageResizeObserver = new ResizeObserver(() => {
          scheduleViewportRelayout();
        });
        state.stageResizeObserver.observe(els.stageWrap);
      } catch (_) {}
    }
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
    diagLog("VISIBILITY", `hidden=${document.hidden} loading=${state.isLoadingModel} glLost=${isGlContextLost()}`);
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

  function isModelPartsHidden() {
    try {
      const core = state.model && state.model.internalModel && state.model.internalModel.coreModel;
      if (!core) return false;
      if (typeof core.getPartCount === "function" && typeof core.getPartOpacityByIndex === "function") {
        const count = core.getPartCount();
        if (count <= 0) return false;
        let maxOpacity = 0;
        for (let i = 0; i < count; i++) {
          const op = Number(core.getPartOpacityByIndex(i)) || 0;
          if (op > maxOpacity) maxOpacity = op;
        }
        return maxOpacity < 0.05;
      }
      if (core._partOpacities && core._partOpacities.length > 0) {
        let maxOpacity = 0;
        for (let i = 0; i < core._partOpacities.length; i++) {
          const op = Number(core._partOpacities[i]) || 0;
          if (op > maxOpacity) maxOpacity = op;
        }
        return maxOpacity < 0.05;
      }
    } catch (_) {}
    return false;
  }

  window.onLunarMenuPrewarm = function () {
    diagLog("NATIVE_PREWARM", `loading=${state.isLoadingModel} out=${state.playedOutMotion}`);
    state.sectionLaunching = false;
    resumeRendering();
    if (ensureActiveModelVisible()) return;
    if (recoverFromOutIfNeeded()) {
      state.prewarmActiveUntilMs = Date.now() + 1400;
      return;
    }
    if (state.model) {
      if (isModelPartsHidden()) {
        resetModelParametersToDefault();
        fitModel();
      }
      state.model.visible = true;
      state.model.alpha = 1;
      const inCooldown = Date.now() < (state.skipResumeActionUntilMs || 0);
      const playingOneShot = Boolean(state.motionPlayback && !state.motionPlayback.loop);
      if (!inCooldown && !playingOneShot) {
        triggerEventAction("onResume");
      }
      state.prewarmActiveUntilMs = Date.now() + 1400;
    }
  };

  window.onLunarMenuPrepareBackgroundSnapshot = function () {
    diagLog("BG_SNAPSHOT", `out=${state.playedOutMotion} hasModel=${!!state.model}`);
    if (state.model && (state.playedOutMotion || isModelPartsHidden())) {
      state.sectionLaunching = false;
      state.motionPlayback = null;
      state.motionQueue = Promise.resolve();
      // Out モーションで 0 になった Cubism パーツ不透明度・パラメータを標準値へ戻して 1 フレーム描画する。
      // state.playedOutMotion は維持し、次回ホーム復帰時に recoverFromOutIfNeeded() が In モーションを正常再生できるようにする。
      resetModelParametersToDefault();
      try { fitModel(); } catch (_) {}
      try {
        if (state.pixiApp && state.pixiApp.renderer && state.pixiApp.stage) {
          state.pixiApp.renderer.render(state.pixiApp.stage);
        }
      } catch (_) {}
    }
    pauseRendering();
  };

  window.onLunarMenuResume = function (payload) {
    diagLog("NATIVE_RESUME", `loading=${state.isLoadingModel} glLost=${isGlContextLost()} out=${state.playedOutMotion}`);
    hideToast();
    state.sectionLaunching = false;
    resumeRendering();
    if (payload && Array.isArray(payload.sections)) {
      state.sections = payload.sections;
      renderSections();
    }
    scheduleReportInteractiveRects(60);
    if (ensureActiveModelVisible()) return;
    if (recoverFromOutIfNeeded()) return;
    if (state.model) {
      if (isModelPartsHidden()) {
        resetModelParametersToDefault();
        fitModel();
      }
      const alreadyPrewarmed = Date.now() < (state.prewarmActiveUntilMs || 0);
      state.prewarmActiveUntilMs = 0;
      if (!alreadyPrewarmed) {
        fitModel();
        const inCooldown = Date.now() < (state.skipResumeActionUntilMs || 0);
        const playingOneShot = Boolean(state.motionPlayback && !state.motionPlayback.loop);
        if (!inCooldown && !playingOneShot) {
          state.model.visible = true;
          state.model.alpha = 1;
          triggerEventAction("onResume");
        }
      }
    }
  };
  window.onLunarMenuPause = function () {
    diagLog("NATIVE_PAUSE", `loading=${state.isLoadingModel}`);
    pauseRendering();
  };
  window.onLunarMenuTrimMemory = function () {
    const c = getPixiCacheStats();
    diagLog("TRIM_MEMORY", `loading=${state.isLoadingModel} cache=${c.tex}/${c.base}(bad:${c.invalidBase})`);
    runTextureGcOnly();
  };
  window.onLunarMenuIdlePurge = function (reason) {
    diagLog("IDLE_PURGE", `reason=${reason || "idle"} active=${state.activeModel ? state.activeModel.id : "none"}`);
    state.loadingToken++;
    state.isLoadingModel = false;
    pauseRendering();
    disposeModel();
    purgeStalePixiCaches();
    if (state.activeModel) {
      state.needsModelReload = true;
    }
    initialContentReadySent = false;
  };
  window.handleLunarBack = function () {
    if (state.studio.active) {
      closeThumbStudio();
      return true;
    }
    if (state.layoutAdjustActive) {
      closeLayoutAdjust();
      return true;
    }
    if (els.rulesModal && !els.rulesModal.classList.contains("hidden")) {
      els.rulesModal.classList.add("hidden");
      return true;
    }
    if (els.diagModal && !els.diagModal.classList.contains("hidden")) {
      els.diagModal.classList.add("hidden");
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
    } else if (type === "thumbnail_saved") {
      if (evt.status) {
        parseLive2dStatus(evt.status);
        renderCharModalList();
      }
      if (evt.isManual) {
        showToast(evt.message || "サムネイルを保存しました");
        closeThumbStudio();
        els.charModal.classList.remove("hidden");
        renderCharModalList();
      }
    } else if (type === "thumbnail_error") {
      if (evt.isManual && evt.message) showToast(evt.message);
    } else if (type === "out_timing_saved") {
      if (evt.status) {
        parseLive2dStatus(evt.status);
      }
      if (els.rulesModal && !els.rulesModal.classList.contains("hidden")) {
        renderRulesList();
      }
      if (evt.message) showToast(evt.message);
    } else if (type === "out_timing_error") {
      if (evt.message) showToast(evt.message);
    } else if (type === "folder_deleted") {
      if (evt.status) {
        parseLive2dStatus(evt.status);
        renderCharModalList();
      }
      if (!state.activeModel && !state.model) {
        const nextReady = state.models.find((m) => m.downloaded && !m.incomplete && m.modelRelPath);
        if (nextReady) {
          loadModel(nextReady);
        } else {
          setFallbackVisible(true);
          els.charNameLabel.textContent = "STANDBY ART";
          els.motionBadge.textContent = "FALLBACK MODE";
        }
      }
      showToast(evt.message || "ローカルデータを削除しました");
    } else if (type === "catalog_done" || type === "folder_done" || type === "bulk_done" || type === "cancelled" || type === "error") {
      els.syncOverlay.classList.add("hidden");
      els.syncProgressWrap.classList.add("hidden");
      if (evt.status) {
        parseLive2dStatus(evt.status);
        await tryFetchCatalog();
        renderCharModalList();
        if (type === "folder_done" && evt.folder) {
          const targetId = state.pendingReloadModelId || (state.activeModel && state.activeModel.folder === evt.folder ? state.activeModel.id : "");
          state.pendingReloadModelId = null;
          if (state.activeModel && state.activeModel.folder === evt.folder) {
            disposeModel();
          }
          purgePixiTextureCaches();
          const picked =
            (targetId && state.models.find((m) => m.id === targetId && m.folder === evt.folder)) ||
            state.models.find((m) => m.folder === evt.folder);
          if (picked) {
            els.charModal.classList.add("hidden");
            loadModel(picked);
          }
        } else if (type === "bulk_done" && evt.downloadedFiles > 0) {
          purgePixiTextureCaches();
          if (state.activeModel) {
            const refreshed = state.models.find((m) => m.id === state.activeModel.id);
            if (refreshed) {
              disposeModel();
              loadModel(refreshed);
            }
          }
        }
      }
      if (evt.message) showToast(evt.message);
    }
  };

  let isWallpaperMode = (() => {
    try {
      return new URLSearchParams(window.location.search).get("wallpaper") === "1";
    } catch (_) {
      return false;
    }
  })();

  if (isWallpaperMode) {
    document.body.classList.add("wallpaper-mode");
  }

  let shieldRectTimer = null;
  let lastReportedShieldJson = "";

  function isAnyWallpaperModalOpen() {
    if (state.layoutAdjustActive || (state.studio && state.studio.active)) return true;
    const modalIds = ["charModal", "rulesModal", "diagModal", "motionPanel", "layoutDock", "syncOverlay", "thumbStudio"];
    for (const id of modalIds) {
      const el = document.getElementById(id);
      if (el && !el.classList.contains("hidden")) {
        const r = el.getBoundingClientRect();
        if (r.width > 10 && r.height > 10) return true;
      }
    }
    return false;
  }

  function reportWallpaperInteractiveRects() {
    if (!isWallpaperMode) return;
    if (!bridge || typeof bridge.reportInteractiveRectsJson !== "function") return;
    const vw = window.innerWidth || document.documentElement.clientWidth || 0;
    const vh = window.innerHeight || document.documentElement.clientHeight || 0;
    if (vw <= 0 || vh <= 0) return;

    let payload;
    if (isAnyWallpaperModalOpen()) {
      payload = { modalOpen: true, rects: [{ id: "modal_full", l: 0, t: 0, r: 1, b: 1 }] };
    } else {
      const targets = [
        { id: "quick_chat", sel: "#btnQuickAiChat" },
        { id: "side_rail", sel: ".side-rail" },
        { id: "prev_char", sel: "#btnPrevChar" },
        { id: "char_plaque", sel: "#btnCharPicker" },
        { id: "next_char", sel: "#btnNextChar" },
        { id: "bottom_dock", sel: ".carousel-dock" },
      ];
      const pad = 4;
      const rects = [];
      for (const item of targets) {
        const el = document.querySelector(item.sel);
        if (!el) continue;
        const style = window.getComputedStyle(el);
        if (style.display === "none" || style.visibility === "hidden" || parseFloat(style.opacity || "1") < 0.05) continue;
        const rc = el.getBoundingClientRect();
        if (rc.width < 8 || rc.height < 8) continue;
        const l = Math.max(0, Math.min(1, (rc.left - pad) / vw));
        const t = Math.max(0, Math.min(1, (rc.top - pad) / vh));
        const r = Math.max(0, Math.min(1, (rc.right + pad) / vw));
        const b = Math.max(0, Math.min(1, (rc.bottom + pad) / vh));
        if (r - l >= 0.01 && b - t >= 0.01) {
          rects.push({
            id: item.id,
            l: Number(l.toFixed(4)),
            t: Number(t.toFixed(4)),
            r: Number(r.toFixed(4)),
            b: Number(b.toFixed(4)),
          });
        }
      }
      payload = { modalOpen: false, rects };
    }
    const json = JSON.stringify(payload);
    if (json === lastReportedShieldJson) return;
    lastReportedShieldJson = json;
    try {
      bridge.reportInteractiveRectsJson(json);
    } catch (_) {}
  }

  function scheduleReportInteractiveRects(delayMs = 80) {
    if (!isWallpaperMode) return;
    if (shieldRectTimer) clearTimeout(shieldRectTimer);
    shieldRectTimer = setTimeout(() => {
      shieldRectTimer = null;
      reportWallpaperInteractiveRects();
    }, delayMs);
  }

  window.addEventListener("resize", () => {
    if (isWallpaperMode) scheduleReportInteractiveRects(120);
  });
  try {
    const mo = new MutationObserver(() => {
      if (isWallpaperMode) scheduleReportInteractiveRects(60);
    });
    mo.observe(document.body, { subtree: true, attributes: true, attributeFilter: ["class", "style"] });
  } catch (_) {}

  window.setLunarWallpaperMode = function (enabled) {
    const next = !!enabled;
    isWallpaperMode = next;
    document.body.classList.toggle("wallpaper-mode", next);
    lastReportedShieldJson = "";
    if (next) {
      scheduleReportInteractiveRects(60);
    } else if (shieldRectTimer) {
      clearTimeout(shieldRectTimer);
      shieldRectTimer = null;
    }
    try {
      window.dispatchEvent(new Event("resize"));
    } catch (_) {}
  };

  function syncConfigFromNative() {
    try {
      if (!bridge || typeof bridge.getInitStateJson !== "function") return false;
      const fresh = JSON.parse(bridge.getInitStateJson());
      if (!fresh || !fresh.config || typeof fresh.config !== "object") return false;
      const rawCfg = fresh.config;
      const prevTone = state.config && state.config.tone;
      state.config = {
        ...state.config,
        ...rawCfg,
        globalScale: typeof rawCfg.globalScale === "number" ? clampScale(rawCfg.globalScale) : state.config.globalScale,
        globalOffsetX: typeof rawCfg.globalOffsetX === "number" ? clampOffset(rawCfg.globalOffsetX) : state.config.globalOffsetX,
        globalOffsetY: typeof rawCfg.globalOffsetY === "number" ? clampOffset(rawCfg.globalOffsetY) : state.config.globalOffsetY,
        perModelScale: rawCfg.perModelScale && typeof rawCfg.perModelScale === "object" ? { ...rawCfg.perModelScale } : (state.config.perModelScale || {}),
        perModelOffsetX: rawCfg.perModelOffsetX && typeof rawCfg.perModelOffsetX === "object" ? { ...rawCfg.perModelOffsetX } : (state.config.perModelOffsetX || {}),
        perModelOffsetY: rawCfg.perModelOffsetY && typeof rawCfg.perModelOffsetY === "object" ? { ...rawCfg.perModelOffsetY } : (state.config.perModelOffsetY || {}),
        globalRules: rawCfg.globalRules && typeof rawCfg.globalRules === "object" ? { ...rawCfg.globalRules } : (state.config.globalRules || {}),
        perModelRules: rawCfg.perModelRules && typeof rawCfg.perModelRules === "object" ? { ...rawCfg.perModelRules } : (state.config.perModelRules || {}),
        perModelOutTimings: rawCfg.perModelOutTimings && typeof rawCfg.perModelOutTimings === "object" ? { ...rawCfg.perModelOutTimings } : (state.config.perModelOutTimings || {}),
      };
      state.outTimings = mergeOutTimingMaps(state.outTimings, state.config.perModelOutTimings);
      if (state.config.tone && state.config.tone !== prevTone) {
        applyTone(state.config.tone);
      }
      if (fresh.live2d) {
        parseLive2dStatus(fresh.live2d);
      }
      const targetId = typeof state.config.selectedModelId === "string" ? state.config.selectedModelId : "";
      const currentId = state.isLoadingModel
        ? (state.loadingModelId || "")
        : ((state.activeModel && state.activeModel.id) || "");
      if (targetId && targetId !== currentId) {
        const nextModel = state.models.find((m) => m.id === targetId && m.downloaded && !m.incomplete && m.modelRelPath);
        if (nextModel) {
          diagLog("CONFIG_SYNC_SWITCH", `from=${currentId || "none"} to=${targetId}`);
          loadModel(nextModel, 0, { skipSaveConfig: true });
          if (els.charModal && !els.charModal.classList.contains("hidden")) {
            renderCharModalList();
          }
          return true;
        }
        diagLog("CONFIG_SYNC_FETCH_CATALOG", `target=${targetId}`);
        tryFetchCatalog().then(() => {
          if (state.config.selectedModelId !== targetId) return;
          const curNow = state.isLoadingModel
            ? (state.loadingModelId || "")
            : ((state.activeModel && state.activeModel.id) || "");
          if (curNow === targetId) return;
          const fetched = state.models.find((m) => m.id === targetId && m.downloaded && !m.incomplete && m.modelRelPath);
          if (fetched) {
            loadModel(fetched, 0, { skipSaveConfig: true });
            if (els.charModal && !els.charModal.classList.contains("hidden")) {
              renderCharModalList();
            }
          }
        }).catch(() => {});
        return true;
      }
      if (state.model) {
        fitModel();
      }
      return false;
    } catch (_) {
      return false;
    }
  }

  window.onLunarMenuConfigSynced = function () {
    return syncConfigFromNative();
  };
  window.onLunarWallpaperReloadConfig = window.onLunarMenuConfigSynced;

  window.onLunarWallpaperTap = function () {
    try {
      if (state.model && typeof triggerCharacterTap === "function") {
        triggerCharacterTap();
      }
    } catch (_) {}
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
          perModelOutTimings: rawCfg.perModelOutTimings && typeof rawCfg.perModelOutTimings === "object" ? { ...rawCfg.perModelOutTimings } : {},
        };
        state.outTimings = mergeOutTimingMaps(state.outTimings, state.config.perModelOutTimings);
      }
      if (initData.live2d) parseLive2dStatus(initData.live2d);
    }

    applyTone(state.config.tone);
    renderSections();
    scheduleReportInteractiveRects(180);
    setTimeout(() => reportWallpaperInteractiveRects(), 800);

    const fastEntry = loadFastBootModel();
    const canFastBoot = Boolean(
      fastEntry &&
      fastEntry.id &&
      fastEntry.folder &&
      fastEntry.modelRelPath &&
      (!state.config.selectedModelId || fastEntry.id === state.config.selectedModelId) &&
      (state.downloadedFolders.size === 0 || state.downloadedFolders.has(fastEntry.folder))
    );

    if (canFastBoot) {
      diagLog("FAST_BOOT", `id=${fastEntry.id}`);
      loadModel(fastEntry);
      tryFetchCatalog().then(() => {
        const fullMatch = state.models.find((m) => m.id === fastEntry.id);
        if (fullMatch && state.activeModel && state.activeModel.id === fullMatch.id) {
          state.activeModel = fullMatch;
          saveFastBootModel(fullMatch);
          renderMotionChips();
          if (els.rulesModal && !els.rulesModal.classList.contains("hidden")) renderRulesList();
        } else if (!state.model && !state.isLoadingModel) {
          const preferred = state.models.find((m) => m.id === state.config.selectedModelId && m.downloaded)
            || state.models.find((m) => m.downloaded && m.modelRelPath);
          if (preferred) {
            loadModel(preferred);
          } else {
            setFallbackVisible(true);
            notifyMenuContentReady("fallback_no_model");
          }
        }
      }).catch(() => {});
    } else {
      await tryFetchCatalog();
      const preferred = state.models.find((m) => m.id === state.config.selectedModelId && m.downloaded)
        || state.models.find((m) => m.downloaded && m.modelRelPath);
      if (preferred) {
        loadModel(preferred);
      } else {
        setFallbackVisible(true);
        notifyMenuContentReady("fallback_no_model");
      }
    }
  }

  function saveFastBootModel(entry) {
    if (!entry || !entry.id || !entry.folder || !entry.modelRelPath) return;
    try {
      const payload = {
        id: entry.id,
        name: entry.name || entry.id,
        folder: entry.folder,
        modelRelPath: entry.modelRelPath,
        downloaded: true,
        incomplete: false,
        motions: Array.isArray(entry.motions) ? entry.motions : [],
        triggers: Array.isArray(entry.triggers) ? entry.triggers : [],
      };
      window.localStorage.setItem("vw_fast_boot_model_v1", JSON.stringify(payload));
    } catch (_) {}
  }

  function loadFastBootModel() {
    try {
      const raw = window.localStorage.getItem("vw_fast_boot_model_v1");
      if (!raw) return null;
      const obj = JSON.parse(raw);
      if (!obj || typeof obj !== "object" || !obj.id || !obj.folder || !obj.modelRelPath) return null;
      obj.downloaded = true;
      obj.incomplete = false;
      return obj;
    } catch (_) {
      return null;
    }
  }

  init();
})();
