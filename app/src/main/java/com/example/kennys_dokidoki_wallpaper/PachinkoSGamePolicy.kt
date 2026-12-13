package com.example.kennys_dokidoki_wallpaper

import android.content.SharedPreferences
import org.json.JSONObject
import kotlin.random.Random

/**
 * パチンコUI装備時の「サジェストC（Sおねだり）抽選＆S-RUSH」ゲームエンジンとDrive同期設定。
 *
 * - 設定本体は SharedPreferences("settings") の CONFIG_SYNC_KEY ("pachinko_s_game_config_v1") に
 *   JSON文字列として保存し、ChatRealtimeCloudSync (chat_config_latest.json) でリアルタイム同期する。
 * - Drive上の JSON を直接編集するだけで、大当たり確率・天井回数・継続率・継続ターン数・
 *   サジェストC指示・当たり/ハズレ指示書をいつでも調整できる。
 */
internal object PachinkoSGamePolicy {

    const val CONFIG_SYNC_KEY = "pachinko_s_game_config_v1"
    private const val STATE_KEY = "pachinko_s_game_state_v1"

    data class Config(
        val enabled: Boolean = true,
        val hitRatePercent: Int = 35,
        val rushContinueRatePercent: Int = 65,
        val ceilingMissCount: Int = 5,
        val rushDurationTurns: Int = 3,
        val superHitRatePercent: Int = 20,
        val choiceCSuggestRule: String = DEFAULT_CHOICE_C_SUGGEST_RULE,
        val missDirective: String = DEFAULT_MISS_DIRECTIVE,
        val rushDirectiveLv1: String = DEFAULT_RUSH_LV1,
        val rushDirectiveLv2: String = DEFAULT_RUSH_LV2,
        val rushDirectiveLv3: String = DEFAULT_RUSH_LV3
    )

