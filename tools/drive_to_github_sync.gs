/**
 * Google Drive (LunarTerminal) -> GitHub 自動プッシュ & ステータス取得プロキシ用 Google Apps Script（リポジトリ限定高速検索版）
 *
 * 【仕組み】
 * - ドライブ全体検索をやめ、DRIVE_ROOT_FOLDER_ID (LunarTerminal) 配下のフォルダだけを再帰走査
 *   （.git / build 等の除外フォルダをスキップ）し、各フォルダで folder.searchFiles(modifiedDate > ...) を
 *   実行することで、別フォルダ（Live2Dアセット等）の大量ファイル追加の影響を完全に遮断します。
 * - 時間制限（TIME_BUDGET_MS）に達して途中打ち切りになった場合は LAST_SYNC_MS を進めず、
 *   次回の再実行で残りの変更を取りこぼさないようにします。
 * - テキストファイルは改行コード (CRLF/LF) を正規化したうえで Git blob SHA-1 を完全比較し、
 *   本当に変わったファイルだけを GitHub Git Data API で「1つのコミット」にまとめて push します。
 * - push された瞬間に GitHub Actions (.github/workflows/build-apk.yml) が自動起動し、
 *   最新 APK が GitHub Releases に公開されます。
 * - アプリから ?action=status&format=json で呼ぶと、GAS 内の GITHUB_TOKEN（認証済み 5,000回/時）を使って
 *   最新ビルド状況 (actions/runs) と最新リリース (releases/latest) をまとめて返します。
 *
 * 【スクリプト プロパティ】
 *   1. GITHUB_TOKEN         : GitHub の Fine-grained Personal Access Token
 *                             (All repositories or LunarTerminal / Contents: Read & write / Workflows: Read & write)
 *   2. GITHUB_OWNER         : dokurokaruto-tech
 *   3. GITHUB_REPO          : LunarTerminal
 *   4. GITHUB_BRANCH        : main
 *   5. DRIVE_ROOT_FOLDER_ID : 1SC-7GVmCdvsU_ZgzkYJ72WLEM7HQArV3
 *   6. TRIGGER_SECRET       : (任意) WebアプリURLをスマホから叩くときの合言葉
 */

const IGNORED_DIRS = new Set([
  ".git",
  ".gradle",
  ".idea",
  ".kotlin",
  ".cxx",
  ".artifacts",
  "build",
  "captures",
  "node_modules",
  "downloads",
  "backups",
  "__pycache__",
  ".venv",
  "venv",
  ".metadata",
  "muse-image-tester"
]);

// ルートからの相対パス単位で除外するランタイム・データフォルダ（Android側の data パッケージ等とは衝突しない）
const IGNORED_DIR_PATHS = new Set([
  "pc-generation-agent/data",
  "pc-generation-agent/generated",
  "pc-generation-agent/thumbnails"
]);

const IGNORED_FILES = new Set([
  "local.properties",
  ".DS_Store",
  "Thumbs.db",
  "connection-info.txt",
  "_index.json",
  "config.local.json",
  "agent.sqlite3",
  "library.sqlite3"
]);

const IGNORED_EXTENSIONS = [
  ".iml",
  ".apk",
  ".aab",
  ".zip",
  ".hprof",
  ".log",
  ".sqlite3",
  ".sqlite3-wal",
  ".sqlite3-shm",
  ".sqlite",
  ".db",
  ".db-wal",
  ".db-shm",
  ".lnk",
  ".png.json",
  ".jpg.json",
  ".jpeg.json",
  ".webp.json"
];

const TEXT_EXTENSIONS = [
  ".kt", ".kts", ".java", ".xml", ".json", ".yml", ".yaml",
  ".properties", ".gradle", ".gs", ".js", ".html", ".css",
  ".md", ".txt", ".py", ".sh", ".ps1", ".bat", ".pro", ".gitignore"
];

