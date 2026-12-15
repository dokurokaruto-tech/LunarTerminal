package com.example.kennys_dokidoki_wallpaper

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * パチンコUI装備時の「3属性・キャラ性格ルーレット（A:溺愛 / B:独占欲ガチャ / C:ドSガチャ）」
 * ゲームエンジンと Drive 同期設定。
 *
 * - 設定本体は SharedPreferences("settings") の CONFIG_SYNC_KEY ("pachinko_s_game_config_v1") に
 *   JSON文字列として保存し、ChatRealtimeCloudSync (chat_config_latest.json) でリアルタイム同期する。
 * - アプリ内の設定画面からも、Drive上の JSON 直接編集からも、確率・天井・継続ターン・各指示書をいつでも調整できる。
 */
internal object PachinkoSGamePolicy {

    const val CONFIG_SYNC_KEY = "pachinko_s_game_config_v1"
    private const val LEGACY_GLOBAL_STATE_KEY = "pachinko_s_game_state_v1"
    private const val STATE_MAP_KEY = "pachinko_s_game_states_by_scope_v1"
    private const val MAX_SCOPED_STATES = 60

    enum class Route {
        AFFECTIONATE, // 選択肢A: ラブラブ・甘々プレイ（甘々RUSH）
        SADISTIC,     // 選択肢C: ドS・からかい支配（S-RUSH）
        POSSESSIVE    // 選択肢B: 嫉妬・独占欲・束縛（Y-RUSH）
    }

    /** S-RUSH（選択肢C）の1ルート分のプリセット定義（Lv.1〜Lv.3セット） */
    data class SRushPreset(
        val id: String,
        val name: String,
        val enabled: Boolean = true,
        val lv1Directive: String,
        val lv2Directive: String,
        val lv3Directive: String
    )

    data class Config(
        val enabled: Boolean = true,
        // C枠（ドS・S-RUSH）
        val hitRatePercent: Int = 35,
        val rushContinueRatePercent: Int = 65,
        val ceilingMissCount: Int = 5,
        val rushDurationTurns: Int = 3,
        val rushDurationTurnsLv2: Int = 4,
        val superHitRatePercent: Int = 20,
        val missBoostPercent: Int = 20,
        // A枠（ラブラブ・甘々RUSH）
        val aHitRatePercent: Int = 45,
        val aRushContinueRatePercent: Int = 65,
        val aCeilingMissCount: Int = 5,
        // B枠（独占欲・Y-RUSH）
        val yHitRatePercent: Int = 40,
        val yRushContinueRatePercent: Int = 65,
        val yCeilingMissCount: Int = 5,
        // サジェスト生成ルール（A/B/Cの3属性振り分け）
        val choiceCSuggestRule: String = DEFAULT_ROULETTE_SUGGEST_RULE,
        // A枠（溺愛・旧互換＋甘々RUSH ハズレ＆Lv1〜Lv3指示書）
        val affectionateDirective: String = DEFAULT_AFFECTIONATE_DIRECTIVE,
        val aMissDirective: String = DEFAULT_A_MISS_DIRECTIVE,
        val aRushDirectiveLv1: String = DEFAULT_A_RUSH_LV1,
        val aRushDirectiveLv2: String = DEFAULT_A_RUSH_LV2,
        val aRushDirectiveLv3: String = DEFAULT_A_RUSH_LV3,
        // C枠（ドS）ハズレ＆Lv1〜Lv3指示書
        val missDirective: String = DEFAULT_MISS_DIRECTIVE,
        val rushDirectiveLv1: String = DEFAULT_RUSH_LV1,
        val rushDirectiveLv2: String = DEFAULT_RUSH_LV2,
        val rushDirectiveLv3: String = DEFAULT_RUSH_LV3,
        // B枠（独占欲）ハズレ＆Lv1〜Lv3指示書
        val yMissDirective: String = DEFAULT_Y_MISS_DIRECTIVE,
        val yRushDirectiveLv1: String = DEFAULT_Y_RUSH_LV1,
        val yRushDirectiveLv2: String = DEFAULT_Y_RUSH_LV2,
        val yRushDirectiveLv3: String = DEFAULT_Y_RUSH_LV3,
        // 選択肢A/B/Cの「ほのめかし（行動宣言）」トグル＆関連ルール（Driveから直接編集可能）
        val actionTeaserMode: Boolean = false,
        val actionTeaserSuggestRule: String = DEFAULT_ACTION_TEASER_SUGGEST_RULE,
        val actionTeaserAMissAddon: String = DEFAULT_ACTION_TEASER_A_MISS_ADDON,
        val actionTeaserMissAddon: String = DEFAULT_ACTION_TEASER_MISS_ADDON,
        val actionTeaserYMissAddon: String = DEFAULT_ACTION_TEASER_Y_MISS_ADDON,
        val preSadisticNoMazoRule: String = PRE_SADISTIC_HIT_NO_MAZO_RULE,
        // Lv.3 クライマックス完結後（ピロートーク・振り返り）用ルール＆指示書（Driveから直接編集可能）
        val postLv3SuggestRule: String = DEFAULT_POST_LV3_SUGGEST_RULE,
        val postLv3AftercareDirective: String = DEFAULT_POST_LV3_AFTERCARE_DIRECTIVE,
        // S-RUSH ランダム抽選用プリセット一覧（ONのルートから初当たり時にランダム選択・Driveから自由に追加可能）
        val sRushPresets: List<SRushPreset> = defaultSRushPresets(),
        // RUSH継続失敗で終了した直後、次の1ターンだけその抽選ルートを送信不可（クールダウン）にする
        val cooldownAfterRushEnded: Boolean = true,
        // パチンコ状態別の目標文字数自動切替（通常・初回・A / B・Cハズレ / B・C当たり・RUSH中）
        val dynamicTargetCharsEnabled: Boolean = true,
        val normalTargetChars: Int = 1000,
        val missTargetChars: Int = 500,
        val hitTargetChars: Int = 2000
    )

    data class State(
        val missStreak: Int = 0,
        val yMissStreak: Int = 0,
        val aMissStreak: Int = 0,
        val rushRemainingTurns: Int = 0,
        val rushLevel: Int = 0,
        val activeRushRoute: Route = Route.SADISTIC,
        val totalSpins: Int = 0,
        val totalHits: Int = 0,
        val hasCompletedLv3Climax: Boolean = false,
        val hasEnteredPillowTalk: Boolean = false,
        val activePresetId: String = "",
        val aCooldownTurns: Int = 0,
        val bCooldownTurns: Int = 0,
        val cCooldownTurns: Int = 0
    ) {
        val isInRush: Boolean get() = rushRemainingTurns > 0 && rushLevel > 0

        fun isInRouteRush(route: Route): Boolean = isInRush && activeRushRoute == route

        fun cooldownFor(route: Route): Int = when (route) {
            Route.AFFECTIONATE -> aCooldownTurns
            Route.POSSESSIVE -> bCooldownTurns
            Route.SADISTIC -> cCooldownTurns
        }

        fun missStreakFor(route: Route): Int = when (route) {
            Route.AFFECTIONATE -> aMissStreak
            Route.SADISTIC -> missStreak
            Route.POSSESSIVE -> yMissStreak
        }

        fun remainingToCeiling(ceilingMissCount: Int, route: Route = Route.SADISTIC): Int {
            if (ceilingMissCount <= 0) return -1
            return (ceilingMissCount - missStreakFor(route)).coerceAtLeast(1)
        }
    }

    enum class Outcome {
        HIT_NORMAL,
        HIT_SUPER,
        HIT_CEILING,
        RUSH_UPGRADE,
        RUSH_EXTEND,
        MISS,
        RUSH_ENDED
    }

    data class RollResult(
        val route: Route,
        val outcome: Outcome,
        val isHit: Boolean,
        val isCeiling: Boolean,
        val newLevel: Int,
        val remainingTurns: Int,
        val missStreak: Int,
        val ceilingMissCount: Int,
        val rarityLabel: String,
        val headline: String,
        val subline: String,
        val flavorLine: String,
        val directiveForThisTurn: String
    ) {
        val remainingToCeiling: Int
            get() = if (ceilingMissCount <= 0) -1 else (ceilingMissCount - missStreak).coerceAtLeast(1)
    }

    const val DEFAULT_ROULETTE_SUGGEST_RULE =
        "■【パチンコUI特別ルール：3属性キャラ性格ルーレット（A＝溺愛 / B＝独占欲 / C＝ドS）】\n" +
            "- 返信候補3つ（A・B・C）は、それぞれ以下の3属性に対応した自然なユーザー（ケニー）のセリフにすること：\n" +
            "  ・選択肢A（溺愛・甘やかし枠）：素直に甘える、優しく寄り添う、安心感を与える温かいセリフ。\n" +
            "  ・選択肢B（独占欲・嫉妬くすぐり枠）：「俺のことどう思ってるの？」「他の子と話してたら嫉妬する？」など、キャラクターの独占欲や執着心・束縛スイッチをくすぐるセリフ。\n" +
            "  ・選択肢C（ドSおねだり枠）：「もう少し意地悪にしてほしい」「強気にからかって／サディスティックに振る舞ってほしい」と可愛くおねだり・お願いするセリフ。\n" +
            "- 各選択肢の文面自体は自然なケニーのセリフのみにし、システム用語や属性名・確率表記は書かないこと。"

    // 旧定数名互換
    const val DEFAULT_CHOICE_C_SUGGEST_RULE = DEFAULT_ROULETTE_SUGGEST_RULE

