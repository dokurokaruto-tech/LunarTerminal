# VIVID WAVE メニューテーマ & アプリ内全画面演出オーバーレイ機構

## 1. 概要

- **メニューUIテーマ `live2d_vivid_wave`**（Drive 配布型外部テーマ）
  - 既存テーマ `live2d_disco` の `window.LunarMenu` JS ブリッジおよび `/live2d/...` カタログ読み込み方式を踏襲しつつ、`SOUND VOLTEX VIVID WAVE (ver05)` のデザイン指針（ピンク `#ff2e86`・ディープマゼンタ `#c01060`・シアン `#10c0c0`・黒/白ハイコントラスト・45°斜めストライプ・斜めロゴ帯・六角形・斜めカットパネル）を適用したメニューテーマです。
  - Live2D モデル未取得・未設定時は、軽量 WebP の静止画立ち絵＋六角形装飾へ自動フォールバックするため画面が崩れません。
  - `shutter0` / `shutter1` / `shutter2` / `shutter3` の軽量化アセット（WebP + `shutter_manifest.json`）を同梱しています。
- **アプリ内全画面演出オーバーレイ機構 (`TransitionOverlayManager`)**
  - システムオーバーレイ権限（`SYSTEM_ALERT_WINDOW`）を一切使わず、`KennysApplication` の `ActivityLifecycleCallbacks` により現在のフォアグラウンド Activity の `decorView` 上へ 60fps Canvas オーバーレイ（`ShutterOverlayView`）を重畳します。
  - 宣言的ルール（JSON / SharedPreferences 永続化）によって、機能起動・UI操作・ライフサイクル・手動プレビューに任意のシャッター演出を割り当て可能です。
  - アセット欠損時はルール設定（既定: `skip`）に従い何もせず素通りするため、テーマ未同期環境でも動作を阻害しません。

## 2. 追加・変更ファイル一覧

### 追加ファイル（アプリ本体）
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/TransitionOverlayModels.kt`
  - ルールデータモデル（`id`, `enabled`, `trigger`, `animation`, `loopRange`, `minDurationMs`, `timeoutMs`, `dismissPolicy`, `blockInput`, `priority`, `cooldown`, `fallback`）、JSON 変換、純粋 Kotlin のルール判定エンジン `TransitionOverlayRuleEngine`。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/TransitionOverlayStore.kt`
  - `SharedPreferences` (`lunar_transition_overlay_prefs`) への JSON 永続化とデモ初期ルール提供。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/ShutterOverlayView.kt`
  - `Choreographer` 駆動 60fps シャッター描画ビューと `ShutterAssetResolver`（テーマフォルダからの軽量 WebP + マニフェスト解決・欠損時フォールバック）。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/TransitionOverlayManager.kt`
  - アプリ全体の全画面オーバーレイ制御・優先度/クールダウン管理・`markTargetReady` 通知。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/TransitionOverlaySettingsDialog.kt`
  - 有効/無効、アニメ選択、プレビュー再生、トリガー割当、詳細編集（入力遮断/透過・終了条件・最小表示時間・欠損時挙動）を行う設定UI。
- `app/src/test/java/com/example/kennys_dokidoki_wallpaper/TransitionOverlayRuleEngineTest.kt`
  - ルール JSON 往復・デモ設定・優先度・クールダウン・終了条件の JUnit ユニットテスト。

### 変更ファイル（アプリ本体）
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/KennysApplication.kt`
  - `TransitionOverlayManager.install(this)` を登録。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/MenuThemeActivity.kt`
  - `window.LunarMenu` に `openOverlaySettings()`, `triggerOverlay()`, `previewOverlayAnimation()`, `markOverlayTargetReady()`, `openAiChat()` を追加。
  - セクション起動 (`menu_icon_tap`)・テーマ切替 (`theme_switch`)・画面ロード開始 (`screen_load_start`) にトリガーを接続。`.webm` MIME に対応。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/HomeCarouselActivity.kt`
  - 標準カルーセルのアイコンタップ時にも `menu_icon_tap` トリガーを接続。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/MainActivity.kt`
  - 設定ハブ「操作・3D表示」カテゴリに「演出オーバーレイ設定」行を追加。画像タップからの AI チャット起動に `feature_launch / ai_chat` トリガーを接続。
- `app/src/main/java/com/example/kennys_dokidoki_wallpaper/LunarThemeManager.kt`
  - `ThemePreviewCanvasView` に `live2d_vivid_wave` 専用フォールバックプレビュー描画を追加。Drive 同期のバイナリ拡張子に `.webm` を追加。

### 追加ファイル（Drive 配布用テーマパッケージ）
- `theme_packages/live2d_vivid_wave/theme.json`
- `theme_packages/live2d_vivid_wave/preview.webp`（約 63 KB）
- `theme_packages/live2d_vivid_wave/menu/index.html`
- `theme_packages/live2d_vivid_wave/menu/style.css`
- `theme_packages/live2d_vivid_wave/menu/vivid_bg.js`
- `theme_packages/live2d_vivid_wave/menu/shutter_player.js`
- `theme_packages/live2d_vivid_wave/menu/controller.js`
- `theme_packages/live2d_vivid_wave/menu/app.js`
- `theme_packages/live2d_vivid_wave/menu/vendor/{pixi.min.js, live2dcubismcore.min.js, cubism4.min.js}`
- `theme_packages/live2d_vivid_wave/menu/assets/shutter/shutter_manifest.json`
- `theme_packages/live2d_vivid_wave/menu/assets/shutter/chara_dark.webp`（720×1028 / 約 117 KB）
- `theme_packages/live2d_vivid_wave/menu/assets/shutter/chara_light.webp`（720×762 / 約 127 KB）

## 3. Google Drive へのアップロード & 端末適用手順

### 方法 A: Google Drive 同期経由（推奨）
1. リポジトリ内の `theme_packages/live2d_vivid_wave/` フォルダを丸ごと、Google Drive の以下へアップロード（コピー）します：
   ```text
   My digital record/themes/live2d_vivid_wave/
   ├── theme.json
   ├── preview.webp
   └── menu/
       ├── index.html
       ├── style.css
       ├── app.js
       ├── controller.js
       ├── vivid_bg.js
       ├── shutter_player.js
       ├── vendor/
       └── assets/shutter/
           ├── shutter_manifest.json
           ├── chara_dark.webp
           └── chara_light.webp
   ```
2. アプリの「設定 → 操作・3D表示 → テーマ・UIプリセット」を開き、「Drive からテーマを同期」を実行します。
3. 「メニュー」タブに表示される **VIVID WAVE Stage** を選択します。

### 方法 B: ローカル直接配置（デバッグ用）
- 端末のアプリ内部領域 `filesDir/lunar_themes/live2d_vivid_wave/` に `theme_packages/live2d_vivid_wave/` の中身をそのまま配置すれば、Drive 同期なしでも即座に動作します。

## 4. テスト方法

### 自動テスト・ビルド検証
```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