const MAX_FILE_BYTES = 5 * 1024 * 1024; // 5MB超の巨大ファイルはスキップ
const INITIAL_LOOKBACK_MS = 24 * 60 * 60 * 1000; // 初回は直近24時間の更新ファイルのみ対象
const TIME_BUDGET_MS = 60 * 1000; // 60秒ガード（アプリ側の90秒タイムアウト内に確実に返答）

/**
 * 定期トリガー / 手動実行のメイン関数（超高速差分スキャン）
 */
function syncDriveToGitHub() {
  return runSyncInternal_(false);
}

/**
 * 直近7日分のファイルを対象にスキャン（大きく遡りたいとき用）
 */
function syncLast7DaysToGitHub() {
  return runSyncInternal_(true);
}

/**
 * スマホのブラウザ・LunarTerminalアプリから 1 タップで同期 / ビルド状況取得を実行する Web アプリ用エンドポイント
 *
 * クエリパラメータ:
 *   - key=<TRIGGER_SECRET>   : 認証キー（設定時）
 *   - action=status          : Drive同期を行わず、認証済みGitHub APIで最新ビルド＆リリース状況をJSON返却
 *   - includeErrorLog=1      : action=status 時に build-error-latest のエラーログも取得
 *   - includeStatus=1        : 通常同期で差分0件のとき、そのまま最新ビルド＆リリース状況も同梱して返却
 *   - full=1                 : 直近7日分を対象にスキャン
 *   - format=json            : JSON形式で返却
 */
function doGet(e) {
  const props = PropertiesService.getScriptProperties();
  const expectedSecret = (props.getProperty("TRIGGER_SECRET") || "").trim();
  const providedSecret = (e && e.parameter && e.parameter.key) ? String(e.parameter.key).trim() : "";

  if (expectedSecret && providedSecret !== expectedSecret) {
    return ContentService
      .createTextOutput(JSON.stringify({ ok: false, error: "Unauthorized: invalid key" }))
      .setMimeType(ContentService.MimeType.JSON);
  }

  const action = (e && e.parameter && e.parameter.action)
    ? String(e.parameter.action).trim().toLowerCase()
    : "sync";

  if (action === "status") {
    const includeErrorLog = !!(e && e.parameter && e.parameter.includeErrorLog === "1");
    const statusResult = fetchGitHubBuildStatus_(props, includeErrorLog);
    return ContentService
      .createTextOutput(JSON.stringify(statusResult, null, 2))
      .setMimeType(ContentService.MimeType.JSON);
  }

  const deep = !!(e && e.parameter && e.parameter.full === "1");
  const result = runSyncInternal_(deep);
  result.supportsStatusProxy = true;

  const includeStatus = !!(e && e.parameter && e.parameter.includeStatus === "1");
  if (includeStatus && result.ok && (!result.changedFiles || result.changedFiles.length === 0)) {
    result.statusSnapshot = fetchGitHubBuildStatus_(props, false);
  }

  if (e && e.parameter && e.parameter.format === "json") {
    return ContentService
      .createTextOutput(JSON.stringify(result, null, 2))
      .setMimeType(ContentService.MimeType.JSON);
  }

  const owner = props.getProperty("GITHUB_OWNER") || "dokurokaruto-tech";
  const repo = props.getProperty("GITHUB_REPO") || "LunarTerminal";
  const actionsUrl = "https://github.com/" + owner + "/" + repo + "/actions";
  const releasesUrl = "https://github.com/" + owner + "/" + repo + "/releases";

  const statusColor = result.ok ? "#34C759" : "#FF3B30";
  const filesHtml = (result.changedFiles && result.changedFiles.length > 0)
    ? "<ul>" + result.changedFiles.map(function (p) { return "<li><code>" + escapeHtml_(p) + "</code></li>"; }).join("") + "</ul>"
    : "<p style='color:#98989F'>変更されたファイルはありませんでした。</p>";

  const html =
    "<!doctype html><html><head><meta charset='utf-8'>" +
    "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
    "<title>Drive → GitHub Sync</title>" +
    "<style>body{font-family:-apple-system,sans-serif;background:#111;color:#f2f2f7;padding:20px;line-height:1.6}" +
    ".card{background:#1c1c1e;border-radius:14px;padding:18px;max-width:560px;margin:0 auto}" +
    ".badge{display:inline-block;padding:4px 10px;border-radius:999px;font-weight:700;font-size:13px;background:" + statusColor + "22;color:" + statusColor + "}" +
    "a.btn{display:inline-block;margin:10px 8px 0 0;padding:10px 14px;border-radius:10px;background:#0a84ff;color:#fff;text-decoration:none;font-weight:600}" +
    "code{background:#2c2c2e;padding:2px 6px;border-radius:6px;font-size:12px}</style></head><body>" +
    "<div class='card'>" +
    "<div class='badge'>" + (result.ok ? "SYNC OK" : "ERROR") + "</div>" +
    "<h2 style='margin:10px 0 6px'>Drive → GitHub 同期結果</h2>" +
    "<p>" + escapeHtml_(result.message) + "</p>" +
    filesHtml +
    "<div><a class='btn' href='" + actionsUrl + "'>GitHub Actions を見る</a>" +
    "<a class='btn' style='background:#30d158' href='" + releasesUrl + "'>Releases (APK)</a></div>" +
    "</div></body></html>";

  return HtmlService.createHtmlOutput(html).setTitle("Drive → GitHub Sync");
}