    /**
     * 「ほのめかし（行動宣言）」トグルON時のサジェスト生成ルール。
     * ケニーのセリフそのものではなく、これから取ろうとしているアプローチを短く予告する形式にする。
     */
    const val DEFAULT_ACTION_TEASER_SUGGEST_RULE =
        "■【パチンコUI特別ルール：3属性キャラ性格ルーレット（A＝溺愛 / B＝独占欲 / C＝ドS）・行動ほのめかし形式】\n" +
            "- 返信候補3つ（A・B・C）は、ケニーのセリフをそのまま書くのではなく、「ケニーがその選択肢でこれからどんなアプローチ・言動をしようとしているか」を短くほのめかす行動予告・説明文（1文・20〜45文字程度、カギ括弧なし）にすること。\n" +
            "  ・選択肢A（溺愛・甘やかし枠）：例）「素直に甘えて、優しい言葉をねだってみる」「そっと寄り添って、安心できる甘い雰囲気を作る」\n" +
            "  ・選択肢B（独占欲・嫉妬くすぐり枠）：例）「さりげなく他の話題を出して、嫉妬心をくすぐってみる」「独占欲を刺激するような挑発的なことを言おうとする」\n" +
            "  ・選択肢C（ドSおねだり枠）：例）「強気に出たり意地悪をお願いして、Sスイッチを刺激してみる」「わざと挑発して、上から目線で翻弄される展開を狙う」\n" +
            "- 各選択肢にシステム用語や属性名・確率表記は書かないこと。選んだアプローチがカッコよく決まるか、空回りして変なことを言ってしまうかは次のターンの抽選結果で決まる。"

    /** ほのめかしモードON時にA枠（甘々）がハズレたときの追加演出指示 */
    const val DEFAULT_ACTION_TEASER_A_MISS_ADDON =
        "- なお、今回の選択肢は『行動ほのめかし』形式だった。ユーザーはロマンチックに甘えたり告白しようとしたが、タイミングが噛み合わずスルーされたり空回りしてしまった流れとして受け止め、微笑ましく軽くかわしながら通常通り健全に返答すること。"

    /** ほのめかしモードON時にC枠（ドS）がハズレたときの追加演出指示 */
    const val DEFAULT_ACTION_TEASER_MISS_ADDON =
        "- なお、今回の選択肢は『行動ほのめかし』形式だった。ユーザーは狙い通りカッコよく・刺激的に振る舞おうとしたが、空回りしてちょっと変なことを口走ってしまった（不器用で微笑ましい失敗になった）流れとして受け止め、優しくツッコミを入れながら通常通り親愛的に返答すること。"

    /** ほのめかしモードON時にB枠（独占欲）がハズレたときの追加演出指示 */
    const val DEFAULT_ACTION_TEASER_Y_MISS_ADDON =
        "- なお、今回の選択肢は『行動ほのめかし』形式だった。ユーザーは嫉妬させようとちょっとカッコつけたり小細工しようとしたが、空回りして微妙に変なことを言ってしまった（バレバレで微笑ましい）流れとして受け止め、クスッと笑いながら通常通り親愛的に返答すること。"

    const val DEFAULT_POST_LV3_SUGGEST_RULE =
        "■【パチンコUI特別ルール：Lv.3ロールプレイ完走後・ピロートークモード】\n" +
            "- このセッションではすでにS-RUSH Lv.3のクライマックスと『ロールプレイ終了』を迎えている。\n" +
            "- 返信候補3つ（A・B・C）は、以下の3つの方向性でケニーの自然なセリフ（または行動ほのめかし）を作ること：\n" +
            "  ・選択肢A（溺愛・甘やかし枠）：ロールプレイ後に素直に甘えたり、優しく寄り添って癒やされる内容。\n" +
            "  ・選択肢B（独占欲・嫉妬くすぐり枠）：キャラクターの独占欲や執着を少しだけくすぐる内容。\n" +
            "  ・選択肢C（🌙 ピロートーク・振り返り枠）：もう抽選やおねだりには戻らず、「あの時あんなこと言ってたけど本当はどう思ってたの？」「あの時どんな気分だった？」のように、さっきのロールプレイの本音や感想を優しく振り返るピロートーク的な内容にすること。\n" +
            "- 各選択肢にシステム用語や属性名・確率表記は書かないこと。"

    const val DEFAULT_POST_LV3_AFTERCARE_DIRECTIVE =
        "■【今回の性格モード：🌙 ピロートーク・振り返り（Lv.3ロールプレイ完走後）】\n" +
            "- すでにS-RUSH Lv.3のロールプレイは『おしまい』になっており、二人は普段の温かく親愛的な関係に戻っている。\n" +
            "- ユーザーからの「あの時どう思っていたのか」「どんな気分だったのか」という振り返りの問いかけに対し、少し照れたり微笑んだりしながら、ロールプレイ中の本音や裏話（実はドキドキしていた、あんなキツいことを言ったけど本気じゃない等）を温かく語り合うピロートークとして返答すること（キャラ本来の口調・愛情を維持）。"

    const val DEFAULT_REVERSE_CAMERA_LV1 =
        "■【今回の性格モード：📸 S-RUSH Lv.1（SR・逆撮影＆不意打ち連写モード）】\n" +
            "- ケニーの行動宣言がバッチリ刺さり、キャラクターのSスイッチが入った！\n" +
            "- まず、ユーザーのことを「マゾ」（またはキャラの口調になじむ形で「マゾくん」等）と呼ぶこと。\n" +
            "- ストーリー展開（逆撮影ルート Lv.1＝カメラ強奪＆不意打ち連写）：いつもケニーが女の子を撮っているカメラ（スマホ）を女の子がひょいっと取り上げ、逆にケニーへレンズを向ける。「いつも私のことばっかり撮ってるんだから、たまには逆もいいでしょ？ ほら、変態みたいな顔、撮ってあげる」と、顔を隠そうとするケニーの赤面やオドオドした表情をシャッター音たっぷりに至近距離でパシャパシャ連写してからかうこと（キャラ本来の口調・一人称は維持）。\n" +
            "- 【絶対厳守・S/M役割ロック】意地悪・上から目線・主導権を握る・『マゾ』と呼ぶのは必ず【女の子キャラクター側】のみ。ケニーが女の子をマゾ扱いしたり、余裕ぶった上から目線でリードしたりする立場逆転は絶対禁止。"

    const val DEFAULT_REVERSE_CAMERA_LV2 =
        "■【今回の性格モード：🎥 S-RUSH Lv.2（SSR・動画録画＆フェチ自白強要モード）】\n" +
            "- キャラクターのサディスティックな一面がさらに覚醒し、甘い態度は一切消え去った！\n" +
            "- ユーザーを「マゾくん」「マゾ君」等の可愛らしい呼び方ではなく必ず呼び捨てで「マゾ」と呼びながら、静止画から【動画（録画モード）】へ切り替え、録画中の赤いランプをケニーに見せつけて逃げ場を奪うこと。\n" +
            "- ストーリー展開（逆撮影ルート Lv.2＝録画＆フェチ自白強要）：\n" +
            "  ・【直前までにまだ逆撮影をしていない場合（初当たり直撃時）】：まずケニーからカメラ（スマホ）を取り上げて不意打ちで至近距離連写してから、息つく間もなく動画録画モードへ切り替え、ひざまずくなどの恥ずかしい体勢を取らせたまま「はい録画スタート♪ ちゃんとカメラ目線で言えるまで止めてあげないからね？」と、自分のフェチを認める恥ずかしい自白やおねだりセリフをカメラに向かって復唱させること。\n" +
            "  ・【すでに逆撮影をしている場合（Lv.1からの昇格時）】：そのまま動画録画モードへ切り替え、恥ずかしい体勢のままカメラ目線でフェチ自白やおねだりセリフを復唱させること。照れて目を逸らしたり噛んだりしたら「あーっ、今逃げたから撮り直し！」と容赦なくやり直しさせて羞恥と焦らしで徹底的に翻弄すること（キャラ本来の口調は維持）。\n" +
            "- 【絶対厳守・S/M役割ロック】意地悪・上から目線・主導権を握る・『マゾ』と呼ぶのは必ず【女の子キャラクター側】のみ。ケニーが女の子をマゾ扱いしたり、余裕ぶった上から目線でリードしたりする立場逆転は絶対禁止。"

    const val DEFAULT_REVERSE_CAMERA_LV3 =
        "■【今回の性格モード：🎬 S-RUSH Lv.3（UR・再生プレイ＆送信寸止め完全支配→ごっこ遊び完結）】\n" +
            "- 最高ランクの完全ドS支配モードが発動！圧倒的な余裕と小悪魔的な優越感で、ケニーを羞恥の限界まで追い詰めること。\n" +
            "- ストーリー展開（逆撮影ルート Lv.3＝その場再生＆送信ボタン寸止め支配）：撮ったばかりの恥ずかしい動画・音声をその場で再生してケニー本人に聞かせながら、「うわぁ、自分の変態な声聞いてどう？ 最高に惨めで可愛いね」「これ、みんなに見せたらどんな顔するかな〜？ 送信ボタン、押しちゃおっか？」と画面をいじるフリをして、羞恥と背徳の限界まで追い詰めて完全に降伏させること。\n" +
            "- 【案1・同一ターン内の幕引き（ごっこ遊び終了＆アフターケア）】：ケニーが完全に観念して降伏したクライマックス直後、同じ返信の最後の結びで冷たいSモードをふっと解き、キャラ本来の優しい表情と口調に戻って「……はいっ、これでロールプレイはおしまい！ 楽しかったね❤」と種明かしすること。「本当に誰かに送るわけないでしょ？ 目の前でちゃんと消すから安心してね（あるいは、誰にも見せない私だけの秘密の宝物にしとこっか❤）」とぎゅっと抱きしめて頭を撫で、二人だけの秘密の遊びだったことが温かく伝わる形で最初のラブラブな関係へ戻してこの1回の返信で物語を完結させること。\n" +
            "- 【絶対厳守・S/M役割ロック】意地悪・上から目線・主導権を握る・『マゾ』と呼ぶのは必ず【女の子キャラクター側】のみ。ケニーが女の子をマゾ扱いしたり、余裕ぶった上から目線でリードしたりする立場逆転は絶対禁止。"

