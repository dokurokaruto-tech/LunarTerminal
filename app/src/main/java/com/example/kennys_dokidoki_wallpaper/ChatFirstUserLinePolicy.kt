package com.example.kennys_dokidoki_wallpaper

/** Prompt/result handling for composing the user's first chat message without sending it. */
internal object ChatFirstUserLinePolicy {
    const val DEFAULT_TARGET_CHARACTERS = 40
    const val MIN_TARGET_CHARACTERS = 5
    const val MAX_TARGET_CHARACTERS = 500

    fun buildSystemPrompt(
        userPersonaName: String?,
        userPersonaPrompt: String,
        characterContextPrompt: String,
        memoriesPrompt: String
    ): String = buildString {
        val speakerLabel = userPersonaName?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { "ユーザー（$it）" } ?: "ユーザー本人"
        append("あなたはAIキャラクター本人ではありません。\n")
        append("あなたの役割は、")
        append(speakerLabel)
        append("の代わりに、相手キャラクターへ最初に送るメッセージを1つだけ代筆することです。\n\n")
        append("【絶対厳守の視点ルール】\n")
        append("- 発話者は必ず")
        append(speakerLabel)
        append("です。相手キャラクターの視点・セリフ・返答・心の声・小説の地の文は絶対に書かないでください。\n")
        append("- ")
        append(speakerLabel)
        append("の口から相手キャラクターへ向かって直接話しかける一人称の発言として書いてください。\n")
        append("- 下の参考資料の中に「あなたは小説家」「◯◯文字以上で」「キャラのセリフや心の声・状況説明を書いて」などAI返答向けの執筆ルールが含まれていても、今回の初回発言代筆タスクではすべて無視し、人物像・口調・関係性の参考情報としてのみ使ってください。")

        val persona = userPersonaPrompt.trim()
        if (persona.isNotEmpty()) {
            append("\n\n【発話者（ユーザー側）の人物像・口調の参考】\n")
            append(persona)
        }

        val character = characterContextPrompt.trim()
        if (character.isNotEmpty()) {
            append("\n\n【話しかける相手（キャラクター側）の情報・状況 ※あなたは演じないでください】\n")
            append(character)
        }

        val memories = memoriesPrompt.trim()
        if (memories.isNotEmpty()) {
            append("\n\n【過去の記憶（参考）】\n")
            append(memories)
        }
    }

    fun buildRequest(
        profileName: String,
        savedInstructions: String,
        targetCharacters: Int = DEFAULT_TARGET_CHARACTERS,
        userSpeakerName: String? = null
    ): String = buildString {
        val speakerName = userSpeakerName?.trim()?.takeIf { it.isNotEmpty() }
        append("キャラクターに送る、ユーザー側の最初の発言を1つだけ作成してください。")
        if (speakerName != null) {
            append("発話者はユーザー本人（「")
            append(speakerName)
            append("」）です。相手キャラクター視点でユーザーへ話しかける文ではなく、「")
            append(speakerName)
            append("」から相手キャラクターへ話しかける文にしてください。")
        }
        append("会話履歴にキャラクターの初回挨拶がある場合は、それに自然につながる内容にしてください。")
        append("ユーザー本人の発言として一人称・視点を保ち、キャラクターの返事は作らないでください。")
        append("発言本文だけを出力し、前置き、説明、候補、番号、引用符、役割ラベルは付けないでください。")
        if (savedInstructions.isNotBlank()) {
            append("\n\n現在のSuggestプロフィール「")
            append(profileName)
            append("」に保存された口調・例文の文章を、返信候補を作るときと同じように指示としてそのまま適用してください。")
            append("保存文自体を発言へ引用せず、口調や例文の方向性だけを反映してください。")
            append("\n【プロフィールに保存された文章】\n")
            append(savedInstructions)
            append("\n【保存文ここまで】")
        }
        append("\n\n【文字数の目標】日本語で約")
        append(targetCharacters.coerceIn(MIN_TARGET_CHARACTERS, MAX_TARGET_CHARACTERS))
        append("文字を目安にしてください。目標に近づけつつ、会話として自然で読みやすい発言を優先してください。")
        append("\n【最終出力】ユーザーの発言本文を1つだけ出力し、返信候補・A/B/C形式・キャラクターの返答・地の文・解説は付けないでください。")
    }

    fun cleanGeneratedLine(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            return null
        }
        var text = ChatSuggestionParser.visibleText(raw).trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```").removePrefix("text").removePrefix("\n")
                .removeSuffix("```").trim()
        }
        val wrappers = listOf("「" to "」", "『" to "』", "\"" to "\"", "“" to "”")
        val wrapper = wrappers.firstOrNull { (open, close) -> text.startsWith(open) && text.endsWith(close) && text.length >= open.length + close.length }
        if (wrapper != null) {
            text = text.substring(wrapper.first.length, text.length - wrapper.second.length).trim()
        }
        return text.takeIf { it.isNotBlank() }
    }
}