/**
 * 認証済み GITHUB_TOKEN（5,000回/時）を使って最新ビルド状況と最新リリースを取得する。
 * アプリ側の未認証 GitHub API レート制限（60回/時）を回避するためのプロキシ。
 */
function fetchGitHubBuildStatus_(props, includeErrorLog) {
  const token = (props.getProperty("GITHUB_TOKEN") || "").trim();
  const owner = (props.getProperty("GITHUB_OWNER") || "dokurokaruto-tech").trim();
  const repo = (props.getProperty("GITHUB_REPO") || "LunarTerminal").trim();
  const actionsWebUrl = "https://github.com/" + owner + "/" + repo + "/actions";
  const releasesWebUrl = "https://github.com/" + owner + "/" + repo + "/releases";

  if (!token) {
    return {
      ok: false,
      kind: "status",
      error: "GITHUB_TOKEN is not configured in Script Properties"
    };
  }

  let latestRun = null;
  let runsError = null;
  const runsRes = ghRequestOptional_(token, "GET", "/repos/" + owner + "/" + repo + "/actions/workflows/build-apk.yml/runs?per_page=1");
  if (runsRes.ok && runsRes.data) {
    const runs = runsRes.data.workflow_runs;
    if (runs && runs.length > 0) {
      const top = runs[0];
      latestRun = {
        status: String(top.status || ""),
        conclusion: String(top.conclusion || ""),
        htmlUrl: String(top.html_url || actionsWebUrl)
      };
    }
  } else {
    runsError = runsRes.error || ("HTTP " + runsRes.code);
  }

  let latestRelease = null;
  let releaseError = null;
  const relRes = ghRequestOptional_(token, "GET", "/repos/" + owner + "/" + repo + "/releases/latest");
  if (relRes.ok && relRes.data) {
    const obj = relRes.data;
    const tagName = String(obj.tag_name || "").trim();
    const title = String(obj.name || "").trim() || tagName;
    const releaseNotes = String(obj.body || "").trim();
    const publishedAt = String(obj.published_at || "").trim();
    const releasePageUrl = String(obj.html_url || releasesWebUrl).trim() || releasesWebUrl;

    let apkName = null;
    let apkDownloadUrl = null;
    let apkSizeBytes = 0;
    const assets = obj.assets;
    if (assets && assets.length) {
      for (let i = 0; i < assets.length; i++) {
        const asset = assets[i];
        if (!asset || !asset.name) continue;
        const name = String(asset.name);
        if (name.toLowerCase().endsWith(".apk")) {
          apkName = name;
          apkDownloadUrl = asset.browser_download_url ? String(asset.browser_download_url) : null;
          apkSizeBytes = Number(asset.size || 0);
          break;
        }
      }
    }

    latestRelease = {
      tagName: tagName,
      title: title,
      releaseNotes: releaseNotes,
      publishedAt: publishedAt,
      releasePageUrl: releasePageUrl,
      apkName: apkName,
      apkDownloadUrl: apkDownloadUrl,
      apkSizeBytes: apkSizeBytes
    };
  } else {
    releaseError = relRes.error || ("HTTP " + relRes.code);
  }

  let buildErrorLog = null;
  const shouldFetchErrorLog = includeErrorLog || (latestRun && latestRun.conclusion.toLowerCase() === "failure");
  if (shouldFetchErrorLog) {
    const errRes = ghRequestOptional_(token, "GET", "/repos/" + owner + "/" + repo + "/releases/tags/build-error-latest");
    if (errRes.ok && errRes.data && errRes.data.body) {
      const trimmed = String(errRes.data.body).trim();
      if (trimmed) {
        buildErrorLog = trimmed;
      }
    }
  }

  return {
    ok: !!(latestRun || latestRelease),
    kind: "status",
    supportsStatusProxy: true,
    fetchedAt: new Date().toISOString(),
    latestRun: latestRun,
    latestRelease: latestRelease,
    buildErrorLog: buildErrorLog,
    runsError: runsError,
    releaseError: releaseError
  };
}

