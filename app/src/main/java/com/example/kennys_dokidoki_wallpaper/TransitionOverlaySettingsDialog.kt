package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * 演出オーバーレイ（shutter 等）の有効/無効・アニメ選択・プレビュー再生・トリガー割当を
 * アプリ内から編集・永続化できる設定ダイアログ。
 */
internal object TransitionOverlaySettingsDialog {

    private val colorBg = Color.parseColor("#0B0B0D")
    private val colorCard = Color.parseColor("#18181D")
    private val colorBorder = Color.parseColor("#2A2A34")
    private val colorPink = Color.parseColor("#FF2E86")
    private val colorCyan = Color.parseColor("#10C0C0")
    private val colorTextPrimary = Color.parseColor("#F5F5F7")
    private val colorTextSecondary = Color.parseColor("#9A9AA6")

    fun show(context: Context, onChanged: (() -> Unit)? = null) {
        val activity = context as? Activity
        val dp = context.resources.displayMetrics.density
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = "演出オーバーレイ設定"
            textSize = 22f
            setTextColor(colorTextPrimary)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        titleCol.addView(TextView(context).apply {
            text = "VIVID WAVE シャッター演出・トリガー割当"
            textSize = 12f
            setTextColor(colorPink)
        })
        header.addView(titleCol)
        header.addView(makeChipButton(context, dp, "閉じる", Color.parseColor("#262630"), colorTextPrimary) {
            dialog.dismiss()
        })
        root.addView(header)

        val scrollBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (28 * dp).toInt())
        }

        fun rebuild() {
            scrollBody.removeAllViews()
            val config = TransitionOverlayStore.load(context)

            // 1. 全体有効/無効スイッチカード
            val masterCard = makeCard(context, dp)
            val masterRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val masterLabels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            masterLabels.addView(TextView(context).apply {
                text = "全画面演出オーバーレイを有効にする"
                textSize = 15f
                setTextColor(colorTextPrimary)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            })
            masterLabels.addView(TextView(context).apply {
                text = "アセット未配置時は設定に応じて素通りします"
                textSize = 12f
                setTextColor(colorTextSecondary)
            })
            val masterSwitch = SwitchMaterial(context).apply {
                isChecked = config.globalEnabled
                setOnCheckedChangeListener { _, checked ->
                    TransitionOverlayStore.update(context) { it.copy(globalEnabled = checked) }
                    onChanged?.invoke()
                }
            }
            masterRow.addView(masterLabels)
            masterRow.addView(masterSwitch)
            masterCard.addView(masterRow)
            scrollBody.addView(masterCard)

            // 2. クイックプレビューカード
            val previewCard = makeCard(context, dp)
            previewCard.addView(TextView(context).apply {
                text = "シャッター演出プレビュー再生"
                textSize = 14f
                setTextColor(colorCyan)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding(0, 0, 0, (10 * dp).toInt())
            })
            val availableAnimations = ShutterAssetResolver.listAvailableAnimations(context)
            availableAnimations.chunked(2).forEachIndexed { rowIdx, pair ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    if (rowIdx > 0) setPadding(0, (8 * dp).toInt(), 0, 0)
                }
                pair.forEachIndexed { colIdx, (animId, label) ->
                    val shortLabel = if (label.length > 16) label.take(15) + "…" else label.substringBefore("（")
                    val btnColor = if (animId.startsWith("random_")) Color.parseColor("#2A2234") else colorPink
                    val btn = makeChipButton(context, dp, "▶ $shortLabel", btnColor, Color.WHITE) {
                        if (activity != null) {
                            dialog.dismiss()
                            activity.window.decorView.postDelayed({
                                TransitionOverlayManager.playPreview(
                                    activity = activity,
                                    animationId = animId,
                                    minDurationMs = 1100L,
                                    blockInput = true,
                                    fallback = TransitionFallbackPolicy.PROCEDURAL
                                )
                            }, 120L)
                        } else {
                            Toast.makeText(context, "プレビュー再生には画面コンテキストが必要です", Toast.LENGTH_SHORT).show()
                        }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (colIdx == 1) marginStart = (8 * dp).toInt()
                        }
                    }
                    row.addView(btn)
                }
                if (pair.size == 1) {
                    row.addView(View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginStart = (8 * dp).toInt()
                        }
                    })
                }
                previewCard.addView(row)
            }
            scrollBody.addView(previewCard)

            // 3. トリガールール一覧
            scrollBody.addView(TextView(context).apply {
                text = "トリガールール一覧（${config.rules.size}件）"
                textSize = 13f
                setTextColor(colorTextSecondary)
                setPadding((4 * dp).toInt(), (8 * dp).toInt(), 0, (8 * dp).toInt())
            })

            config.rules.forEachIndexed { ruleIdx, rule ->
                val card = makeCard(context, dp)
                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(context).apply {
                    text = rule.displayName()
                    textSize = 15f
                    setTextColor(colorTextPrimary)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                })
                infoCol.addView(TextView(context).apply {
                    val loopTxt = rule.loopRange?.let { "loop ${it.startFrame}..${it.endFrame}" } ?: "no loop"
                    text = "${rule.trigger.type.label}: ${rule.trigger.target}  →  ${ShutterAssetResolver.resolveLabel(context, rule.animation)} ($loopTxt)"
                    textSize = 12f
                    setTextColor(colorPink)
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                })
                infoCol.addView(TextView(context).apply {
                    val inputTxt = if (rule.blockInput) "入力遮断" else "入力透過"
                    text = "終了: ${rule.dismissPolicy.label} / 最小 ${rule.minDurationMs}ms / $inputTxt / 欠損時: ${rule.fallback.label}"
                    textSize = 11.5f
                    setTextColor(colorTextSecondary)
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                })

                val ruleSwitch = SwitchMaterial(context).apply {
                    isChecked = rule.enabled
                    setOnCheckedChangeListener { _, checked ->
                        TransitionOverlayStore.update(context) { cur ->
                            cur.copy(rules = cur.rules.mapIndexed { i, r ->
                                if (i == ruleIdx) r.copy(enabled = checked) else r
                            })
                        }
                        onChanged?.invoke()
                    }
                }
                topRow.addView(infoCol)
                topRow.addView(ruleSwitch)
                card.addView(topRow)

                val btnRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (10 * dp).toInt(), 0, 0)
                }
                btnRow.addView(makeChipButton(context, dp, "アニメ変更", Color.parseColor("#2A2234"), colorTextPrimary) {
                    showAnimationPicker(context, rule.animation) { nextAnim ->
                        TransitionOverlayStore.update(context) { cur ->
                            cur.copy(rules = cur.rules.mapIndexed { i, r ->
                                if (i == ruleIdx) r.copy(animation = nextAnim) else r
                            })
                        }
                        onChanged?.invoke()
                        rebuild()
                    }
                })
                btnRow.addView(makeChipButton(context, dp, "トリガー", Color.parseColor("#222B34"), colorTextPrimary) {
                    showTriggerPicker(context, rule.trigger) { nextTrigger, nextLabel ->
                        TransitionOverlayStore.update(context) { cur ->
                            cur.copy(rules = cur.rules.mapIndexed { i, r ->
                                if (i == ruleIdx) r.copy(trigger = nextTrigger, label = nextLabel) else r
                            })
                        }
                        onChanged?.invoke()
                        rebuild()
                    }
                }.apply {
                    (layoutParams as? LinearLayout.LayoutParams)?.marginStart = (6 * dp).toInt()
                })
                btnRow.addView(makeChipButton(context, dp, "詳細", Color.parseColor("#25252E"), colorCyan) {
                    showRuleDetailOptions(context, rule) { updatedRule ->
                        TransitionOverlayStore.update(context) { cur ->
                            cur.copy(rules = cur.rules.mapIndexed { i, r ->
                                if (i == ruleIdx) updatedRule else r
                            })
                        }
                        onChanged?.invoke()
                        rebuild()
                    }
                }.apply {
                    (layoutParams as? LinearLayout.LayoutParams)?.marginStart = (6 * dp).toInt()
                })
                btnRow.addView(makeChipButton(context, dp, "▶", colorPink, Color.WHITE) {
                    if (activity != null) {
                        dialog.dismiss()
                        activity.window.decorView.postDelayed({
                            TransitionOverlayManager.playPreview(
                                activity = activity,
                                animationId = rule.animation,
                                loopRange = rule.loopRange,
                                minDurationMs = rule.minDurationMs.coerceAtLeast(800L),
                                blockInput = rule.blockInput,
                                fallback = TransitionFallbackPolicy.PROCEDURAL
                            )
                        }, 120L)
                    }
                }.apply {
                    (layoutParams as? LinearLayout.LayoutParams)?.marginStart = (6 * dp).toInt()
                })

                card.addView(btnRow)
                scrollBody.addView(card)
            }

            // 4. アクション行（ルール追加 / デモ初期値にリセット）
            val footerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (8 * dp).toInt(), 0, 0)
            }
            footerRow.addView(makeChipButton(context, dp, "＋ ルール追加", Color.parseColor("#1D3333"), colorCyan) {
                showTriggerPicker(context, TransitionTriggerSpec(TransitionTriggerType.UI_ACTION, TransitionOverlayConfig.TARGET_MENU_ICON_TAP)) { trig, lbl ->
                    val newRule = TransitionOverlayRule(
                        id = "custom_${System.currentTimeMillis()}",
                        label = lbl,
                        enabled = true,
                        trigger = trig,
                        animation = TransitionOverlayConfig.ANIM_SHUTTER_0,
                        loopRange = TransitionLoopRange(66, 201),
                        minDurationMs = 450L,
                        timeoutMs = 2000L,
                        dismissPolicy = TransitionDismissPolicy.ANIMATION_END,
                        blockInput = true,
                        priority = 65,
                        cooldownMs = 400L,
                        fallback = TransitionFallbackPolicy.SKIP
                    )
                    TransitionOverlayStore.update(context) { cur -> cur.copy(rules = cur.rules + newRule) }
                    onChanged?.invoke()
                    rebuild()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            footerRow.addView(makeChipButton(context, dp, "デモ設定に戻す", Color.parseColor("#2A1B24"), colorTextPrimary) {
                TransitionOverlayStore.resetToDemoDefaults(context)
                Toast.makeText(context, "デモ設定へリセットしました", Toast.LENGTH_SHORT).show()
                onChanged?.invoke()
                rebuild()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (10 * dp).toInt()
                }
            })
            scrollBody.addView(footerRow)
        }

        rebuild()

        val scroll = ScrollView(context).apply {
            addView(scrollBody)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        dialog.setContentView(root)
        dialog.show()
    }

    private fun showAnimationPicker(context: Context, currentAnim: String, onPicked: (String) -> Unit) {
        val available = ShutterAssetResolver.listAvailableAnimations(context)
        val labels = available.map { it.second }.toTypedArray()
        val selected = available.indexOfFirst { it.first == currentAnim }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(context)
            .setTitle("シャッター演出・別衣装を選択")
            .setSingleChoiceItems(labels, selected) { d, which ->
                onPicked(available[which].first)
                d.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showTriggerPicker(
        context: Context,
        current: TransitionTriggerSpec,
        onPicked: (TransitionTriggerSpec, String) -> Unit
    ) {
        val items = TransitionOverlayConfig.KNOWN_TRIGGERS.map { it.third }.toTypedArray()
        val selected = TransitionOverlayConfig.KNOWN_TRIGGERS.indexOfFirst {
            it.first == current.type && it.second == current.target
        }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(context)
            .setTitle("トリガーを選択")
            .setSingleChoiceItems(items, selected) { d, which ->
                val chosen = TransitionOverlayConfig.KNOWN_TRIGGERS[which]
                onPicked(TransitionTriggerSpec(chosen.first, chosen.second), chosen.third)
                d.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showRuleDetailOptions(
        context: Context,
        rule: TransitionOverlayRule,
        onUpdated: (TransitionOverlayRule) -> Unit
    ) {
        val options = arrayOf(
            "入力制御を切替（現在: ${if (rule.blockInput) "遮断" else "透過"}）",
            "終了条件を変更（現在: ${rule.dismissPolicy.label}）",
            "アセット欠損時挙動を切替（現在: ${rule.fallback.label}）",
            "最小表示時間を変更（現在: ${rule.minDurationMs}ms）"
        )
        MaterialAlertDialogBuilder(context)
            .setTitle("${rule.displayName()} の詳細")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> onUpdated(rule.copy(blockInput = !rule.blockInput))
                    1 -> {
                        val policies = TransitionDismissPolicy.entries
                        val labels = policies.map { it.label }.toTypedArray()
                        val idx = policies.indexOf(rule.dismissPolicy).coerceAtLeast(0)
                        MaterialAlertDialogBuilder(context)
                            .setTitle("終了条件")
                            .setSingleChoiceItems(labels, idx) { d, w ->
                                onUpdated(rule.copy(dismissPolicy = policies[w]))
                                d.dismiss()
                            }
                            .show()
                    }
                    2 -> {
                        val next = if (rule.fallback == TransitionFallbackPolicy.SKIP) {
                            TransitionFallbackPolicy.PROCEDURAL
                        } else {
                            TransitionFallbackPolicy.SKIP
                        }
                        onUpdated(rule.copy(fallback = next))
                    }
                    3 -> {
                        val durations = longArrayOf(300L, 450L, 650L, 900L, 1200L)
                        val labels = durations.map { "${it}ms" }.toTypedArray()
                        val idx = durations.indexOfFirst { it == rule.minDurationMs }.coerceAtLeast(1)
                        MaterialAlertDialogBuilder(context)
                            .setTitle("最小表示時間")
                            .setSingleChoiceItems(labels, idx) { d, w ->
                                onUpdated(rule.copy(minDurationMs = durations[w]))
                                d.dismiss()
                            }
                            .show()
                    }
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun makeCard(context: Context, dp: Float): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(colorCard)
                setStroke((1f * dp).toInt().coerceAtLeast(1), colorBorder)
            }
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * dp).toInt()
            }
        }
    }

    private fun makeChipButton(
        context: Context,
        dp: Float,
        text: String,
        bgColor: Int,
        fgColor: Int,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(fgColor)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(bgColor)
            }
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }
}