### 実機確認チェックリスト
1. **テーマ表示 & フォールバック**: `live2d_vivid_wave` を選択し、Live2D モデル未取得時に静止画フォールバックで崩れず表示されること、および CAST からモデル取得後に Live2D が表示されること。
2. **ダーク/ライト切替**: 右レールの `TONE` ボタンでダーク（`#0b0b0b`）とライト（`#f7f7f7`）が切り替わること。
3. **シャッター演出 & トリガー**:
   - メニュー下部アイコンタップ → `shutter0`（ピンク斜め帯）が全画面再生され遷移すること。
   - ステージ上スワイプまたは右上 `▲ AI CHAT` → `shutter1`（ダーク絵）が再生され AI チャットが開くこと。
   - `FX` ボタンまたは設定「演出オーバーレイ設定」→ 各シャッターのプレビュー再生・ルール編集・有効/無効切替が機能し、アプリ再起動後も設定が保持されること。
4. **既存テーマ回帰なし**: `default`（標準カルーセル）および `live2d_disco` に切り替えて正常に動作すること。

## 5. 既知の制約

- `screen_port` の `baked` タイムライン（数十 MB・1フレーム約800命令）はモバイル端末での読み込み遅延・メモリ圧迫を避けるためそのまま同梱せず、`shutter_manifest.json`（フレームラベル定義）＋軽量 WebP（約 120 KB）＋ 60fps ベクター合成へ最適化しています。
- `TransitionOverlayManager` はアプリ内のフォアグラウンド Activity の `decorView` に重畳する方式のため、別アプリ（外部ブラウザ等）への遷移後は自動で閉じます（`SYSTEM_ALERT_WINDOW` 権限は不要）。
- `default` / `live2d_disco` を使用中でも、`live2d_vivid_wave` が端末内に同期されていればシャッターアセットを参照できますが、未同期時は `fallback = skip` のルールは素通りします（設定画面のプレビュー再生は `procedural` フォールバックで常に確認可能です）。