function runSyncInternal_(lookback7Days) {
  const startedMs = Date.now();
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) {
    return { ok: false, message: "別の同期処理が実行中です。少し待ってから再実行してください。", changedFiles: [] };
  }

  try {
    const props = PropertiesService.getScriptProperties();
    const token = (props.getProperty("GITHUB_TOKEN") || "").trim();
    const owner = (props.getProperty("GITHUB_OWNER") || "dokurokaruto-tech").trim();
    const repo = (props.getProperty("GITHUB_REPO") || "LunarTerminal").trim();
    const branch = (props.getProperty("GITHUB_BRANCH") || "main").trim();
    const rootFolderId = (props.getProperty("DRIVE_ROOT_FOLDER_ID") || "").trim();

    if (!token || !rootFolderId) {
      throw new Error("スクリプトプロパティに GITHUB_TOKEN と DRIVE_ROOT_FOLDER_ID を設定してください。");
    }

    const nowMs = Date.now();
    const lastSyncMs = Number(props.getProperty("LAST_SYNC_MS") || "0");
    // 初回は直近24時間、2回目以降は前回同期の2分前（最大7日前）から検索
    const cutoffMs = lookback7Days
      ? (nowMs - 7 * 24 * 60 * 60 * 1000)
      : (lastSyncMs > 0
          ? Math.max(nowMs - 7 * 24 * 60 * 60 * 1000, lastSyncMs - 120000)
          : (nowMs - INITIAL_LOOKBACK_MS));

    // 1. LunarTerminal ルートフォルダ配下のみを走査し、各フォルダで modifiedDate > cutoff を直接検索
    const searchResult = searchRecentRepoFiles_(rootFolderId, cutoffMs, startedMs);
    const candidates = searchResult.candidates;
    let timedOut = searchResult.timedOut;

    if (candidates.length === 0) {
      const elapsed = ((Date.now() - startedMs) / 1000).toFixed(1);
      if (timedOut) {
        return {
          ok: false,
          timedOut: true,
          message: "検索が制限時間（" + Math.round(TIME_BUDGET_MS / 1000) + "秒）に達して途中終了しました。LAST_SYNC_MS は更新していないため、そのまま再実行してください（" + elapsed + "秒 / " + searchResult.scannedFolders + "フォルダ走査）。",
          changedFiles: []
        };
      }
      props.setProperty("LAST_SYNC_MS", String(nowMs));
      return {
        ok: true,
        message: "変更候補はありません（最新状態です / " + elapsed + "秒 / " + searchResult.scannedFolders + "フォルダ走査）。",
        changedFiles: []
      };
    }

    // 2. 変更候補が見つかったときだけ GitHub の最新ツリーを取得
    const refData = ghRequest_(token, "GET", "/repos/" + owner + "/" + repo + "/git/ref/heads/" + branch);
    const latestCommitSha = refData.object.sha;
    const commitData = ghRequest_(token, "GET", "/repos/" + owner + "/" + repo + "/git/commits/" + latestCommitSha);
    const baseTreeSha = commitData.tree.sha;
    const treeData = ghRequest_(token, "GET", "/repos/" + owner + "/" + repo + "/git/trees/" + baseTreeSha + "?recursive=1");

    const remoteShaByPath = {};
    if (treeData.tree && treeData.tree.length) {
      for (let i = 0; i < treeData.tree.length; i++) {
        const entry = treeData.tree[i];
        if (entry.type === "blob") {
          remoteShaByPath[entry.path] = entry.sha;
        }
      }
    }

    // 更新日時が新しい順に並べる
    candidates.sort(function (a, b) { return b.updatedMs - a.updatedMs; });

    // 3. Git blob SHA-1 で厳密比較し、本当に変わったファイルだけ blob 作成
    const treeEntries = [];
    const changedFiles = [];

    for (let i = 0; i < candidates.length; i++) {
      if (Date.now() - startedMs > TIME_BUDGET_MS) {
        timedOut = true;
        Logger.log("Time budget reached; committing " + treeEntries.length + " files so far.");
        break;
      }
      const item = candidates[i];
      let bytes = item.file.getBlob().getBytes();
      if (isTextFile_(item.path)) {
        const lfText = Utilities.newBlob(bytes).getDataAsString("UTF-8").replace(/\r\n/g, "\n");
        bytes = Utilities.newBlob(lfText, "text/plain", item.path).getBytes();
      }
      const localSha = computeGitBlobSha1_(bytes);
      if (remoteShaByPath[item.path] === localSha) {
        continue;
      }

      const blobRes = ghRequest_(token, "POST", "/repos/" + owner + "/" + repo + "/git/blobs", {
        content: Utilities.base64Encode(bytes),
        encoding: "base64"
      });

      treeEntries.push({
        path: item.path,
        mode: item.path === "gradlew" ? "100755" : "100644",
        type: "blob",
        sha: blobRes.sha
      });
      changedFiles.push(item.path);
    }

    if (treeEntries.length === 0) {
      const elapsed = ((Date.now() - startedMs) / 1000).toFixed(1);
      if (timedOut) {
        return {
          ok: false,
          timedOut: true,
          message: "変更チェックが制限時間に達して途中終了しました。LAST_SYNC_MS は更新していないため、そのまま再実行してください（" + elapsed + "秒）。",
          changedFiles: []
        };
      }
      props.setProperty("LAST_SYNC_MS", String(nowMs));
      return { ok: true, message: "GitHub 側と内容が完全一致しているためコミット不要でした（" + elapsed + "秒）。", changedFiles: [] };
    }

    // 4. 新しい Tree → Commit → Branch Ref を 1 回のコミットで原子的に更新
    const newTree = ghRequest_(token, "POST", "/repos/" + owner + "/" + repo + "/git/trees", {
      base_tree: baseTreeSha,
      tree: treeEntries
    });

    const summaryNames = changedFiles.slice(0, 3).map(function (p) {
      return p.split("/").pop();
    }).join(", ");
    const moreSuffix = changedFiles.length > 3 ? " +" + (changedFiles.length - 3) + " files" : "";
    const commitMessage = "Sync from Drive: " + summaryNames + moreSuffix;

    const newCommit = ghRequest_(token, "POST", "/repos/" + owner + "/" + repo + "/git/commits", {
      message: commitMessage,
      tree: newTree.sha,
      parents: [latestCommitSha]
    });

    ghRequest_(token, "PATCH", "/repos/" + owner + "/" + repo + "/git/refs/heads/" + branch, {
      sha: newCommit.sha,
      force: false
    });

    if (!timedOut) {
      props.setProperty("LAST_SYNC_MS", String(nowMs));
    }
    const elapsed = ((Date.now() - startedMs) / 1000).toFixed(1);
    const partialNote = timedOut ? " ※制限時間により途中まで反映しました（LAST_SYNC_MS は維持しているため再実行で残りを同期できます）。" : "";
    const nonApkPrefixes = ["docs/", "theme_packages/", "pc-generation-agent/", "tools/", "jacket-manager/", "public/"];
    const requiresApkBuild = changedFiles.some(function (rawPath) {
      const lower = String(rawPath || "").trim().replace(/\\/g, "/").replace(/^\.?\//, "").toLowerCase();
      if (!lower || lower === "readme.md" || lower === ".gitignore" || lower === ".github/workflows/deploy-modal.yml") return false;
      if (nonApkPrefixes.some(function (p) { return lower.indexOf(p) === 0; })) return false;
      if (lower.endsWith(".md") || lower.endsWith(".png.json") || lower === "_index.json" || lower.endsWith("/_index.json") || lower.indexOf(".sqlite3") !== -1) return false;
      return true;
    });
    const buildNote = requiresApkBuild
      ? "GitHub Actions が自動でビルドを開始します。"
      : "アプリ再ビルド不要の変更のみのため APK ビルドは実行されません。";
    const msg = changedFiles.length + "件のファイルを GitHub (" + branch + ") にプッシュしました（commit: " + newCommit.sha.slice(0, 7) + " / " + elapsed + "秒）。" + buildNote + partialNote;
    Logger.log(msg);
    return { ok: true, timedOut: timedOut, message: msg, commitSha: newCommit.sha, changedFiles: changedFiles, requiresApkBuild: requiresApkBuild };
  } catch (err) {
    const errMsg = "同期エラー: " + (err && err.message ? err.message : String(err));
    Logger.log(errMsg);
    return { ok: false, message: errMsg, changedFiles: [] };
  } finally {
    lock.releaseLock();
  }
}