    data class State(
        val missStreak: Int = 0,
        val rushRemainingTurns: Int = 0,
        val rushLevel: Int = 0,
        val totalSpins: Int = 0,
        val totalHits: Int = 0
    ) {
        val isInRush: Boolean get() = rushRemainingTurns > 0 && rushLevel > 0

        fun remainingToCeiling(ceilingMissCount: Int): Int {
            if (ceilingMissCount <= 0) return -1
            return (ceilingMissCount - missStreak).coerceAtLeast(1)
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

    const val DEFAULT_CHOICE_C_SUGGEST_RULE =
        "■【パチンコUI特別ルール：選択肢C（Sおねだり枠）】\n" +
            "- 返信候補3つのうち、AとBは自然な通常展開のセリフにしつつ、必ず3番目の選択肢「C」だけは、ユーザー（ケニー）がキャラクターに対して「もう少し意地悪にしてほしい」「強気にからかって／サディスティックに振る舞ってほしい」と可愛くおねだり・お願いするセリフにすること。\n" +
            "- 選択肢Cの文面自体は自然なケニーのセリフのみにし、システム用語や確率表記は書かないこと。"

    const val DEFAULT_MISS_DIRECTIVE =
        "■【今回の性格モード：通常（親愛モード継続・不発）】\n" +
            "- ユーザーは少し意地悪／サディスティックな対応をお願いしているが、今回はSスイッチが入らない。\n" +
            "- サディスティックにはならず、いつもの親愛的な性格のまま「もう、変なこと言わないの」と優しくかわしたり照れたりしながら、通常通りの指示書で返答すること。"

    const val DEFAULT_RUSH_LV1 =
        "■【今回の性格モード：S-RUSH Lv.1（SR・小悪魔からかいモード）】\n" +
            "- ユーザーのおねだりを受けて、キャラクターのSスイッチが入った！\n" +
            "- 普段より強気で小悪魔的に振る舞い、ユーザーの反応を観察しながら意地悪にからかったり、焦らしたり、少し上から目線で翻弄すること。ただしキャラ本来の口調・一人称・愛情の根っこは崩さないこと。"

    const val DEFAULT_RUSH_LV2 =
        "■【今回の性格モード：S-RUSH Lv.2（SSR・強気ドSモード覚醒）】\n" +
            "- キャラクターのサディスティックな一面がさらに覚醒した！\n" +
            "- 会話の主導権を完全に握り、甘やかさずに意地悪な言葉攻めや焦らし・命令口調（キャラらしさを保った範囲）でユーザーをたっぷり翻弄すること。ユーザーの弱点や反応を面白がるように楽しむこと。"

    const val DEFAULT_RUSH_LV3 =
        "■【今回の性格モード：S-RUSH Lv.3（UR・完全ドS支配モード）】\n" +
            "- 最高ランクの完全ドSモードが発動！\n" +
            "- 圧倒的な余裕と優位性をもってユーザーを完全に手のひらの上で転がし、徹底的に意地悪かつ妖艶に責め立てること。逃げ場のない駆け引きと濃いS描写を存分に楽しむこと（キャラ本来の口調は維持）。"

    fun defaultConfig(): Config = Config()

    fun loadConfig(prefs: SharedPreferences): Config =
        parseConfigJson(prefs.getString(CONFIG_SYNC_KEY, null))

    fun saveConfig(prefs: SharedPreferences, config: Config) {
        prefs.edit().putString(CONFIG_SYNC_KEY, serializeConfigJson(config)).apply()
    }

    fun loadState(prefs: SharedPreferences): State =
        parseStateJson(prefs.getString(STATE_KEY, null))

    fun saveState(prefs: SharedPreferences, state: State) {
        prefs.edit().putString(STATE_KEY, serializeStateJson(state)).apply()
    }

    fun parseConfigJson(raw: String?): Config {
        if (raw.isNullOrBlank()) return defaultConfig()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return defaultConfig()
        val def = defaultConfig()
        return Config(
            enabled = obj.optBoolean("enabled", def.enabled),
            hitRatePercent = obj.optInt("hitRatePercent", def.hitRatePercent).coerceIn(1, 100),
            rushContinueRatePercent = obj.optInt("rushContinueRatePercent", def.rushContinueRatePercent).coerceIn(1, 100),
            ceilingMissCount = obj.optInt("ceilingMissCount", def.ceilingMissCount).coerceIn(0, 99),
            rushDurationTurns = obj.optInt("rushDurationTurns", def.rushDurationTurns).coerceIn(1, 20),
            superHitRatePercent = obj.optInt("superHitRatePercent", def.superHitRatePercent).coerceIn(0, 100),
            choiceCSuggestRule = obj.optString("choiceCSuggestRule", "").trim().ifEmpty { def.choiceCSuggestRule },
            missDirective = obj.optString("missDirective", "").trim().ifEmpty { def.missDirective },
            rushDirectiveLv1 = obj.optString("rushDirectiveLv1", "").trim().ifEmpty { def.rushDirectiveLv1 },
            rushDirectiveLv2 = obj.optString("rushDirectiveLv2", "").trim().ifEmpty { def.rushDirectiveLv2 },
            rushDirectiveLv3 = obj.optString("rushDirectiveLv3", "").trim().ifEmpty { def.rushDirectiveLv3 }
        )
    }

    fun serializeConfigJson(config: Config): String = JSONObject().apply {
        put("enabled", config.enabled)
        put("hitRatePercent", config.hitRatePercent)
        put("rushContinueRatePercent", config.rushContinueRatePercent)
        put("ceilingMissCount", config.ceilingMissCount)
        put("rushDurationTurns", config.rushDurationTurns)
        put("superHitRatePercent", config.superHitRatePercent)
        put("choiceCSuggestRule", config.choiceCSuggestRule)
        put("missDirective", config.missDirective)
        put("rushDirectiveLv1", config.rushDirectiveLv1)
        put("rushDirectiveLv2", config.rushDirectiveLv2)
        put("rushDirectiveLv3", config.rushDirectiveLv3)
    }.toString()

    fun parseStateJson(raw: String?): State {
        if (raw.isNullOrBlank()) return State()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return State()
        return State(
            missStreak = obj.optInt("missStreak", 0).coerceAtLeast(0),
            rushRemainingTurns = obj.optInt("rushRemainingTurns", 0).coerceAtLeast(0),
            rushLevel = obj.optInt("rushLevel", 0).coerceIn(0, 3),
            totalSpins = obj.optInt("totalSpins", 0).coerceAtLeast(0),
            totalHits = obj.optInt("totalHits", 0).coerceAtLeast(0)
        )
    }

    fun serializeStateJson(state: State): String = JSONObject().apply {
        put("missStreak", state.missStreak)
        put("rushRemainingTurns", state.rushRemainingTurns)
        put("rushLevel", state.rushLevel)
        put("totalSpins", state.totalSpins)
        put("totalHits", state.totalHits)
    }.toString()

    fun directiveForLevel(config: Config, level: Int, remainingAfterThisTurn: Int): String {
        val base = when (level.coerceIn(1, 3)) {
            1 -> config.rushDirectiveLv1
            2 -> config.rushDirectiveLv2
            else -> config.rushDirectiveLv3
        }
        return "$base\n（現在の状態: S-RUSH Lv.${level.coerceIn(1, 3)} / このターン後に残り${remainingAfterThisTurn.coerceAtLeast(0)}ターン）"
    }

    /**
     * 選択肢Cタップ時の抽選ロジック（純粋関数版・テスト容易）。
     * 返却された newState を保存し、RollResult を演出＆プロンプト注入に使う。
     */
    fun evaluateRoll(
        config: Config,
        state: State,
        rollPercent: Int,
        superRollPercent: Int
    ): Pair<State, RollResult> {
        val roll = rollPercent.coerceIn(0, 99)
        val superRoll = superRollPercent.coerceIn(0, 99)

        if (state.isInRush) {
            val hit = roll < config.rushContinueRatePercent
            return if (hit) {
                val upgraded = state.rushLevel < 3
                val nextLevel = (state.rushLevel + 1).coerceAtMost(3)
                // 今ターン分を1消費し、残りを次ターン以降に引き継ぐ
                val remainingAfterThis = (config.rushDurationTurns - 1).coerceAtLeast(0)
                val nextState = state.copy(
                    missStreak = 0,
                    rushRemainingTurns = remainingAfterThis,
                    rushLevel = nextLevel,
                    totalSpins = state.totalSpins + 1,
                    totalHits = state.totalHits + 1
                )
                val rarity = rarityForLevel(nextLevel)
                val outcome = if (upgraded) Outcome.RUSH_UPGRADE else Outcome.RUSH_EXTEND
                val headline = when {
                    nextLevel >= 3 && upgraded -> "👑 虹確定!! UR 完全ドS覚醒!! 👑"
                    upgraded -> "★ 昇格大当たり!! $rarity S-RUSH Lv.$nextLevel ★"
                    else -> "🌈 超継続!! UR S-RUSH Lv.3 延長!! 🌈"
                }
                val subline = "サディスティック指示書 Lv.$nextLevel 採用｜全${config.rushDurationTurns}ターン"
                val flavor = when (nextLevel) {
                    3 -> "「……もう逃がしてあげないよ？ 覚悟、できてるよね♡」"
                    2 -> "「ふふっ、もっと意地悪してほしいんだ？ いいよ、たっぷり可愛がってあげる」"
                    else -> "「しょうがないなぁ…少しだけ意地悪してあげる♡」"
                }
                nextState to RollResult(
                    outcome = outcome,
                    isHit = true,
                    isCeiling = false,
                    newLevel = nextLevel,
                    remainingTurns = config.rushDurationTurns,
                    missStreak = 0,
                    ceilingMissCount = config.ceilingMissCount,
                    rarityLabel = rarity,
                    headline = headline,
                    subline = subline,
                    flavorLine = flavor,
                    directiveForThisTurn = directiveForLevel(config, nextLevel, remainingAfterThis)
                )
            } else {
                val nextMiss = 1
                val nextState = state.copy(
                    missStreak = nextMiss,
                    rushRemainingTurns = 0,
                    rushLevel = 0,
                    totalSpins = state.totalSpins + 1
                )
                val ceilHint = ceilingHintText(config.ceilingMissCount, nextMiss)
                nextState to RollResult(
                    outcome = Outcome.RUSH_ENDED,
                    isHit = false,
                    isCeiling = false,
                    newLevel = 0,
                    remainingTurns = 0,
                    missStreak = nextMiss,
                    ceilingMissCount = config.ceilingMissCount,
                    rarityLabel = "R",
                    headline = "✧ S-RUSH 終了 → 通常モードへ ✧",
                    subline = "いつもの親愛指示書に戻ります$ceilHint",
                    flavorLine = "「ふぅ…意地悪タイムはおしまい。また次のおねだりで狙ってね」",
                    directiveForThisTurn = config.missDirective
                )
            }
        }

        // 通常時の抽選
        val isCeiling = config.ceilingMissCount > 0 && state.missStreak >= config.ceilingMissCount - 1
        val hit = isCeiling || roll < config.hitRatePercent

        return if (hit) {
            val isSuper = !isCeiling && superRoll < config.superHitRatePercent
            val nextLevel = when {
                isCeiling -> 2
                isSuper -> 2
                else -> 1
            }
            val remainingAfterThis = (config.rushDurationTurns - 1).coerceAtLeast(0)
            val nextState = state.copy(
                missStreak = 0,
                rushRemainingTurns = remainingAfterThis,
                rushLevel = nextLevel,
                totalSpins = state.totalSpins + 1,
                totalHits = state.totalHits + 1
            )
            val rarity = rarityForLevel(nextLevel)
            val outcome = when {
                isCeiling -> Outcome.HIT_CEILING
                isSuper -> Outcome.HIT_SUPER
                else -> Outcome.HIT_NORMAL
            }
            val headline = when (outcome) {
                Outcome.HIT_CEILING -> "⚡ 天井確定!! $rarity S-RUSH Lv.$nextLevel 突入!! ⚡"
                Outcome.HIT_SUPER -> "★ 超激アツ!! $rarity S-RUSH Lv.$nextLevel 突入!! ★"
                else -> "★ 大当たり!! $rarity S-RUSH Lv.1 突入!! ★"
            }
            val subline = "サディスティック指示書 Lv.$nextLevel 採用｜全${config.rushDurationTurns}ターン"
            val flavor = when (nextLevel) {
                2 -> "「……ふぅん、そこまでお願いするなら本気でいじめてあげる♡」"
                else -> "「へぇ、意地悪されたいんだ？ いいよ、後悔しても知らないからね♡」"
            }
            nextState to RollResult(
                outcome = outcome,
                isHit = true,
                isCeiling = isCeiling,
                newLevel = nextLevel,
                remainingTurns = config.rushDurationTurns,
                missStreak = 0,
                ceilingMissCount = config.ceilingMissCount,
                rarityLabel = rarity,
                headline = headline,
                subline = subline,
                flavorLine = flavor,
                directiveForThisTurn = directiveForLevel(config, nextLevel, remainingAfterThis)
            )
        } else {
            val nextMiss = state.missStreak + 1
            val nextState = state.copy(
                missStreak = nextMiss,
                rushRemainingTurns = 0,
                rushLevel = 0,
                totalSpins = state.totalSpins + 1
            )
            val ceilHint = ceilingHintText(config.ceilingMissCount, nextMiss)
            nextState to RollResult(
                outcome = Outcome.MISS,
                isHit = false,
                isCeiling = false,
                newLevel = 0,
                remainingTurns = 0,
                missStreak = nextMiss,
                ceilingMissCount = config.ceilingMissCount,
                rarityLabel = "R",
                headline = "✧ 通常継続（親愛モード）✧",
                subline = "いつもの指示書で続行$ceilHint",
                flavorLine = "「今回は不発！ 次のCでまたSスイッチを狙おう」",
                directiveForThisTurn = config.missDirective
            )
        }
    }

    /** 選択肢Cタップ時に抽選を実行し、状態を永続化して結果を返す。 */
    fun rollOnChoiceC(prefs: SharedPreferences, rng: Random = Random.Default): RollResult {
        val config = loadConfig(prefs)
        val state = loadState(prefs)
        val (nextState, result) = evaluateRoll(config, state, rng.nextInt(100), rng.nextInt(100))
        saveState(prefs, nextState)
        return result
    }

    /**
     * 通常送信（A/B/手入力）時に S-RUSH 継続中であれば1ターン消費して S 指示書を返す。
     * RUSH 外なら空文字を返す（トークン消費ゼロ）。
     */
    fun consumeOngoingRushDirective(prefs: SharedPreferences): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs)
        if (!state.isInRush) return ""
        val remainingAfterThis = (state.rushRemainingTurns - 1).coerceAtLeast(0)
        val nextState = state.copy(
            rushRemainingTurns = remainingAfterThis,
            rushLevel = if (remainingAfterThis > 0) state.rushLevel else 0
        )
        saveState(prefs, nextState)
        return directiveForLevel(config, state.rushLevel, remainingAfterThis)
    }

