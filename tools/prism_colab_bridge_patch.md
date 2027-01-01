# Prism Smart Gallery テーマ側 (`modal_gpu.js` / `builder.js`) Colab Bridge 拡張ガイド

Android アプリ側の `window.LunarModal` (`ModalVisualBridge.kt`) は後方互換を保ったまま **Colab Bridge (`colab_bridge`)** に対応済みです。
Google Drive 同期済みの Prism テーマ側 JS に以下の UI・イベント呼び出しを追加すると、HUD からワンタップで **Modal ↔ Colab 切替 / 親PC経由の起動 / 残CU表示 / リモート切断** が使えるようになります。

## 1. `window.LunarModal.getModalStateJson()` に追加されたフィールド

```json
{
  "backend": "colab_bridge",
  "isModalActive": true,
  "isModalDirectActive": false,
  "isColabActive": true,
  "isCloudGpuActive": true,
  "gpuTier": "A100-40GB",
  "gpuHourlyHint": "Google AI Pro CU",
  "colab": {
    "sharedFolderId": "1AbCd...",
    "status": "ready",
    "url": "https://xxxx.trycloudflare.com",
    "hasToken": true,
    "gpu": "A100-40GB",
    "preferredGpu": "A100",
    "idleTimeoutSec": 240,
    "ccuBalance": 188.5,
    "updatedAtMs": 1798803000000,
    "isLive": true,
    "isRefreshing": false,
    "isStarting": false,
    "statusMessage": "起動完了 (A100-40GB) · 接続OK",
    "hostStatus": "online",
    "hostMessage": "起動完了"
  }
}
```

## 2. 追加された `window.LunarModal` メソッド

| メソッド | 説明 |
| :--- | :--- |
| `setImageGenBackend("colab_bridge")` | バックエンドを Colab GPU へ切替（共有フォルダ設定済みなら自動で `colab_endpoint.json` を再読込） |
| `setImageGenBackend("modal_serverless")` | Modal GPU へ切替 |
| `setImageGenBackend("pc_forge")` | 自宅 PC Forge へ切替 |
| `saveColabBridgeConfig(folderIdOrUrl, preferredGpu, idleTimeoutSec)` | 共有フォルダ ID・希望 GPU (`"A100"` / `"L4"`)・アイドル切断秒数を保存 |
| `refreshColabEndpoint(showToast)` | Google Drive の共有フォルダから `colab_endpoint.json` を再取得して自動適用 |
| `requestColabStart(preferredGpu, showToast)` | 親PCホストへ起動リクエストを送り、起動完了まで自動ポーリング＋自動接続 |
| `cancelColabStartWait()` | 起動待ちポーリングを中断 |
| `shutdownColabNow(showToast)` | Colab ワーカーへ `/shutdown` + 親PCへ停止指示を二重送信して即 `runtime.unassign()` |

## 3. HUD 組み込みスニペット例 (`modal_gpu.js`)

```javascript
// バックエンド切替（3トグル）
function switchCloudBackend(target) {
  // target: 'pc_forge' | 'modal_serverless' | 'colab_bridge'
  window.LunarModal?.setImageGenBackend(target);
}

// Colab ワンタップ起動 / 切断 / 同期
function startColabGpu(gpu = 'A100') {
  window.LunarModal?.requestColabStart(gpu, true);
}

function stopColabGpu() {
  window.LunarModal?.shutdownColabNow(true);
}

function syncColabEndpoint() {
  window.LunarModal?.refreshColabEndpoint(true);
}

// 状態描画（window.onLunarModalUpdated コールバック内）
function renderColabHudBadge(state) {
  const c = state.colab || {};
  const cuText = c.ccuBalance >= 0 ? `残 ${c.ccuBalance.toFixed(1)} CU` : 'CU未取得';
  const statusText = c.isStarting
    ? `⏳ ${c.statusMessage || '起動中…'}`
    : c.isLive
      ? `🟢 Colab ${c.gpu} 稼働中 (${cuText})`
      : `⚪ Colab 停止中 (${cuText})`;
  return statusText;
}
```