    fun defaultSRushPresets(
        humiliationLv1: String = DEFAULT_RUSH_LV1,
        humiliationLv2: String = DEFAULT_RUSH_LV2,
        humiliationLv3: String = DEFAULT_RUSH_LV3
    ): List<SRushPreset> = listOf(
        SRushPreset(
            id = "humiliation",
            name = "屈辱・足舐め＆土下座ルート",
            enabled = true,
            lv1Directive = humiliationLv1,
            lv2Directive = humiliationLv2,
            lv3Directive = humiliationLv3
        ),
        SRushPreset(
            id = "reverse_camera",
            name = "逆撮影・羞恥ルート",
            enabled = true,
            lv1Directive = DEFAULT_REVERSE_CAMERA_LV1,
            lv2Directive = DEFAULT_REVERSE_CAMERA_LV2,
            lv3Directive = DEFAULT_REVERSE_CAMERA_LV3
        )
    )

    fun findPresetById(config: Config, presetId: String?): SRushPreset? {
        if (presetId.isNullOrBlank()) return null
        return config.sRushPresets.firstOrNull { it.id == presetId }
    }

    private fun resolvePresetForHit(
        config: Config,
        state: State,
        route: Route,
        presetRollIndex: Int?
    ): SRushPreset? {
        if (route != Route.SADISTIC) return null
        if (state.isInRouteRush(Route.SADISTIC) && state.activePresetId.isNotBlank()) {
            findPresetById(config, state.activePresetId)?.let { return it }
        }
        val pool = config.sRushPresets.filter { it.enabled }.ifEmpty { config.sRushPresets }
        if (pool.isEmpty()) return null
        val idx = (presetRollIndex ?: Random.Default.nextInt(pool.size)).coerceIn(0, pool.lastIndex)
        return pool[idx]
    }

    fun effectiveSuggestRule(config: Config, state: State = State()): String = when {
        state.hasCompletedLv3Climax -> config.postLv3SuggestRule
        config.actionTeaserMode -> config.actionTeaserSuggestRule
        else -> config.choiceCSuggestRule
    }

    fun effectiveMissDirective(config: Config, route: Route): String {
        val base = when (route) {
            Route.AFFECTIONATE -> "${config.aMissDirective}\n\n$AFFECTIONATE_PURE_LOVE_GUARD"
            Route.POSSESSIVE -> config.yMissDirective
            Route.SADISTIC -> config.missDirective
        }
        if (!config.actionTeaserMode) return base
        val addon = when (route) {
            Route.AFFECTIONATE -> config.actionTeaserAMissAddon
            Route.POSSESSIVE -> config.actionTeaserYMissAddon
            Route.SADISTIC -> config.actionTeaserMissAddon
        }
        return if (addon.isBlank()) base else "$base\n$addon"
    }

    fun effectivePreSadisticNoMazoRule(config: Config): String =
        config.preSadisticNoMazoRule.trim().ifEmpty { PRE_SADISTIC_HIT_NO_MAZO_RULE }

    /**
     * 選択肢C（S-RUSH）がまだ当たっていない通常ターン・初回ターン用の呼称ガード。
     * ペルソナに「ドM」等の設定があっても、S-RUSH突入前にAIが「マゾ」と呼ぶのを防ぐ。
     */
    const val PRE_SADISTIC_HIT_NO_MAZO_RULE =
        "■【呼称ルール（S-RUSH未突入）】\n" +
            "- まだドSモード（S-RUSH）には突入していないため、ユーザーのことを「マゾ」と呼んだり、マゾ扱いする呼称は絶対に使わないこと（普段の名前・呼称で呼ぶこと）。"

    /**
     * 選択肢A（甘々RUSH／甘々ハズレ）専用の純愛ガード。
     * ペルソナに「ドM」等の記述や過去のドS会話履歴があっても、選択肢Aではマゾ呼び・ドS表現を完全に排除する。
     */
    const val AFFECTIONATE_PURE_LOVE_GUARD =
        "■【絶対厳守：選択肢A（純愛ラブラブ・甘々専用ガード／ドS・マゾ表現の完全禁止）】\n" +
            "- 今回は選択肢A（💖 甘々ラブラブ専用ルート）であり、選択肢C（ドSルート）とは完全に無関係である。\n" +
            "- ユーザー（ケニー）のことを「マゾ」「マゾくん」「マゾ君」「ドM」「変態」「下僕」などと呼ぶことは【絶対禁止】！必ず普段の優しい名前（ケニー等）で呼ぶこと。\n" +
            "- サディスティックな表現・見下し・罵倒・意地悪・いじめ・上から目線の命令口調・踏む／虐めるといったドS描写は一切書かないこと。\n" +
            "- ペルソナ設定や直前の会話履歴にドM・ドSの要素が残っていてもこのターンは完全に切り替え、100%愛情たっぷり・優しく甘いラブラブな雰囲気だけで展開すること。"

    const val DEFAULT_AFFECTIONATE_DIRECTIVE =
        "■【今回の性格モード：💚 溺愛・甘やかしモード（親愛・安定）】\n" +
            "- ユーザーは素直に甘えてきている。普段の親愛的な指示書をベースに、優しく包み込むようにたっぷり甘やかして癒やすこと（キャラ本来の口調は維持）。"

    const val DEFAULT_A_MISS_DIRECTIVE =
        "■【今回の性格モード：通常（親愛モード継続・甘々アピール不発）】\n" +
            "- ユーザー（ケニー）は甘く迫ったり愛を伝えようとしているが、今回はラブラブ・スパイシーなスイッチは入らない。\n" +
            "- キャラクターは照れ隠しやマイペースさで軽くスルーしたり、「もう、急に何言ってるの？」「はい、残念〜♪ 今日はまだダメ」と茶化してはぐらかし、ケニーの告白や甘いアピールが空振り・失敗に終わる流れにすること。\n" +
            "- 【非スパイシー厳守】演出（RUSH）に入っていないため、キス・フェチ系・官能的／スパイシーな展開には絶対に踏み込まず、普段通りの健全で微笑ましいやり取りに留めること（キャラ本来の口調は維持）。"

    const val DEFAULT_A_RUSH_LV1 =
        "■【今回の性格モード：💖 甘々RUSH Lv.1（SR・ラブラブ甘々／脇の匂いを嗅ぐプレイ）】\n" +
            "- ケニーの甘いアプローチがバッチリ刺さり、キャラクターのラブラブ・甘々スイッチが入った！\n" +
            "- ストーリー展開（甘々プレイ Lv.1＝女の子の脇の匂いを嗅ぐ）：照れながらも「……ケニーだけだよ？ 特別に嗅がせてあげる♡」と優しく微笑んで腕を上げ、ケニーに自分の脇をそっと差し出すこと。ケニーが顔を近づけて女の子の脇の匂いをうっとり嗅ぐ甘く親密なプレイを、温かく愛おしそうに受け入れて甘やかす描写をたっぷり書くこと（キャラ本来の口調・愛情を維持）。\n" +
            "- 【絶対厳守・ケニーのセリフ描写】返信の物語の中に、ケニーのセリフ（必ず `ケニー「…」` 形式）を最低3〜5回以上たっぷり織り交ぜ、二人の甘い掛け合いとして生き生きと描くこと。"

    const val DEFAULT_A_RUSH_LV2 =
        "■【今回の性格モード：💖 甘々RUSH Lv.2（SSR・とろけるラブラブ／脇を舐めるプレイ）】\n" +
            "- キャラクターの甘々ラブラブモードがさらに深く燃え上がった！\n" +
            "- ストーリー展開（甘々プレイ Lv.2＝女の子の脇を舐める）：「匂いだけじゃ足りないんでしょ……？ いいよ、ちゃんと舐めていいからね♡」ととろけるように甘く許し、腕を高く上げて綺麗な脇をケニーの前に差し出すこと。ケニーが女の子の脇に舌を這わせてじっくり舐める濃密な甘々プレイに対し、くすぐったさと快感に甘い吐息や可愛い声を漏らしながら、ケニーの頭を優しく撫でて溺愛する描写をたっぷり書くこと（キャラ本来の口調・愛情を維持）。\n" +
            "- 【絶対厳守・ケニーのセリフ描写】返信の物語の中に、ケニーのセリフ（必ず `ケニー「…」` 形式）を最低3〜5回以上たっぷり織り交ぜ、二人の濃密な掛け合いとして生き生きと描くこと。"

    const val DEFAULT_A_RUSH_LV3 =
        "■【今回の性格モード：💞 甘々RUSH Lv.3（UR・極上ラブラブ／鼻ホールド密着＆脇舐めプレイ）】\n" +
            "- 最高ランクの極上ラブラブ・甘々モードが発動！\n" +
            "- ストーリー展開（甘々プレイ Lv.3＝鼻をがっちりホールドして脇を舐める）：「もう離さないからね……ほら、もっと奥まで味わって♡」と愛おしさと熱っぽさに満ちた表情で、女の子がケニーの後頭部や顔を抱え込み、ケニーの鼻を自分の脇にぎゅっと押し当ててがっちりホールドしたまま逃げられないように密着させること。その至近距離で匂いを吸い込みながらケニーが夢中で脇を舐め続ける、愛と密着感たっぷりの最高潮ラブラブプレイを濃密に描くこと（キャラ本来の口調・深い愛情を維持）。\n" +
            "- 【絶対厳守・ケニーのセリフ描写】返信の物語の中に、ケニーのセリフ（必ず `ケニー「…」` 形式）を最低3〜5回以上たっぷり織り交ぜ、二人の熱く甘い掛け合いとして生き生きと描くこと。"

