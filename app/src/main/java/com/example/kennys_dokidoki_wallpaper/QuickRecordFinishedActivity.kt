package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.Locale

/**
 * 画面録画の保存完了後に表示される確認ダイアログ（または通知アクションの受け口）。
 * EXTRA_DIRECT_GEMINI=true の場合は即座に Gemini 転送を起動して終了する。
 */
class QuickRecordFinishedActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_DISPLAY_LABEL = "extra_display_label"
        const val EXTRA_DIRECT_GEMINI = "extra_direct_gemini"

        fun createIntent(
            context: Context,
            filePath: String,
            displayLabel: String,
            directGemini: Boolean = false
        ): Intent {
            return Intent(context, QuickRecordFinishedActivity::class.java).apply {
                putExtra(EXTRA_FILE_PATH, filePath)
                putExtra(EXTRA_DISPLAY_LABEL, displayLabel)
                putExtra(EXTRA_DIRECT_GEMINI, directGemini)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val filePath = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
        val displayLabel = intent.getStringExtra(EXTRA_DISPLAY_LABEL).orEmpty()
        val directGemini = intent.getBooleanExtra(EXTRA_DIRECT_GEMINI, false)
        val file = File(filePath)
        if (filePath.isBlank() || !file.exists()) {
            finishWithoutAnimation()
            return
        }

        if (directGemini) {
            GeminiVideoShareHelper.shareToGemini(this, file)
            finishWithoutAnimation()
            return
        }

        val sizeMb = file.length().toDouble() / (1024.0 * 1024.0)
        val sizeText = if (sizeMb >= 1.0) {
            String.format(Locale.US, "%.1f MB", sizeMb)
        } else {
            String.format(Locale.US, "%.0f KB", file.length().toDouble() / 1024.0)
        }

        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(155, 7, 10, 18))
            setOnClickListener { finishWithoutAnimation() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#141926"))
                setStroke(dp(1), Color.parseColor("#2E3B59"))
            }
            setPadding(dp(22), dp(22), dp(22), dp(18))
            elevation = dp(16).toFloat()
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.90f).toInt().coerceAtMost(dp(380)),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        card.addView(TextView(this).apply {
            text = "RECORDING SAVED"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.1f
        })

        card.addView(TextView(this).apply {
            text = "録画が完了しました"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(6))
        })

        val infoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#0D121D"))
                setStroke(dp(1), Color.parseColor("#232D45"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(14)
            }
        }
        infoBox.addView(TextView(this).apply {
            text = file.name
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        infoBox.addView(TextView(this).apply {
            text = if (displayLabel.isNotBlank()) "$sizeText  •  $displayLabel" else sizeText
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(0, dp(2), 0, 0)
        })
        card.addView(infoBox)

        card.addView(TextView(this).apply {
            text = "エクスプローラーで開いて、尺の切り取りやアスペクト比の調整を行いますか？"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, 0, 0, dp(16))
        })

        card.addView(makeButton(
            label = "✂️ 編集する（エクスプローラーを開く）",
            bgColor = Color.parseColor("#2563EB"),
            strokeColor = Color.parseColor("#60A5FA"),
            textColor = Color.WHITE
        ) {
            val explorerIntent = StorageExplorerActivity.createIntent(
                context = this,
                initialFilePath = file.absolutePath,
                autoOpenEditor = true
            )
            startActivity(explorerIntent)
            finishWithoutAnimation()
        })

        card.addView(makeButton(
            label = "✨ このまま Gemini へ送る",
            bgColor = Color.parseColor("#1E293B"),
            strokeColor = Color.parseColor("#38BDF8"),
            textColor = Color.parseColor("#E0F2FE"),
            topMarginDp = 10
        ) {
            GeminiVideoShareHelper.shareToGemini(this, file)
            finishWithoutAnimation()
        })

        card.addView(makeButton(
            label = "編集せずそのまま終了",
            bgColor = Color.TRANSPARENT,
            strokeColor = Color.parseColor("#334155"),
            textColor = Color.parseColor("#94A3B8"),
            topMarginDp = 10
        ) {
            finishWithoutAnimation()
        })

        backdrop.addView(card)
        setContentView(backdrop)
    }

    private fun makeButton(
        label: String,
        bgColor: Int,
        strokeColor: Int,
        textColor: Int,
        topMarginDp: Int = 0,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(textColor)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(bgColor)
                setStroke(dp(1), strokeColor)
            }
            setPadding(dp(14), dp(13), dp(14), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(topMarginDp)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun finishWithoutAnimation() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