/**
 * rootFolderId (LunarTerminal) 配下のフォルダのみを再帰走査（IGNORED_DIRS 除外）し、
 * 各フォルダで folder.searchFiles(modifiedDate > cutoffIso and trashed = false) を実行する。
 * ドライブ全体検索を使わないため、別フォルダの大量アセット追加によるタイムアウトを完全に防ぐ。
 */
function searchRecentRepoFiles_(rootFolderId, cutoffMs, startedMs) {
  const cutoffIso = new Date(cutoffMs).toISOString();
  const query = "modifiedDate > '" + cutoffIso + "' and trashed = false";
  const rootFolder = DriveApp.getFolderById(rootFolderId);

  const outList = [];
  const seenPaths = {};
  const visitedFolderIds = {};
  const queue = [{ folder: rootFolder, relPath: "", depth: 0 }];
  let timedOut = false;
  let scannedFolders = 0;

  while (queue.length > 0) {
    if (Date.now() - startedMs > TIME_BUDGET_MS) {
      timedOut = true;
      Logger.log("Search time budget reached; collected " + outList.length + " files across " + scannedFolders + " folders.");
      break;
    }

    const current = queue.shift();
    const folder = current.folder;
    const folderId = folder.getId();
    if (visitedFolderIds[folderId] || current.depth > 20) {
      continue;
    }
    visitedFolderIds[folderId] = true;
    scannedFolders++;

    // このフォルダ直下で cutoffMs 以降に更新されたファイルのみを検索
    const files = folder.searchFiles(query);
    while (files.hasNext()) {
      if (Date.now() - startedMs > TIME_BUDGET_MS) {
        timedOut = true;
        Logger.log("File scan time budget reached; collected " + outList.length + " files across " + scannedFolders + " folders.");
        break;
      }
      const file = files.next();
      const name = file.getName();
      if (shouldIgnoreFile_(name)) {
        continue;
      }
      const mime = file.getMimeType();
      if (mime && mime.indexOf("application/vnd.google-apps.") === 0) {
        continue;
      }
      if (file.getSize() > MAX_FILE_BYTES) {
        continue;
      }

      const relPath = current.relPath ? (current.relPath + "/" + name) : name;
      if (seenPaths[relPath]) {
        continue;
      }
      seenPaths[relPath] = true;

      outList.push({
        path: relPath,
        file: file,
        updatedMs: file.getLastUpdated().getTime()
      });
    }

    if (timedOut) {
      break;
    }

    // 除外対象でないサブフォルダを走査キューに追加
    const subFolders = folder.getFolders();
    while (subFolders.hasNext()) {
      const sub = subFolders.next();
      const subName = sub.getName();
      const subRelPath = current.relPath ? (current.relPath + "/" + subName) : subName;
      if (IGNORED_DIRS.has(subName) || IGNORED_DIR_PATHS.has(subRelPath) || sub.isTrashed()) {
        continue;
      }
      queue.push({ folder: sub, relPath: subRelPath, depth: current.depth + 1 });
    }
  }

  return {
    candidates: outList,
    timedOut: timedOut,
    scannedFolders: scannedFolders
  };
}