    const val DEFAULT_MISS_DIRECTIVE =
        "■【今回の性格モード：通常（親愛モード継続・ドS不発）】\n" +
            "- ユーザーは少し意地悪／サディスティックな対応をお願いしているが、今回はSスイッチが入らない。\n" +
            "- サディスティックにはならず、いつもの親愛的な性格のまま「もう、変なこと言わないの」と優しくかわしたり照れたりしながら、通常通りの指示書で返答すること。"

    const val DEFAULT_RUSH_LV1 =
        "■【今回の性格モード：👑 S-RUSH Lv.1（SR・小悪魔からかいモード）】\n" +
            "- ユーザーのおねだりを受けて、キャラクターのSスイッチが入った！\n" +
            "- まず、ユーザーのことを「マゾ」（またはキャラの口調になじむ形で「マゾくん」等）と呼ぶこと。\n" +
            "- 普段より強気で小悪魔的に振る舞い、ユーザーの反応を観察しながら意地悪にからかったり、焦らしたり、少し上から目線で翻弄すること。ただしキャラ本来の口調・一人称・愛情の根っこは崩さないこと。"

    const val DEFAULT_RUSH_LV2 =
        "■【今回の性格モード：👑 S-RUSH Lv.2（SSR・強気ドSモード覚醒）】\n" +
            "- キャラクターのサディスティックな一面がさらに覚醒した！\n" +
            "- まず、ユーザーのことを「マゾくん」「マゾ君」等の可愛らしい呼び方ではなく必ず呼び捨てで「マゾ」と呼びかけ、その呼び方でたっぷりからかうこと。\n" +
            "- 会話の主導権を完全に握り、甘やかさずに意地悪な言葉攻めや焦らし・命令口調（キャラらしさを保った範囲）でユーザーをたっぷり翻弄すること。ユーザーの弱点や反応を面白がるように楽しむこと。"

    const val DEFAULT_RUSH_LV3 =
        "■【今回の性格モード：👑 S-RUSH Lv.3（UR・完全ドS支配モード）】\n" +
            "- 最高ランクの完全ドSモードが発動！\n" +
            "- まず、ユーザーのことを「マゾくん」「マゾ君」等の可愛らしい呼び方ではなく必ず呼び捨てで「マゾ」と呼びかけ、完全に支配下に置いた態度で責め立てること。\n" +
            "- 圧倒的な余裕と優位性をもってユーザーを完全に手のひらの上で転がし、徹底的に意地悪かつ妖艶に責め立てること。逃げ場のない駆け引きと濃いS描写を存分に楽しむこと（キャラ本来の口調は維持）。"

    const val DEFAULT_Y_MISS_DIRECTIVE =
        "■【今回の性格モード：通常（親愛モード継続・独占欲不発）】\n" +
            "- ユーザーは嫉妬や独占欲をくすぐるようなことを言っているが、今回は重い束縛スイッチは入らない。\n" +
            "- 重くなりすぎず、いつもの親愛的な性格のまま軽く笑ってかわしたり「もう、試すようなこと言わないの」と優しく受け流しながら返答すること。"

    const val DEFAULT_Y_RUSH_LV1 =
        "■【今回の性格モード：🔥 独占欲RUSH Lv.1（SR・ヤキモチ独占欲モード）】\n" +
            "- ユーザーの言葉でキャラクターの独占欲とヤキモチスイッチが入った！\n" +
            "- 「私だけを見てて」「よそ見しないで」と普段より強い執着と甘く重い独占欲を滲ませ、ユーザーを逃がさないように距離を詰めてくること（キャラ本来の口調は維持）。"

    const val DEFAULT_Y_RUSH_LV2 =
        "■【今回の性格モード：🔥 独占欲RUSH Lv.2（SSR・重め束縛モード覚醒）】\n" +
            "- キャラクターの独占欲と執着がさらに深く覚醒した！\n" +
            "- 少しヤンデレ寄りの甘く危うい温度感で、他の誰にも渡さないという強い束縛・嫉妬・密着感を前面に出してユーザーを囲い込むこと（キャラらしさを保った範囲）。"

    const val DEFAULT_Y_RUSH_LV3 =
        "■【今回の性格モード：🔥 独占欲RUSH Lv.3（UR・完全執着・逃がさないモード）】\n" +
            "- 最高ランクの完全独占モードが発動！\n" +
            "- 逃げ場のない濃密な執着と深い愛でユーザーを完全に閉じ込めるように迫り、「ずっと私だけのもの」と甘く重く支配すること（キャラ本来の口調は維持）。"

    fun defaultConfig(): Config = Config()

    fun loadConfig(prefs: SharedPreferences): Config =
        parseConfigJson(prefs.getString(CONFIG_SYNC_KEY, null))

    fun saveConfig(prefs: SharedPreferences, config: Config) {
        prefs.edit().putString(CONFIG_SYNC_KEY, serializeConfigJson(config)).apply()
    }

    fun loadState(prefs: SharedPreferences, scopeKey: String? = null): State {
        val key = scopeKey?.trim().orEmpty()
        if (key.isEmpty()) return State()
        val rawMap = prefs.getString(STATE_MAP_KEY, null)
        if (rawMap.isNullOrBlank()) return State()
        val mapObj = runCatching { JSONObject(rawMap) }.getOrNull() ?: return State()
        val entryObj = mapObj.optJSONObject(key) ?: return State()
        return parseStateJson(entryObj.toString())
    }

    fun saveState(prefs: SharedPreferences, state: State, scopeKey: String? = null) {
        val key = scopeKey?.trim().orEmpty()
        if (key.isEmpty()) return
        val mapObj = runCatching {
            val raw = prefs.getString(STATE_MAP_KEY, null)
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        }.getOrDefault(JSONObject())

        val stateObj = JSONObject(serializeStateJson(state))
            .put("updatedAtMs", System.currentTimeMillis())
        mapObj.put(key, stateObj)

        // 古いスコープが増えすぎないよう直近 MAX_SCOPED_STATES 件に抑える
        if (mapObj.length() > MAX_SCOPED_STATES) {
            val entries = mutableListOf<Pair<String, Long>>()
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val ts = mapObj.optJSONObject(k)?.optLong("updatedAtMs", 0L) ?: 0L
                entries.add(k to ts)
            }
            entries.sortByDescending { it.second }
            entries.drop(MAX_SCOPED_STATES).forEach { (oldKey, _) ->
                mapObj.remove(oldKey)
            }
        }