    /** サジェストCボタンの先頭に付ける分かりやすいゲームバッジ文言。 */
    fun choiceCBadgePrefix(prefs: SharedPreferences): String {
        val config = loadConfig(prefs)
        if (!config.enabled) return ""
        val state = loadState(prefs)
        return if (state.isInRush) {
            "🔥 S-RUSH Lv.${state.rushLevel} 継続＆昇格（残${state.rushRemainingTurns}G / ${config.rushContinueRatePercent}%）\n"
        } else {
            val rem = state.remainingToCeiling(config.ceilingMissCount)
            when {
                rem == 1 -> "⚡ 天井確定!! S-CHANCE（100%大当たり）\n"
                rem > 1 -> "🎰 S-CHANCE（${config.hitRatePercent}%・天井まであと${rem}回）\n"
                else -> "🎰 S-CHANCE（${config.hitRatePercent}%）\n"
            }
        }
    }

    /** 画面上部のパチンコRUSHバッジ向けステータス文字列。 */
    fun rushBadgeText(prefs: SharedPreferences): String? {
        val config = loadConfig(prefs)
        if (!config.enabled) return null
        val state = loadState(prefs)
        if (!state.isInRush) return null
        val rarity = rarityForLevel(state.rushLevel)
        return when (state.rushLevel) {
            3 -> "👑 UR 完全ドS・Lv.3（残${state.rushRemainingTurns}G）"
            2 -> "🔥 SSR S-RUSH Lv.2（残${state.rushRemainingTurns}G）"
            else -> "✨ SR S-RUSH Lv.1（残${state.rushRemainingTurns}G）"
        }
    }

    private fun rarityForLevel(level: Int): String = when (level) {
        3 -> "UR"
        2 -> "SSR"
        1 -> "SR"
        else -> "R"
    }

    private fun ceilingHintText(ceilingMissCount: Int, missStreak: Int): String {
        if (ceilingMissCount <= 0) return ""
        val rem = (ceilingMissCount - missStreak).coerceAtLeast(1)
        return if (rem == 1) "｜次回【天井確定】!!" else "｜天井まであと${rem}回"
    }
}