function shouldIgnoreFile_(name) {
  if (IGNORED_FILES.has(name)) {
    return true;
  }
  const low = name.toLowerCase();
  for (let i = 0; i < IGNORED_EXTENSIONS.length; i++) {
    if (low.endsWith(IGNORED_EXTENSIONS[i])) {
      return true;
    }
  }
  return false;
}

function isTextFile_(path) {
  const low = path.toLowerCase();
  if (low === "gradlew") {
    return true;
  }
  for (let i = 0; i < TEXT_EXTENSIONS.length; i++) {
    if (low.endsWith(TEXT_EXTENSIONS[i])) {
      return true;
    }
  }
  return false;
}

function computeGitBlobSha1_(fileBytes) {
  const headerStr = "blob " + fileBytes.length + "\u0000";
  const headerBytes = Utilities.newBlob(headerStr).getBytes();
  const combined = headerBytes.concat(fileBytes);
  const digest = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_1, combined);
  return digest.map(function (b) {
    const v = (b < 0 ? b + 256 : b).toString(16);
    return v.length === 1 ? "0" + v : v;
  }).join("");
}

function ghRequestOptional_(token, method, apiPath, payload) {
  try {
    const url = "https://api.github.com" + apiPath;
    const options = {
      method: method,
      muteHttpExceptions: true,
      headers: {
        "Authorization": "Bearer " + token,
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "LunarTerminal-Drive-GitHub-Sync-GAS"
      }
    };
    if (payload !== undefined) {
      options.contentType = "application/json";
      options.payload = JSON.stringify(payload);
    }
    const res = UrlFetchApp.fetch(url, options);
    const code = res.getResponseCode();
    const body = res.getContentText();
    if (code < 200 || code >= 300) {
      return { ok: false, code: code, data: null, error: body.slice(0, 300) };
    }
    return { ok: true, code: code, data: body ? JSON.parse(body) : {}, error: null };
  } catch (err) {
    return { ok: false, code: 0, data: null, error: err && err.message ? err.message : String(err) };
  }
}

function ghRequest_(token, method, apiPath, payload) {
  const res = ghRequestOptional_(token, method, apiPath, payload);
  if (!res.ok) {
    throw new Error("GitHub API " + method + " " + apiPath + " failed (" + res.code + "): " + (res.error || ""));
  }
  return res.data || {};
}

function escapeHtml_(s) {
  return String(s || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}