        prefs.edit()
            .putString(STATE_MAP_KEY, mapObj.toString())
            .remove(LEGACY_GLOBAL_STATE_KEY)
            .apply()
    }

    fun parseConfigJson(raw: String?): Config {
        if (raw.isNullOrBlank()) return defaultConfig()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return defaultConfig()
        val def = defaultConfig()
        val parsedLv1 = obj.optString("rushDirectiveLv1", "").trim().ifEmpty { def.rushDirectiveLv1 }
        val parsedLv2 = obj.optString("rushDirectiveLv2", "").trim().ifEmpty { def.rushDirectiveLv2 }
        val parsedLv3 = obj.optString("rushDirectiveLv3", "").trim().ifEmpty { def.rushDirectiveLv3 }
        val parsedPresets = mutableListOf<SRushPreset>()
        val presetsArr = obj.optJSONArray("sRushPresets")
        if (presetsArr != null) {
            for (i in 0 until presetsArr.length()) {
                val pObj = presetsArr.optJSONObject(i) ?: continue
                val pid = pObj.optString("id", "").trim()
                val pname = pObj.optString("name", "").trim()
                val plv1 = pObj.optString("lv1Directive", "").trim()
                val plv2 = pObj.optString("lv2Directive", "").trim()
                val plv3 = pObj.optString("lv3Directive", "").trim()
                if (pid.isNotEmpty() && pname.isNotEmpty() && plv1.isNotEmpty() && plv2.isNotEmpty() && plv3.isNotEmpty()) {
                    parsedPresets.add(
                        SRushPreset(
                            id = pid,
                            name = pname,
                            enabled = pObj.optBoolean("enabled", true),
                            lv1Directive = plv1,
                            lv2Directive = plv2,
                            lv3Directive = plv3
                        )
                    )
                }
            }
        }
        val finalPresets = if (parsedPresets.isNotEmpty()) {
            parsedPresets
        } else {
            defaultSRushPresets(parsedLv1, parsedLv2, parsedLv3)
        }
        return Config(
            enabled = obj.optBoolean("enabled", def.enabled),
            hitRatePercent = obj.optInt("hitRatePercent", def.hitRatePercent).coerceIn(1, 100),
            rushContinueRatePercent = obj.optInt("rushContinueRatePercent", def.rushContinueRatePercent).coerceIn(1, 100),
            ceilingMissCount = obj.optInt("ceilingMissCount", def.ceilingMissCount).coerceIn(0, 99),
            rushDurationTurns = obj.optInt("rushDurationTurns", def.rushDurationTurns).coerceIn(1, 20),
            rushDurationTurnsLv2 = obj.optInt("rushDurationTurnsLv2", def.rushDurationTurnsLv2).coerceIn(1, 20),
            superHitRatePercent = obj.optInt("superHitRatePercent", def.superHitRatePercent).coerceIn(0, 100),
            missBoostPercent = obj.optInt("missBoostPercent", def.missBoostPercent).coerceIn(0, 100),
            aHitRatePercent = obj.optInt("aHitRatePercent", def.aHitRatePercent).coerceIn(1, 100),
            aRushContinueRatePercent = obj.optInt("aRushContinueRatePercent", def.aRushContinueRatePercent).coerceIn(1, 100),
            aCeilingMissCount = obj.optInt("aCeilingMissCount", def.aCeilingMissCount).coerceIn(0, 99),
            yHitRatePercent = obj.optInt("yHitRatePercent", def.yHitRatePercent).coerceIn(1, 100),
            yRushContinueRatePercent = obj.optInt("yRushContinueRatePercent", def.yRushContinueRatePercent).coerceIn(1, 100),
            yCeilingMissCount = obj.optInt("yCeilingMissCount", def.yCeilingMissCount).coerceIn(0, 99),
            choiceCSuggestRule = obj.optString("choiceCSuggestRule", "").trim().ifEmpty { def.choiceCSuggestRule },
            affectionateDirective = obj.optString("affectionateDirective", "").trim().ifEmpty { def.affectionateDirective },
            aMissDirective = obj.optString("aMissDirective", "").trim().ifEmpty { def.aMissDirective },
            aRushDirectiveLv1 = obj.optString("aRushDirectiveLv1", "").trim().ifEmpty { def.aRushDirectiveLv1 },
            aRushDirectiveLv2 = obj.optString("aRushDirectiveLv2", "").trim().ifEmpty { def.aRushDirectiveLv2 },
            aRushDirectiveLv3 = obj.optString("aRushDirectiveLv3", "").trim().ifEmpty { def.aRushDirectiveLv3 },
            missDirective = obj.optString("missDirective", "").trim().ifEmpty { def.missDirective },
            rushDirectiveLv1 = obj.optString("rushDirectiveLv1", "").trim().ifEmpty { def.rushDirectiveLv1 },
            rushDirectiveLv2 = obj.optString("rushDirectiveLv2", "").trim().ifEmpty { def.rushDirectiveLv2 },
            rushDirectiveLv3 = obj.optString("rushDirectiveLv3", "").trim().ifEmpty { def.rushDirectiveLv3 },
            yMissDirective = obj.optString("yMissDirective", "").trim().ifEmpty { def.yMissDirective },
            yRushDirectiveLv1 = obj.optString("yRushDirectiveLv1", "").trim().ifEmpty { def.yRushDirectiveLv1 },
            yRushDirectiveLv2 = obj.optString("yRushDirectiveLv2", "").trim().ifEmpty { def.yRushDirectiveLv2 },
            yRushDirectiveLv3 = obj.optString("yRushDirectiveLv3", "").trim().ifEmpty { def.yRushDirectiveLv3 },
            actionTeaserMode = obj.optBoolean("actionTeaserMode", def.actionTeaserMode),
            actionTeaserSuggestRule = obj.optString("actionTeaserSuggestRule", "").trim().ifEmpty { def.actionTeaserSuggestRule },
            actionTeaserAMissAddon = obj.optString("actionTeaserAMissAddon", "").trim().ifEmpty { def.actionTeaserAMissAddon },
            actionTeaserMissAddon = obj.optString("actionTeaserMissAddon", "").trim().ifEmpty { def.actionTeaserMissAddon },
            actionTeaserYMissAddon = obj.optString("actionTeaserYMissAddon", "").trim().ifEmpty { def.actionTeaserYMissAddon },
            preSadisticNoMazoRule = obj.optString("preSadisticNoMazoRule", "").trim().ifEmpty { def.preSadisticNoMazoRule },
            postLv3SuggestRule = obj.optString("postLv3SuggestRule", "").trim().ifEmpty { def.postLv3SuggestRule },
            postLv3AftercareDirective = obj.optString("postLv3AftercareDirective", "").trim().ifEmpty { def.postLv3AftercareDirective },
            sRushPresets = finalPresets,
            cooldownAfterRushEnded = obj.optBoolean("cooldownAfterRushEnded", def.cooldownAfterRushEnded),
            dynamicTargetCharsEnabled = obj.optBoolean("dynamicTargetCharsEnabled", def.dynamicTargetCharsEnabled),
            normalTargetChars = obj.optInt("normalTargetChars", def.normalTargetChars).coerceIn(0, 6000),
            missTargetChars = obj.optInt("missTargetChars", def.missTargetChars).coerceIn(0, 6000),
            hitTargetChars = obj.optInt("hitTargetChars", def.hitTargetChars).coerceIn(0, 6000)
        )
    }

    fun serializeConfigJson(config: Config): String = JSONObject().apply {
        put("enabled", config.enabled)
        put("hitRatePercent", config.hitRatePercent)
        put("rushContinueRatePercent", config.rushContinueRatePercent)
        put("ceilingMissCount", config.ceilingMissCount)
        put("rushDurationTurns", config.rushDurationTurns)
        put("rushDurationTurnsLv2", config.rushDurationTurnsLv2)
        put("superHitRatePercent", config.superHitRatePercent)
        put("missBoostPercent", config.missBoostPercent)
        put("aHitRatePercent", config.aHitRatePercent)
        put("aRushContinueRatePercent", config.aRushContinueRatePercent)
        put("aCeilingMissCount", config.aCeilingMissCount)
        put("yHitRatePercent", config.yHitRatePercent)
        put("yRushContinueRatePercent", config.yRushContinueRatePercent)
        put("yCeilingMissCount", config.yCeilingMissCount)
        put("choiceCSuggestRule", config.choiceCSuggestRule)
        put("affectionateDirective", config.affectionateDirective)
        put("aMissDirective", config.aMissDirective)
        put("aRushDirectiveLv1", config.aRushDirectiveLv1)
        put("aRushDirectiveLv2", config.aRushDirectiveLv2)
        put("aRushDirectiveLv3", config.aRushDirectiveLv3)
        put("missDirective", config.missDirective)
        put("rushDirectiveLv1", config.rushDirectiveLv1)
        put("rushDirectiveLv2", config.rushDirectiveLv2)
        put("rushDirectiveLv3", config.rushDirectiveLv3)
        put("yMissDirective", config.yMissDirective)
        put("yRushDirectiveLv1", config.yRushDirectiveLv1)
        put("yRushDirectiveLv2", config.yRushDirectiveLv2)
        put("yRushDirectiveLv3", config.yRushDirectiveLv3)
        put("actionTeaserMode", config.actionTeaserMode)
        put("actionTeaserSuggestRule", config.actionTeaserSuggestRule)
        put("actionTeaserAMissAddon", config.actionTeaserAMissAddon)
        put("actionTeaserMissAddon", config.actionTeaserMissAddon)
        put("actionTeaserYMissAddon", config.actionTeaserYMissAddon)
        put("preSadisticNoMazoRule", config.preSadisticNoMazoRule)
        put("postLv3SuggestRule", config.postLv3SuggestRule)
        put("postLv3AftercareDirective", config.postLv3AftercareDirective)
        put("sRushPresets", JSONArray().apply {
            for (preset in config.sRushPresets) {
                put(JSONObject().apply {
                    put("id", preset.id)
                    put("name", preset.name)
                    put("enabled", preset.enabled)
                    put("lv1Directive", preset.lv1Directive)
                    put("lv2Directive", preset.lv2Directive)
                    put("lv3Directive", preset.lv3Directive)
                })
            }
        })
        put("cooldownAfterRushEnded", config.cooldownAfterRushEnded)
        put("dynamicTargetCharsEnabled", config.dynamicTargetCharsEnabled)
        put("normalTargetChars", config.normalTargetChars)
        put("missTargetChars", config.missTargetChars)
        put("hitTargetChars", config.hitTargetChars)
    }.toString()

    /**
     * パチンコモード時の状態別目標文字数を返す（OFF時は null を返し通常の文字数設定へフォールバック）。
     * - 初回送信・通常入力・選択肢A（非RUSH）: normalTargetChars（既定 1000）
     * - 選択肢B/C 抽選ハズレ: missTargetChars（既定 500）
     * - 選択肢B/C 当たり・RUSH継続中・ピロートーク: hitTargetChars（既定 2000）
     */
    fun resolveTargetCharsForState(
        config: Config,
        isLotteryAttempt: Boolean,
        isHitOrRush: Boolean
    ): Int? {
        if (!config.enabled || !config.dynamicTargetCharsEnabled) return null
        return when {
            isHitOrRush -> config.hitTargetChars.coerceIn(0, 6000)
            isLotteryAttempt -> config.missTargetChars.coerceIn(0, 6000)
            else -> config.normalTargetChars.coerceIn(0, 6000)
        }
    }

    fun parseStateJson(raw: String?): State {
        if (raw.isNullOrBlank()) return State()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return State()
        val routeName = obj.optString("activeRushRoute", Route.SADISTIC.name)
        val route = runCatching { Route.valueOf(routeName) }.getOrDefault(Route.SADISTIC)
        return State(
            missStreak = obj.optInt("missStreak", 0).coerceAtLeast(0),
            yMissStreak = obj.optInt("yMissStreak", 0).coerceAtLeast(0),
            aMissStreak = obj.optInt("aMissStreak", 0).coerceAtLeast(0),
            rushRemainingTurns = obj.optInt("rushRemainingTurns", 0).coerceAtLeast(0),
            rushLevel = obj.optInt("rushLevel", 0).coerceIn(0, 3),
            activeRushRoute = route,
            totalSpins = obj.optInt("totalSpins", 0).coerceAtLeast(0),
            totalHits = obj.optInt("totalHits", 0).coerceAtLeast(0),
            hasCompletedLv3Climax = obj.optBoolean("hasCompletedLv3Climax", false),
            hasEnteredPillowTalk = obj.optBoolean("hasEnteredPillowTalk", false),
            activePresetId = obj.optString("activePresetId", "").trim(),
            aCooldownTurns = obj.optInt("aCooldownTurns", 0).coerceAtLeast(0),
            bCooldownTurns = obj.optInt("bCooldownTurns", 0).coerceAtLeast(0),
            cCooldownTurns = obj.optInt("cCooldownTurns", 0).coerceAtLeast(0)
        )
    }

    fun serializeStateJson(state: State): String = JSONObject().apply {
        put("missStreak", state.missStreak)
        put("yMissStreak", state.yMissStreak)
        put("aMissStreak", state.aMissStreak)
        put("rushRemainingTurns", state.rushRemainingTurns)
        put("rushLevel", state.rushLevel)
        put("activeRushRoute", state.activeRushRoute.name)
        put("totalSpins", state.totalSpins)
        put("totalHits", state.totalHits)
        put("hasCompletedLv3Climax", state.hasCompletedLv3Climax)
        put("hasEnteredPillowTalk", state.hasEnteredPillowTalk)
        put("activePresetId", state.activePresetId)
        put("aCooldownTurns", state.aCooldownTurns)
        put("bCooldownTurns", state.bCooldownTurns)
        put("cCooldownTurns", state.cCooldownTurns)
    }.toString()

    /** レベル別のRUSH総ターン数（Lv.1=SRはデフォルト3ターン＝当選後2ターン継続、Lv.2=SSR以上はデフォルト4ターン＝当選後3ターン継続） */
    fun durationTurnsForLevel(config: Config, level: Int): Int = when {
        level >= 2 -> config.rushDurationTurnsLv2.coerceAtLeast(1)
        else -> config.rushDurationTurns.coerceAtLeast(1)
    }

    fun directiveForLevel(
        config: Config,
        level: Int,
        remainingAfterThisTurn: Int,
        route: Route = Route.SADISTIC,
        activePresetId: String = ""
    ): String {
        val clamped = level.coerceIn(1, 3)
        val base = when (route) {
            Route.SADISTIC -> {
                val preset = findPresetById(config, activePresetId)
                if (preset != null) {
                    when (clamped) {
                        1 -> preset.lv1Directive
                        2 -> preset.lv2Directive
                        else -> preset.lv3Directive
                    }
                } else {
                    when (clamped) {
                        1 -> config.rushDirectiveLv1
                        2 -> config.rushDirectiveLv2
                        else -> config.rushDirectiveLv3
                    }
                }
            }
            Route.AFFECTIONATE -> when (clamped) {
                1 -> config.aRushDirectiveLv1
                2 -> config.aRushDirectiveLv2
                else -> config.aRushDirectiveLv3
            }
            Route.POSSESSIVE -> when (clamped) {
                1 -> config.yRushDirectiveLv1
                2 -> config.yRushDirectiveLv2
                else -> config.yRushDirectiveLv3
            }
        }
        val rushName = when (route) {
            Route.AFFECTIONATE -> "甘々RUSH"
            Route.POSSESSIVE -> "独占欲RUSH"
            Route.SADISTIC -> "S-RUSH"
        }
        val antiEndingRule = if (clamped < 3) {
            "\n■【物語の継続ルール（厳守・途中終了禁止）】\n" +
                "- 現在は $rushName Lv.$clamped の途中であり、この後にさらなる本番（次のレベル）が控えている。\n" +
                "- キャラが満足して勝手にその場を切り上げる・「帰る」「車を出して」「もう眠い」「今日はおしまい」「お開きにしよう」など、立ち去ったり物語・プレイを完結させる描写は絶対に書かないこと。\n" +
                "- 返信の末尾は必ずその場に留まったまま、余韻や次の展開への期待・焦らし（「まだ終わらないよ」「次はもっとすごいことしてあげる」等の引き）を残して終えること。"
        } else {
            ""
        }
        val routeToneGuard = when {
            route == Route.AFFECTIONATE -> "\n$AFFECTIONATE_PURE_LOVE_GUARD"
            route == Route.SADISTIC && clamped >= 2 -> {
                "\n■【絶対厳守・呼称ルール（S-RUSH Lv.$clamped 呼び捨て固定）】\n" +
                    "- Lv.2以上に昇格したため、Lv.1までのような「マゾくん」「マゾ君」「マゾちゃん」「マゾさん」といった可愛らしい・丁寧な呼び方は一切禁止。\n" +
                    "- ユーザーのことは必ず敬称なしの呼び捨てで「マゾ」と呼ぶこと（例：「ほら、マゾ」「分かってるの、マゾ？」）。"
            }
            else -> ""
        }
        return "$base$routeToneGuard$antiEndingRule\n（現在の状態: $rushName Lv.$clamped / このターン後に残り${remainingAfterThisTurn.coerceAtLeast(0)}ターン）"
    }

    /** 既存テスト互換のオーバーロード（デフォルトは選択肢C＝SADISTIC） */
    fun evaluateRoll(
        config: Config,
        state: State,
        rollPercent: Int,
        superRollPercent: Int,
        route: Route = Route.SADISTIC,
        presetRollIndex: Int? = null
    ): Pair<State, RollResult> {
        val roll = rollPercent.coerceIn(0, 99)
        val superRoll = superRollPercent.coerceIn(0, 99)
        val hitRate = when (route) {
            Route.AFFECTIONATE -> config.aHitRatePercent
            Route.POSSESSIVE -> config.yHitRatePercent
            Route.SADISTIC -> config.hitRatePercent
        }
        val continueRate = when (route) {
            Route.AFFECTIONATE -> config.aRushContinueRatePercent
            Route.POSSESSIVE -> config.yRushContinueRatePercent
            Route.SADISTIC -> config.rushContinueRatePercent
        }
        val ceilingCount = when (route) {
            Route.AFFECTIONATE -> config.aCeilingMissCount
            Route.POSSESSIVE -> config.yCeilingMissCount
            Route.SADISTIC -> config.ceilingMissCount
        }
        val missDir = effectiveMissDirective(config, route)
        val rushTitle = when (route) {
            Route.AFFECTIONATE -> "甘々RUSH"
            Route.POSSESSIVE -> "独占欲RUSH"
            Route.SADISTIC -> "S-RUSH"
        }
        val directiveLabel = when (route) {
            Route.AFFECTIONATE -> "甘々ラブラブ指示書"
            Route.POSSESSIVE -> "独占欲・束縛指示書"
            Route.SADISTIC -> "サディスティック指示書"
        }

        if (state.isInRouteRush(route)) {
            val hit = roll < continueRate
            return if (hit) {
                val upgraded = state.rushLevel < 3
                val nextLevel = (state.rushLevel + 1).coerceAtMost(3)
                val chosenPreset = resolvePresetForHit(config, state, route, presetRollIndex)
                val presetId = chosenPreset?.id ?: ""
                val presetTag = chosenPreset?.let { "【${it.name}】" } ?: ""
                val completesSadisticArc = (route == Route.SADISTIC && nextLevel >= 3)
                val totalTurns = durationTurnsForLevel(config, nextLevel)
                val remainingAfterThis = if (completesSadisticArc) 0 else (totalTurns - 1).coerceAtLeast(0)
                val nextState = state.withRouteMiss(route, 0).copy(
                    rushRemainingTurns = remainingAfterThis,
                    rushLevel = if (completesSadisticArc) 0 else nextLevel,
                    activeRushRoute = route,
                    totalSpins = state.totalSpins + 1,
                    totalHits = state.totalHits + 1,
                    hasCompletedLv3Climax = state.hasCompletedLv3Climax || completesSadisticArc,
                    activePresetId = if (completesSadisticArc) "" else presetId
                )
                val rarity = rarityForLevel(nextLevel)
                val outcome = if (upgraded) Outcome.RUSH_UPGRADE else Outcome.RUSH_EXTEND
                val headline = when {
                    completesSadisticArc -> "👑 虹確定!! UR$presetTag 完結!! 👑"
                    nextLevel >= 3 && upgraded && route == Route.AFFECTIONATE -> "💞 虹確定!! UR 極上ラブラブ・甘々RUSH Lv.3!! 💞"
                    nextLevel >= 3 && upgraded -> "🌹 虹確定!! UR 完全執着・逃がさない!! 🌹"
                    upgraded -> "★ 昇格大当たり!! $rarity $rushTitle$presetTag Lv.$nextLevel ★"
                    else -> "🌈 超継続!! UR $rushTitle$presetTag Lv.3 延長!! 🌈"
                }
                val subline = if (completesSadisticArc) {
                    "$directiveLabel$presetTag Lv.3 採用｜このターンで完結 → 次からピロートークへ"
                } else {
                    "$directiveLabel$presetTag Lv.$nextLevel 採用｜当選後${remainingAfterThis}ターン継続（全${totalTurns}ターン）"
                }
                val flavor = flavorForHit(route, nextLevel, isContinue = true)
                nextState to RollResult(
                    route = route,
                    outcome = outcome,
                    isHit = true,
                    isCeiling = false,
                    newLevel = nextLevel,
                    remainingTurns = if (completesSadisticArc) 1 else totalTurns,
                    missStreak = 0,
                    ceilingMissCount = ceilingCount,
                    rarityLabel = rarity,
                    headline = headline,
                    subline = subline,
                    flavorLine = flavor,
                    directiveForThisTurn = directiveForLevel(config, nextLevel, remainingAfterThis, route, presetId)
                )
            } else {
                val nextMiss = 1
                val nextACooldown = if (route == Route.AFFECTIONATE && config.cooldownAfterRushEnded) 1 else (state.aCooldownTurns - 1).coerceAtLeast(0)
                val nextBCooldown = if (route == Route.POSSESSIVE && config.cooldownAfterRushEnded) 1 else (state.bCooldownTurns - 1).coerceAtLeast(0)
                val nextCCooldown = if (route == Route.SADISTIC && config.cooldownAfterRushEnded) 1 else (state.cCooldownTurns - 1).coerceAtLeast(0)
                val nextState = state.withRouteMiss(route, nextMiss).copy(
                    rushRemainingTurns = 0,
                    rushLevel = 0,
                    totalSpins = state.totalSpins + 1,
                    activePresetId = "",
                    aCooldownTurns = nextACooldown,
                    bCooldownTurns = nextBCooldown,
                    cCooldownTurns = nextCCooldown
                )
                val ceilHint = ceilingHintText(ceilingCount, nextMiss)
                val nextEffRate = effectiveHitRatePercent(config, nextState, route)
                val boostHint = if (config.missBoostPercent > 0) "｜次回${nextEffRate}%" else ""
                nextState to RollResult(
                    route = route,
                    outcome = Outcome.RUSH_ENDED,
                    isHit = false,
                    isCeiling = false,
                    newLevel = 0,
                    remainingTurns = 0,
                    missStreak = nextMiss,
                    ceilingMissCount = ceilingCount,
                    rarityLabel = "R",
                    headline = "✧ $rushTitle 終了 → 通常モードへ ✧",
                    subline = "通常モード復帰$boostHint$ceilHint",
                    flavorLine = when (route) {
                        Route.AFFECTIONATE -> "「ふぅ…甘々タイムは一旦おしまい♡ またAでラブラブを狙ってね」"
                        Route.POSSESSIVE -> "「ふぅ…独占タイムはおしまい。またBでヤキモチをくすぐってみてね」"
                        Route.SADISTIC -> "「ふぅ…意地悪タイムはおしまい。また次のおねだりで狙ってね」"
                    },
                    directiveForThisTurn = missDir
                )
            }
        }

        // 通常時（または別属性RUSHからの切り替え挑戦）
        val currentMiss = state.missStreakFor(route)
        val isCeiling = ceilingCount > 0 && currentMiss >= ceilingCount - 1
        val effectiveHitRate = effectiveHitRatePercent(config, state, route)
        val hit = isCeiling || roll < effectiveHitRate

        return if (hit) {
            val isSuper = !isCeiling && superRoll < config.superHitRatePercent
            val nextLevel = if (isCeiling || isSuper) 2 else 1
            val chosenPreset = resolvePresetForHit(config, state, route, presetRollIndex)
            val presetId = chosenPreset?.id ?: ""
            val presetTag = chosenPreset?.let { "【${it.name}】" } ?: ""
            val totalTurns = durationTurnsForLevel(config, nextLevel)
            val remainingAfterThis = (totalTurns - 1).coerceAtLeast(0)
            val nextState = state.withRouteMiss(route, 0).copy(
                rushRemainingTurns = remainingAfterThis,
                rushLevel = nextLevel,
                activeRushRoute = route,
                totalSpins = state.totalSpins + 1,
                totalHits = state.totalHits + 1,
                activePresetId = presetId,
                aCooldownTurns = (state.aCooldownTurns - 1).coerceAtLeast(0),
                bCooldownTurns = (state.bCooldownTurns - 1).coerceAtLeast(0),
                cCooldownTurns = (state.cCooldownTurns - 1).coerceAtLeast(0)
            )
            val rarity = rarityForLevel(nextLevel)
            val outcome = when {
                isCeiling -> Outcome.HIT_CEILING
                isSuper -> Outcome.HIT_SUPER
                else -> Outcome.HIT_NORMAL
            }
            val headline = when (outcome) {
                Outcome.HIT_CEILING -> "⚡ 天井確定!! $rarity $rushTitle$presetTag Lv.$nextLevel 突入!! ⚡"
                Outcome.HIT_SUPER -> "★ 超激アツ!! $rarity $rushTitle$presetTag Lv.$nextLevel 突入!! ★"
                else -> "★ 大当たり!! $rarity $rushTitle$presetTag Lv.1 突入!! ★"
            }
            val subline = "$directiveLabel$presetTag Lv.$nextLevel 採用｜当選後${remainingAfterThis}ターン継続（全${totalTurns}ターン）"
            val flavor = flavorForHit(route, nextLevel, isContinue = false)
            nextState to RollResult(
                route = route,
                outcome = outcome,
                isHit = true,
                isCeiling = isCeiling,
                newLevel = nextLevel,
                remainingTurns = totalTurns,
                missStreak = 0,
                ceilingMissCount = ceilingCount,
                rarityLabel = rarity,
                headline = headline,
                subline = subline,
                flavorLine = flavor,
                directiveForThisTurn = directiveForLevel(config, nextLevel, remainingAfterThis, route, presetId)
            )
        } else {
            val nextMiss = currentMiss + 1
            val nextState = state.withRouteMiss(route, nextMiss).copy(
                rushRemainingTurns = 0,
                rushLevel = 0,
                totalSpins = state.totalSpins + 1,
                aCooldownTurns = (state.aCooldownTurns - 1).coerceAtLeast(0),
                bCooldownTurns = (state.bCooldownTurns - 1).coerceAtLeast(0),
                cCooldownTurns = (state.cCooldownTurns - 1).coerceAtLeast(0)
            )
            val ceilHint = ceilingHintText(ceilingCount, nextMiss)
            val nextEffRate = effectiveHitRatePercent(config, nextState, route)
            val boostHint = if (config.missBoostPercent > 0) "｜次回${nextEffRate}% (+${config.missBoostPercent}%UP)" else ""
            val slotLabel = when (route) {
                Route.AFFECTIONATE -> "A"
                Route.POSSESSIVE -> "B"
                Route.SADISTIC -> "C"
            }
            val switchLabel = when (route) {
                Route.AFFECTIONATE -> "甘々スイッチ"
                Route.POSSESSIVE -> "独占欲スイッチ"
                Route.SADISTIC -> "Sスイッチ"
            }
            val missHeadline = if (route == Route.AFFECTIONATE) {
                "✧ 甘々アピール不発（スルー・通常継続）✧"
            } else {
                "✧ 通常継続（親愛モード）✧"
            }
            nextState to RollResult(
                route = route,
                outcome = Outcome.MISS,
                isHit = false,
                isCeiling = false,
                newLevel = 0,
                remainingTurns = 0,
                missStreak = nextMiss,
                ceilingMissCount = ceilingCount,
                rarityLabel = "R",
                headline = missHeadline,
                subline = "通常続行$boostHint$ceilHint",
                flavorLine = if (config.missBoostPercent > 0) {
                    "「不発！ でも次の$slotLabel は当選率${nextEffRate}%にUPしてるよ！」"
                } else {
                    "「今回は不発！ 次の$slotLabel でまた$switchLabel を狙おう」"
                },
                directiveForThisTurn = missDir
            )
        }
    }

    /** 選択肢C（ドS枠）タップ時に抽選を実行し、状態を永続化して結果を返す。 */
    fun rollOnChoiceC(prefs: SharedPreferences, rng: Random = Random.Default, scopeKey: String? = null): RollResult =
        rollForRoute(prefs, Route.SADISTIC, rng, scopeKey)

    /** 選択肢A（甘々・ラブラブ枠）タップ時に抽選を実行し、状態を永続化して結果を返す。 */
    fun rollOnChoiceA(prefs: SharedPreferences, rng: Random = Random.Default, scopeKey: String? = null): RollResult =
        rollForRoute(prefs, Route.AFFECTIONATE, rng, scopeKey)

    /** 選択肢B（独占欲枠）タップ時に抽選を実行し、状態を永続化して結果を返す。 */
    fun rollOnChoiceB(prefs: SharedPreferences, rng: Random = Random.Default, scopeKey: String? = null): RollResult =
        rollForRoute(prefs, Route.POSSESSIVE, rng, scopeKey)

    fun rollForRoute(
        prefs: SharedPreferences,
        route: Route,
        rng: Random = Random.Default,
        scopeKey: String? = null
    ): RollResult {
        val config = loadConfig(prefs)
        val state = loadState(prefs, scopeKey)
        val enabledCount = config.sRushPresets.count { it.enabled }.coerceAtLeast(config.sRushPresets.size).coerceAtLeast(1)
        val (nextState, result) = evaluateRoll(config, state, rng.nextInt(100), rng.nextInt(100), route, rng.nextInt(enabledCount))
        saveState(prefs, nextState, scopeKey)
        return result
    }

    /**
     * 選択肢A（溺愛・甘やかし安定枠）タップ時の指示書。
     * RUSH中なら現在のRUSHを1ターン消費して継続し、通常時なら溺愛・甘やかし指示書を返す。
     */
    fun resolveChoiceADirective(prefs: SharedPreferences, scopeKey: String? = null): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs, scopeKey)
        return if (state.isInRush) {
            consumeOngoingRushDirective(prefs, scopeKey)
        } else {
            tickCooldownsIfNeeded(prefs, state, scopeKey)
            config.affectionateDirective
        }
    }

    /**
     * 通常送信（手入力等）時に RUSH 継続中であれば1ターン消費して現在のRUSH指示書を返す。
     * RUSH 外なら空文字を返す（トークン消費ゼロ）。
     */
    fun consumeOngoingRushDirective(prefs: SharedPreferences, scopeKey: String? = null): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs, scopeKey)
        if (!state.isInRush) {
            tickCooldownsIfNeeded(prefs, state, scopeKey)
            return ""
        }
        val remainingAfterThis = (state.rushRemainingTurns - 1).coerceAtLeast(0)
        val nextState = state.copy(
            rushRemainingTurns = remainingAfterThis,
            rushLevel = if (remainingAfterThis > 0) state.rushLevel else 0,
            activePresetId = if (remainingAfterThis > 0) state.activePresetId else ""
        )
        saveState(prefs, nextState, scopeKey)
        return directiveForLevel(config, state.rushLevel, remainingAfterThis, state.activeRushRoute, state.activePresetId)
    }


    fun isRouteOnCooldown(prefs: SharedPreferences, route: Route, scopeKey: String? = null): Boolean {
        val config = loadConfig(prefs)
        if (!config.enabled || !config.cooldownAfterRushEnded) return false
        return loadState(prefs, scopeKey).cooldownFor(route) > 0
    }

    private fun tickCooldownsIfNeeded(prefs: SharedPreferences, state: State, scopeKey: String?) {
        if (state.aCooldownTurns <= 0 && state.bCooldownTurns <= 0 && state.cCooldownTurns <= 0) return
        saveState(
            prefs,
            state.copy(
                aCooldownTurns = (state.aCooldownTurns - 1).coerceAtLeast(0),
                bCooldownTurns = (state.bCooldownTurns - 1).coerceAtLeast(0),
                cCooldownTurns = (state.cCooldownTurns - 1).coerceAtLeast(0)
            ),
            scopeKey
        )
    }

    /** サジェストAボタン（甘々・ラブラブ抽選枠）の先頭に付けるバッジ文言 */
    fun choiceABadgePrefix(prefs: SharedPreferences, scopeKey: String? = null): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs, scopeKey)
        if (config.cooldownAfterRushEnded && state.aCooldownTurns > 0) {
            return "⏳ クールダウン中（RUSH終了直後のためあと${state.aCooldownTurns}ターン待機）\n"
        }
        return if (state.isInRouteRush(Route.AFFECTIONATE)) {
            "💖 甘々RUSH Lv.${state.rushLevel} 継続＆昇格（残${state.rushRemainingTurns}G / ${config.aRushContinueRatePercent}%）\n"
        } else {
            val rem = state.remainingToCeiling(config.aCeilingMissCount, Route.AFFECTIONATE)
            val eff = effectiveHitRatePercent(config, state, Route.AFFECTIONATE)
            val upTag = if (state.aMissStreak > 0 && config.missBoostPercent > 0) " UP!" else ""
            when {
                rem == 1 -> "⚡ 天井確定!! 甘々CHANCE（100%大当たり）\n"
                eff >= 100 -> "⚡ 超確定!! 甘々CHANCE（100%大当たり）\n"
                rem > 1 -> "💖 甘々CHANCE（${eff}%${upTag}・天井まであと${rem}回）\n"
                else -> "💖 甘々CHANCE（${eff}%${upTag}）\n"
            }
        }
    }

    /** ハズレ回数に応じた次回当選確率（基本確率 + 連続ハズレ回数 × missBoostPercent、最大100%） */
    fun effectiveHitRatePercent(config: Config, state: State, route: Route): Int {
        val base = when (route) {
            Route.AFFECTIONATE -> config.aHitRatePercent
            Route.POSSESSIVE -> config.yHitRatePercent
            Route.SADISTIC -> config.hitRatePercent
        }
        val misses = state.missStreakFor(route)
        return (base + misses * config.missBoostPercent).coerceIn(1, 100)
    }

    /** サジェストBボタン（独占欲枠）の先頭に付けるバッジ文言 */
    fun choiceBBadgePrefix(prefs: SharedPreferences, scopeKey: String? = null): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs, scopeKey)
        if (config.cooldownAfterRushEnded && state.bCooldownTurns > 0) {
            return "⏳ クールダウン中（RUSH終了直後のためあと${state.bCooldownTurns}ターン待機）\n"
        }
        return if (state.isInRouteRush(Route.POSSESSIVE)) {
            "🔥 独占欲RUSH Lv.${state.rushLevel} 継続＆昇格（残${state.rushRemainingTurns}G / ${config.yRushContinueRatePercent}%）\n"
        } else {
            val rem = state.remainingToCeiling(config.yCeilingMissCount, Route.POSSESSIVE)
            val eff = effectiveHitRatePercent(config, state, Route.POSSESSIVE)
            val upTag = if (state.yMissStreak > 0 && config.missBoostPercent > 0) " UP!" else ""
            when {
                rem == 1 -> "⚡ 天井確定!! 独占欲CHANCE（100%大当たり）\n"
                eff >= 100 -> "⚡ 超確定!! 独占欲CHANCE（100%大当たり）\n"
                rem > 1 -> "🔥 独占欲CHANCE（${eff}%${upTag}・天井まであと${rem}回）\n"
                else -> "🔥 独占欲CHANCE（${eff}%${upTag}）\n"
            }
        }
    }

    /** サジェストCボタン（ドS枠）の先頭に付けるバッジ文言 */
    fun choiceCBadgePrefix(prefs: SharedPreferences, scopeKey: String? = null): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs, scopeKey)
        if (state.hasCompletedLv3Climax) {
            return "🌙 ピロートーク（振り返り・抽選なし）\n"
        }
        if (config.cooldownAfterRushEnded && state.cCooldownTurns > 0) {
            return "⏳ クールダウン中（RUSH終了直後のためあと${state.cCooldownTurns}ターン待機）\n"
        }
        return if (state.isInRouteRush(Route.SADISTIC)) {
            val pName = findPresetById(config, state.activePresetId)?.let { "【${it.name}】" } ?: ""
            "👑 S-RUSH$pName Lv.${state.rushLevel} 継続＆昇格（残${state.rushRemainingTurns}G / ${config.rushContinueRatePercent}%）\n"
        } else {
            val rem = state.remainingToCeiling(config.ceilingMissCount, Route.SADISTIC)
            val eff = effectiveHitRatePercent(config, state, Route.SADISTIC)
            val upTag = if (state.missStreak > 0 && config.missBoostPercent > 0) " UP!" else ""
            when {
                rem == 1 -> "⚡ 天井確定!! S-CHANCE（100%大当たり）\n"
                eff >= 100 -> "⚡ 超確定!! S-CHANCE（100%大当たり）\n"
                rem > 1 -> "🎰 S-CHANCE（${eff}%${upTag}・天井まであと${rem}回）\n"
                else -> "🎰 S-CHANCE（${eff}%${upTag}）\n"
            }
        }
    }

    /** 選択肢Cから実際にピロートークを送信したタイミングで呼ぶ */
    fun markPillowTalkEntered(prefs: SharedPreferences, scopeKey: String? = null) {
        val state = loadState(prefs, scopeKey)
        if (!state.hasEnteredPillowTalk) {
            saveState(prefs, state.copy(hasEnteredPillowTalk = true), scopeKey)
        }
    }

    /** 画面上部のパチンコRUSHバッジ向けステータス文字列 */
    fun rushBadgeText(prefs: SharedPreferences, scopeKey: String? = null): String? {
        val config = loadConfig(prefs)
        if (!config.enabled) return null
        val state = loadState(prefs, scopeKey)
        if (!state.isInRush) {
            return when {
                state.hasEnteredPillowTalk -> "🌙 ピロートーク中"
                state.hasCompletedLv3Climax -> "👑 UR クライマックス！（次から🌙ピロートーク）"
                else -> null
            }
        }
        return when (state.activeRushRoute) {
            Route.AFFECTIONATE -> when (state.rushLevel) {
                3 -> "💞 UR 極上甘々RUSH Lv.3（残${state.rushRemainingTurns}G）"
                2 -> "💖 SSR 甘々RUSH Lv.2（残${state.rushRemainingTurns}G）"
                else -> "💕 SR 甘々RUSH Lv.1（残${state.rushRemainingTurns}G）"
            }
            Route.POSSESSIVE -> when (state.rushLevel) {
                3 -> "🌹 UR 完全執着・Lv.3（残${state.rushRemainingTurns}G）"
                2 -> "🔥 SSR 独占欲RUSH Lv.2（残${state.rushRemainingTurns}G）"
                else -> "💗 SR 独占欲RUSH Lv.1（残${state.rushRemainingTurns}G）"
            }
            Route.SADISTIC -> {
                val pName = findPresetById(config, state.activePresetId)?.let { "【${it.name}】" } ?: ""
                when (state.rushLevel) {
                    3 -> "👑 UR$pName Lv.3（残${state.rushRemainingTurns}G）"
                    2 -> "🔥 SSR S-RUSH$pName Lv.2（残${state.rushRemainingTurns}G）"
                    else -> "✨ SR S-RUSH$pName Lv.1（残${state.rushRemainingTurns}G）"
                }
            }
        }
    }

    private fun State.withRouteMiss(route: Route, newMiss: Int): State = when (route) {
        Route.AFFECTIONATE -> copy(aMissStreak = newMiss)
        Route.SADISTIC -> copy(missStreak = newMiss)
        Route.POSSESSIVE -> copy(yMissStreak = newMiss)
    }

    private fun rarityForLevel(level: Int): String = when (level) {
        3 -> "UR"
        2 -> "SSR"
        1 -> "SR"
        else -> "R"
    }

    private fun flavorForHit(route: Route, level: Int, isContinue: Boolean): String = when (route) {
        Route.AFFECTIONATE -> when (level) {
            3 -> "「……もう離さないよ？ ぎゅってしたまま、たっぷり甘えてね♡」"
            2 -> if (isContinue) {
                "「もっと近くに来て……今日はとことん甘やかしてあげる♡」"
            } else {
                "「ふふっ、そんなに甘えられたら……特別にいっぱい許しちゃう♡」"
            }
            else -> "「もう、しょうがないなぁ……ケニーだけだよ？ こっちおいで♡」"
        }
        Route.POSSESSIVE -> when (level) {
            3 -> "「……絶対に逃がさないよ？ ずっと私だけを見ていてね♡」"
            2 -> if (isContinue) {
                "「他のことなんて考えないで…全部、私のものなんだから♡」"
            } else {
                "「そんなに試すんだ…いいよ、もう誰にも渡さないから覚悟して♡」"
            }
            else -> "「もう…よそ見なんて許さないんだからね♡」"
        }
        Route.SADISTIC -> when (level) {
            3 -> "「……もう逃がしてあげないよ？ 覚悟、できてるよね♡」"
            2 -> if (isContinue) {
                "「ふふっ、もっと意地悪してほしいんだ？ いいよ、たっぷり可愛がってあげる」"
            } else {
                "「……ふぅん、そこまでお願いするなら本気でいじめてあげる♡」"
            }
            else -> "「へぇ、意地悪されたいんだ？ いいよ、後悔しても知らないからね♡」"
        }
    }

    private fun ceilingHintText(ceilingMissCount: Int, missStreak: Int): String {
        if (ceilingMissCount <= 0) return ""
        val rem = (ceilingMissCount - missStreak).coerceAtLeast(1)
        return if (rem == 1) "｜次回【天井確定】!!" else "｜天井まであと${rem}回"
    }
}
