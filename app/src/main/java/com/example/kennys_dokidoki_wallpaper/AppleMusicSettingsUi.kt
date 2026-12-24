package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import kotlin.math.roundToInt

internal data class AppleMenuItem(
    val title: String,
    val subtitle: String? = null,
    val badge: String? = null,
    val destructive: Boolean = false,
    val accentColor: Int? = null,
    val icon: android.graphics.drawable.Drawable? = null,
    val onClick: () -> Unit
)

/**
 * LunarTerminal 共通の Apple Music 風設定 UI ビルダー。
 *
 * - 総合設定ハブ内の設定画面: 全画面（Full-Screen）
 * - それ以外の各機能の設定画面: 浮遊ダークポップアップ（Popup）
 * - 既存 XML レイアウトも `inflatePopupLayout` / `showInflatedPopup` で一括 Apple Music 化可能
 */
internal object AppleMusicSettingsUi {

    const val COLOR_BG = 0xFF000000.toInt()
    const val COLOR_BG_ALT = 0xFF0B0B0D.toInt()
    const val COLOR_SURFACE = 0xFF141418.toInt()
    const val COLOR_CARD = 0xFF1C1C1E.toInt()
    const val COLOR_CARD_ELEVATED = 0xFF242428.toInt()
    const val COLOR_BORDER = 0xFF2C2C30.toInt()
    const val COLOR_DIVIDER = 0xFF26262A.toInt()

    const val COLOR_ACCENT = 0xFFFA2D48.toInt()
    const val COLOR_ACCENT_SOFT = 0x29FA2D48
    const val COLOR_GREEN = 0xFF30D158.toInt()
    const val COLOR_BLUE = 0xFF5AC8FA.toInt()
    const val COLOR_AMBER = 0xFFFF9F0A.toInt()
    const val COLOR_DESTRUCTIVE = 0xFFFF453A.toInt()
    const val COLOR_DESTRUCTIVE_BG = 0xFF2D1A1D.toInt()

    const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
    const val COLOR_TEXT_SECONDARY = 0xFF8E8E93.toInt()
    const val COLOR_TEXT_TERTIARY = 0xFF636366.toInt()

    const val POPUP_WIDTH_FRACTION = 0.92f
    const val POPUP_MAX_HEIGHT_FRACTION = 0.86f

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).roundToInt()

    private fun dpf(context: Context, v: Float): Float =
        v * context.resources.displayMetrics.density

    fun wrapContext(context: Context): ContextThemeWrapper =
        ContextThemeWrapper(context, R.style.ThemeOverlay_Kennys_ApplePopup)

    fun roundedBg(
        context: Context,
        fillColor: Int,
        radiusDp: Float = 16f,
        strokeColor: Int? = null,
        strokeDp: Float = 1f
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dpf(context, radiusDp)
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(context, strokeDp.roundToInt()).coerceAtLeast(1), strokeColor)
        }
    }

    // -------------------------------------------------------------------------
    // Full-Screen Dialog (for Settings Hub children)
    // -------------------------------------------------------------------------

    data class FullScreenScaffold(
        val dialog: Dialog,
        val root: LinearLayout,
        val body: LinearLayout,
        val footer: LinearLayout,
        val titleView: TextView,
        val subtitleView: TextView
    )

    fun createFullScreenScaffold(
        context: Context,
        title: String,
        subtitle: String? = null,
        trailingText: String? = null,
        onTrailingClick: ((Dialog) -> Unit)? = null
    ): FullScreenScaffold {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG_ALT
            navigationBarColor = COLOR_BG_ALT
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG_ALT)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG_ALT)
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 10))
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val backBtn = TextView(context).apply {
            text = "‹ 戻る"
            textSize = 15f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(dp(context, 4), dp(context, 6), dp(context, 12), dp(context, 6))
            setOnClickListener { dialog.dismiss() }
        }
        topBar.addView(backBtn)
        topBar.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))

        if (!trailingText.isNullOrBlank()) {
            val trail = TextView(context).apply {
                text = trailingText
                textSize = 14f
                setTextColor(COLOR_ACCENT)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding(dp(context, 12), dp(context, 6), dp(context, 4), dp(context, 6))
                setOnClickListener { onTrailingClick?.invoke(dialog) }
            }
            topBar.addView(trail)
        }
        header.addView(topBar)

        val titleView = TextView(context).apply {
            text = title
            textSize = 26f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 2))
        }
        header.addView(titleView)

        val subtitleView = TextView(context).apply {
            text = subtitle.orEmpty()
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(dp(context, 4), 0, dp(context, 4), dp(context, 4))
            visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        header.addView(subtitleView)
        root.addView(header)

        root.addView(View(context).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 28))
        }
        scroll.addView(body)
        root.addView(scroll)

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_BG_ALT)
            setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 16))
            visibility = View.GONE
        }
        root.addView(footer)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        dialog.setContentView(root)
        return FullScreenScaffold(dialog, root, body, footer, titleView, subtitleView)
    }

    fun showFullScreen(
        context: Context,
        title: String,
        subtitle: String? = null,
        contentView: View,
        positiveLabel: String? = null,
        negativeLabel: String? = null,
        destructive: Boolean = false,
        autoDismissPositive: Boolean = true,
        onPositive: ((Dialog) -> Unit)? = null
    ): Dialog {
        val scaffold = createFullScreenScaffold(context, title, subtitle)
        applyAppleThemeToViewTree(contentView)
        scaffold.body.addView(contentView)
        if (!positiveLabel.isNullOrBlank() || !negativeLabel.isNullOrBlank()) {
            scaffold.footer.visibility = View.VISIBLE
            if (!negativeLabel.isNullOrBlank()) {
                val neg = secondaryButton(context, negativeLabel) { scaffold.dialog.dismiss() }
                scaffold.footer.addView(
                    neg,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (!positiveLabel.isNullOrBlank()) marginEnd = dp(context, 10)
                    }
                )
            }
            if (!positiveLabel.isNullOrBlank()) {
                val pos = if (destructive) {
                    destructiveButton(context, positiveLabel) {
                        onPositive?.invoke(scaffold.dialog)
                        if (autoDismissPositive) scaffold.dialog.dismiss()
                    }
                } else {
                    primaryButton(context, positiveLabel) {
                        onPositive?.invoke(scaffold.dialog)
                        if (autoDismissPositive) scaffold.dialog.dismiss()
                    }
                }
                scaffold.footer.addView(
                    pos,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
        }
        scaffold.dialog.show()
        return scaffold.dialog
    }

    // -------------------------------------------------------------------------
    // Floating Dark Popup Dialog (for all non-Hub feature settings)
    // -------------------------------------------------------------------------

    data class PopupScaffold(
        val dialog: AppCompatDialog,
        val card: LinearLayout,
        val body: LinearLayout,
        val footer: LinearLayout,
        val titleView: TextView,
        val subtitleView: TextView
    )

    fun createPopupScaffold(
        context: Context,
        title: String,
        subtitle: String? = null,
        scrollable: Boolean = true,
        titleIcon: android.graphics.drawable.Drawable? = null
    ): PopupScaffold {
        val wrapped = wrapContext(context)
        val dialog = AppCompatDialog(wrapped, R.style.ThemeOverlay_Kennys_ApplePopup)
        dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(wrapped).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(wrapped, COLOR_SURFACE, 22f, COLOR_BORDER, 1f)
            clipToOutline = true
        }

        val header = LinearLayout(wrapped).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(wrapped, 18), dp(wrapped, 16), dp(wrapped, 14), dp(wrapped, 12))
        }

        if (titleIcon != null) {
            header.addView(android.widget.ImageView(wrapped).apply {
                setImageDrawable(titleIcon)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(wrapped, 20), dp(wrapped, 20)).apply {
                    marginEnd = dp(wrapped, 10)
                }
            })
        }

        val titleCol = LinearLayout(wrapped).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleView = TextView(wrapped).apply {
            text = title
            textSize = 18f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        }
        val subtitleView = TextView(wrapped).apply {
            text = subtitle.orEmpty()
            textSize = 12.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(wrapped, 2), 0, 0)
            visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        titleCol.addView(titleView)
        titleCol.addView(subtitleView)
        header.addView(titleCol)

        val closeBtn = TextView(wrapped).apply {
            text = "✕"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_SECONDARY)
            background = roundedBg(wrapped, COLOR_CARD_ELEVATED, 16f)
            layoutParams = LinearLayout.LayoutParams(dp(wrapped, 30), dp(wrapped, 30)).apply {
                marginStart = dp(wrapped, 10)
            }
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(closeBtn)
        card.addView(header)

        card.addView(View(wrapped).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val body = LinearLayout(wrapped).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(wrapped, 16), dp(wrapped, 14), dp(wrapped, 16), dp(wrapped, 16))
        }

        if (scrollable) {
            val scroll = ScrollView(wrapped).apply {
                isFillViewport = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            scroll.addView(body)
            card.addView(scroll)
        } else {
            card.addView(
                body,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        }

        val footer = LinearLayout(wrapped).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(wrapped, 16), dp(wrapped, 10), dp(wrapped, 16), dp(wrapped, 14))
            visibility = View.GONE
        }
        card.addView(footer)

        dialog.setContentView(card)
        configurePopupWindow(wrapped, dialog, fixedHeight = false)
        return PopupScaffold(dialog, card, body, footer, titleView, subtitleView)
    }

    fun configurePopupWindow(context: Context, dialog: Dialog, fixedHeight: Boolean) {
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels * POPUP_WIDTH_FRACTION).roundToInt()
        val height = if (fixedHeight) {
            (metrics.heightPixels * POPUP_MAX_HEIGHT_FRACTION).roundToInt()
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(width, height)
            setGravity(Gravity.CENTER)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    fun showPopup(
        context: Context,
        title: String,
        subtitle: String? = null,
        contentView: View,
        positiveLabel: String? = null,
        negativeLabel: String? = null,
        neutralLabel: String? = null,
        destructive: Boolean = false,
        autoDismissPositive: Boolean = true,
        titleIcon: android.graphics.drawable.Drawable? = null,
        onNeutral: ((Dialog) -> Unit)? = null,
        onPositive: ((Dialog) -> Unit)? = null
    ): AppCompatDialog {
        val scaffold = createPopupScaffold(context, title, subtitle, scrollable = true, titleIcon = titleIcon)
        applyAppleThemeToViewTree(contentView)
        scaffold.body.addView(contentView)

        val hasFooter = !positiveLabel.isNullOrBlank() || !negativeLabel.isNullOrBlank() || !neutralLabel.isNullOrBlank()
        if (hasFooter) {
            scaffold.footer.visibility = View.VISIBLE
            if (!neutralLabel.isNullOrBlank()) {
                val neu = secondaryButton(context, neutralLabel) {
                    onNeutral?.invoke(scaffold.dialog)
                }
                scaffold.footer.addView(
                    neu,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(context, 8)
                    }
                )
            }
            if (!negativeLabel.isNullOrBlank()) {
                val neg = secondaryButton(context, negativeLabel) { scaffold.dialog.dismiss() }
                scaffold.footer.addView(
                    neg,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (!positiveLabel.isNullOrBlank()) marginEnd = dp(context, 8)
                    }
                )
            }
            if (!positiveLabel.isNullOrBlank()) {
                val pos = if (destructive) {
                    destructiveButton(context, positiveLabel) {
                        onPositive?.invoke(scaffold.dialog)
                        if (autoDismissPositive) scaffold.dialog.dismiss()
                    }
                } else {
                    primaryButton(context, positiveLabel) {
                        onPositive?.invoke(scaffold.dialog)
                        if (autoDismissPositive) scaffold.dialog.dismiss()
                    }
                }
                scaffold.footer.addView(
                    pos,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
        }
        scaffold.dialog.show()
        clampPopupMaxHeight(context, scaffold.dialog, scaffold.card)
        return scaffold.dialog
    }

    private fun clampPopupMaxHeight(context: Context, dialog: Dialog, rootView: View) {
        val maxH = (context.resources.displayMetrics.heightPixels * POPUP_MAX_HEIGHT_FRACTION).roundToInt()
        rootView.post {
            if (rootView.height > maxH) {
                val w = (context.resources.displayMetrics.widthPixels * POPUP_WIDTH_FRACTION).roundToInt()
                dialog.window?.setLayout(w, maxH)
            }
        }
    }

    // -------------------------------------------------------------------------
    // XML Layout Popup Drop-In Replacement (Apple Music styled)
    // -------------------------------------------------------------------------

    fun inflatePopupLayout(context: Context, @LayoutRes layoutRes: Int): Pair<ContextThemeWrapper, View> {
        val wrapped = wrapContext(context)
        val view = LayoutInflater.from(wrapped).inflate(layoutRes, null)
        applyAppleThemeToViewTree(view)
        return wrapped to view
    }

    fun showInflatedPopup(
        context: Context,
        view: View,
        compact: Boolean = false
    ): AppCompatDialog {
        applyAppleThemeToViewTree(view)
        val dialog = AppCompatDialog(view.context, R.style.ThemeOverlay_Kennys_ApplePopup)
        dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)

        val container = FrameLayout(view.context).apply {
            background = roundedBg(view.context, COLOR_SURFACE, 22f, COLOR_BORDER, 1f)
            clipToOutline = true
        }
        (view.parent as? ViewGroup)?.removeView(view)
        container.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (compact) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        dialog.setContentView(container)
        configurePopupWindow(context, dialog, fixedHeight = !compact)
        dialog.show()
        if (compact) clampPopupMaxHeight(context, dialog, container)
        return dialog
    }

    // -------------------------------------------------------------------------
    // High-Level Drop-In Popups (Choice / MultiChoice / Confirm / Input / Menu)
    // -------------------------------------------------------------------------

    fun showChoicePopup(
        context: Context,
        title: String,
        items: Array<String>,
        selectedIndex: Int = -1,
        subtitle: String? = null,
        onSelected: (Int) -> Unit
    ): AppCompatDialog {
        val scaffold = createPopupScaffold(context, title, subtitle)
        val group = cardGroup(context)
        items.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 14), dp(context, 13), dp(context, 14), dp(context, 13))
                if (selected) setBackgroundColor(COLOR_ACCENT_SOFT)
                setOnClickListener {
                    scaffold.dialog.dismiss()
                    onSelected(idx)
                }
            }
            val tv = TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(if (selected) COLOR_ACCENT else COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif", if (selected) Typeface.BOLD else Typeface.NORMAL))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(tv)
            if (selected) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    textSize = 15f
                    setTextColor(COLOR_ACCENT)
                    setTypeface(Typeface.DEFAULT_BOLD)
                })
            }
            addCardRow(context, group, row, showDivider = idx < items.lastIndex)
        }
        scaffold.body.addView(group)
        scaffold.dialog.show()
        clampPopupMaxHeight(context, scaffold.dialog, scaffold.card)
        return scaffold.dialog
    }

    fun showMultiChoicePopup(
        context: Context,
        title: String,
        items: Array<String>,
        checkedItems: BooleanArray,
        subtitle: String? = null,
        positiveLabel: String = "保存",
        negativeLabel: String = "キャンセル",
        onConfirm: (BooleanArray) -> Unit
    ): AppCompatDialog {
        val state = checkedItems.copyOf()
        val group = cardGroup(context)
        items.forEachIndexed { idx, label ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            }
            val tv = TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(COLOR_TEXT_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val checkMark = TextView(context).apply {
                text = if (state[idx]) "✓" else ""
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTypeface(Typeface.DEFAULT_BOLD)
                background = roundedBg(
                    context,
                    if (state[idx]) COLOR_ACCENT else COLOR_CARD_ELEVATED,
                    12f,
                    if (state[idx]) COLOR_ACCENT else COLOR_BORDER,
                    1f
                )
                layoutParams = LinearLayout.LayoutParams(dp(context, 24), dp(context, 24))
            }
            row.setOnClickListener {
                state[idx] = !state[idx]
                checkMark.text = if (state[idx]) "✓" else ""
                checkMark.background = roundedBg(
                    context,
                    if (state[idx]) COLOR_ACCENT else COLOR_CARD_ELEVATED,
                    12f,
                    if (state[idx]) COLOR_ACCENT else COLOR_BORDER,
                    1f
                )
            }
            row.addView(tv)
            row.addView(checkMark)
            addCardRow(context, group, row, showDivider = idx < items.lastIndex)
        }
        return showPopup(
            context = context,
            title = title,
            subtitle = subtitle,
            contentView = group,
            positiveLabel = positiveLabel,
            negativeLabel = negativeLabel,
            onPositive = { onConfirm(state) }
        )
    }

    fun showConfirmPopup(
        context: Context,
        title: String,
        message: String,
        positiveLabel: String = "OK",
        negativeLabel: String? = "キャンセル",
        destructive: Boolean = false,
        onConfirm: () -> Unit
    ): AppCompatDialog {
        val tv = TextView(context).apply {
            text = message
            textSize = 14.5f
            setTextColor(COLOR_TEXT_PRIMARY)
            setLineSpacing(dpf(context, 3f), 1.0f)
        }
        return showPopup(
            context = context,
            title = title,
            contentView = tv,
            positiveLabel = positiveLabel,
            negativeLabel = negativeLabel,
            destructive = destructive,
            onPositive = { onConfirm() }
        )
    }

    fun showTextInputPopup(
        context: Context,
        title: String,
        subtitle: String? = null,
        hint: String = "",
        initialText: String = "",
        positiveLabel: String = "保存",
        negativeLabel: String = "キャンセル",
        singleLine: Boolean = true,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        minLines: Int = 1,
        onConfirm: (String) -> Unit
    ): AppCompatDialog {
        val input = inputField(context, hint, initialText, singleLine, inputType, minLines)
        return showPopup(
            context = context,
            title = title,
            subtitle = subtitle,
            contentView = input,
            positiveLabel = positiveLabel,
            negativeLabel = negativeLabel,
            onPositive = { onConfirm(input.text?.toString().orEmpty()) }
        )
    }

    fun showMenuPopup(
        context: Context,
        title: String,
        items: List<AppleMenuItem>,
        subtitle: String? = null,
        titleIcon: android.graphics.drawable.Drawable? = null
    ): AppCompatDialog {
        val scaffold = createPopupScaffold(context, title, subtitle, titleIcon = titleIcon)
        val group = cardGroup(context)
        items.forEachIndexed { idx, item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 14), dp(context, 13), dp(context, 14), dp(context, 13))
                setOnClickListener {
                    scaffold.dialog.dismiss()
                    item.onClick()
                }
            }
            if (item.icon != null) {
                row.addView(android.widget.ImageView(context).apply {
                    setImageDrawable(item.icon)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(context, 20), dp(context, 20)).apply {
                        marginEnd = dp(context, 12)
                    }
                })
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(context).apply {
                text = item.title
                textSize = 15f
                setTextColor(
                    when {
                        item.destructive -> COLOR_DESTRUCTIVE
                        item.accentColor != null -> item.accentColor
                        else -> COLOR_TEXT_PRIMARY
                    }
                )
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            })
            if (!item.subtitle.isNullOrBlank()) {
                textCol.addView(TextView(context).apply {
                    text = item.subtitle
                    textSize = 12f
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setPadding(0, dp(context, 2), 0, 0)
                })
            }
            row.addView(textCol)
            if (!item.badge.isNullOrBlank()) {
                row.addView(TextView(context).apply {
                    text = item.badge
                    textSize = 12f
                    setTextColor(COLOR_TEXT_SECONDARY)
                    background = roundedBg(context, COLOR_CARD_ELEVATED, 8f)
                    setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(context, 6) }
                })
            }
            row.addView(TextView(context).apply {
                text = "›"
                textSize = 18f
                setTextColor(COLOR_TEXT_TERTIARY)
            })
            addCardRow(context, group, row, showDivider = idx < items.lastIndex)
        }
        scaffold.body.addView(group)
        scaffold.dialog.show()
        clampPopupMaxHeight(context, scaffold.dialog, scaffold.card)
        return scaffold.dialog
    }

    // -------------------------------------------------------------------------
    // Reusable Apple Music Building Blocks
    // -------------------------------------------------------------------------

    fun sectionHeader(context: Context, title: String, topMarginDp: Int = 14): TextView =
        TextView(context).apply {
            text = title
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            letterSpacing = 0.04f
            setPadding(dp(context, 4), dp(context, topMarginDp), dp(context, 4), dp(context, 6))
        }

    fun cardGroup(context: Context): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(context, COLOR_CARD, 16f, COLOR_BORDER, 1f)
            clipToOutline = true
        }

    fun addCardRow(context: Context, group: LinearLayout, row: View, showDivider: Boolean) {
        group.addView(row)
        if (showDivider) {
            group.addView(View(context).apply {
                setBackgroundColor(COLOR_DIVIDER)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = dp(context, 14)
                }
            })
        }
    }

    fun actionRow(
        context: Context,
        title: String,
        subtitle: String? = null,
        trailingValue: String? = null,
        accentColor: Int? = null,
        showChevron: Boolean = true,
        icon: android.graphics.drawable.Drawable? = null,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(context, 14), dp(context, 13), dp(context, 14), dp(context, 13))
        setOnClickListener { onClick() }

        if (icon != null) {
            addView(android.widget.ImageView(context).apply {
                setImageDrawable(icon)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(context, 20), dp(context, 20)).apply {
                    marginEnd = dp(context, 12)
                }
            })
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            textSize = 15f
            setTextColor(accentColor ?: COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        })
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(COLOR_TEXT_SECONDARY)
                setPadding(0, dp(context, 2), 0, 0)
            })
        }
        addView(textCol)

        if (!trailingValue.isNullOrBlank()) {
            addView(TextView(context).apply {
                text = trailingValue
                textSize = 13f
                setTextColor(COLOR_TEXT_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(context, 8), 0, dp(context, 4), 0)
            })
        }
        if (showChevron) {
            addView(TextView(context).apply {
                text = "›"
                textSize = 18f
                setTextColor(COLOR_TEXT_TERTIARY)
                setPadding(dp(context, 4), 0, 0, 0)
            })
        }
    }

    fun createAppleSwitch(context: Context, checked: Boolean = false): SwitchCompat =
        SwitchCompat(context).apply {
            isChecked = checked
            styleSwitch(this)
        }

    fun styleSwitch(sw: CompoundButton) {
        val trackStates = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        val trackColors = intArrayOf(COLOR_GREEN, 0xFF39393D.toInt())
        val thumbColors = intArrayOf(Color.WHITE, 0xFFE5E5EA.toInt())
        when (sw) {
            is MaterialSwitch -> {
                sw.trackTintList = ColorStateList(trackStates, trackColors)
                sw.thumbTintList = ColorStateList(trackStates, thumbColors)
                sw.trackDecorationTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            }
            is SwitchCompat -> {
                sw.trackTintList = ColorStateList(trackStates, trackColors)
                sw.thumbTintList = ColorStateList(trackStates, thumbColors)
            }
            is Switch -> {
                sw.trackTintList = ColorStateList(trackStates, trackColors)
                sw.thumbTintList = ColorStateList(trackStates, thumbColors)
            }
        }
    }

    fun toggleRow(
        context: Context,
        title: String,
        subtitle: String? = null,
        initialChecked: Boolean,
        onCheckedChange: (Boolean) -> Unit
    ): Pair<LinearLayout, SwitchCompat> {
        val sw = createAppleSwitch(context, initialChecked)
        sw.setOnCheckedChangeListener { _, isChecked -> onCheckedChange(isChecked) }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            setOnClickListener { sw.toggle() }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            textSize = 15f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        })
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(COLOR_TEXT_SECONDARY)
                setPadding(0, dp(context, 2), dp(context, 8), 0)
            })
        }
        row.addView(textCol)
        row.addView(sw)
        return row to sw
    }

    fun inputField(
        context: Context,
        hint: String = "",
        initialText: String = "",
        singleLine: Boolean = true,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        minLines: Int = 1
    ): EditText = EditText(context).apply {
        this.hint = hint
        setText(initialText)
        setSingleLine(singleLine)
        this.inputType = if (singleLine) inputType else (inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        if (!singleLine) {
            this.minLines = minLines
            gravity = Gravity.TOP or Gravity.START
        }
        textSize = 14.5f
        setTextColor(COLOR_TEXT_PRIMARY)
        setHintTextColor(COLOR_TEXT_TERTIARY)
        background = roundedBg(context, COLOR_CARD_ELEVATED, 12f, COLOR_BORDER, 1f)
        setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
    }

    fun primaryButton(context: Context, label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = roundedBg(context, COLOR_ACCENT, 14f)
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            setOnClickListener { onClick() }
        }

    fun secondaryButton(context: Context, label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            background = roundedBg(context, COLOR_CARD_ELEVATED, 14f, COLOR_BORDER, 1f)
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            setOnClickListener { onClick() }
        }

    fun destructiveButton(context: Context, label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_DESTRUCTIVE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = roundedBg(context, COLOR_DESTRUCTIVE_BG, 14f, 0x55FF453A, 1f)
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            setOnClickListener { onClick() }
        }

    // -------------------------------------------------------------------------
    // Recursive Apple Music Restyler for existing XML/Material View trees
    // -------------------------------------------------------------------------

    fun applyAppleThemeToViewTree(root: View) {
        val ctx = root.context
        when (root) {
            is MaterialCardView -> {
                root.setCardBackgroundColor(COLOR_CARD)
                root.strokeColor = COLOR_BORDER
                root.strokeWidth = dp(ctx, 1).coerceAtLeast(1)
                root.radius = dpf(ctx, 16f)
                root.cardElevation = 0f
            }
            is MaterialSwitch -> styleSwitch(root)
            is SwitchCompat -> styleSwitch(root)
            is Switch -> styleSwitch(root)
            is CheckBox -> {
                root.buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
                    intArrayOf(COLOR_ACCENT, COLOR_TEXT_SECONDARY)
                )
            }
            is RadioButton -> {
                root.buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
                    intArrayOf(COLOR_ACCENT, COLOR_TEXT_SECONDARY)
                )
            }
            is SeekBar -> {
                root.progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
                root.thumbTintList = ColorStateList.valueOf(Color.WHITE)
                root.progressBackgroundTintList = ColorStateList.valueOf(COLOR_BORDER)
            }
            is Slider -> {
                root.trackActiveTintList = ColorStateList.valueOf(COLOR_ACCENT)
                root.trackInactiveTintList = ColorStateList.valueOf(COLOR_BORDER)
                root.thumbTintList = ColorStateList.valueOf(Color.WHITE)
                root.haloTintList = ColorStateList.valueOf(COLOR_ACCENT_SOFT)
            }
            is Chip -> {
                root.chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
                    intArrayOf(COLOR_ACCENT_SOFT, COLOR_CARD_ELEVATED)
                )
                root.chipStrokeColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
                    intArrayOf(COLOR_ACCENT, COLOR_BORDER)
                )
                root.chipStrokeWidth = dpf(ctx, 1f)
                root.setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
                        intArrayOf(COLOR_ACCENT, COLOR_TEXT_PRIMARY)
                    )
                )
            }
            is TextInputLayout -> {
                root.boxBackgroundColor = COLOR_CARD_ELEVATED
                root.setBoxStrokeColorStateList(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(-android.R.attr.state_focused)),
                        intArrayOf(COLOR_ACCENT, COLOR_BORDER)
                    )
                )
                root.hintTextColor = ColorStateList.valueOf(COLOR_TEXT_SECONDARY)
                root.defaultHintTextColor = ColorStateList.valueOf(COLOR_TEXT_SECONDARY)
            }
            is MaterialButton -> {
                root.cornerRadius = dp(ctx, 14)
                val bgTint = root.backgroundTintList?.defaultColor ?: Color.TRANSPARENT
                if (bgTint == Color.TRANSPARENT || bgTint == 0) {
                    root.setTextColor(COLOR_ACCENT)
                    if (root.strokeWidth > 0) {
                        root.strokeColor = ColorStateList.valueOf(COLOR_BORDER)
                        root.backgroundTintList = ColorStateList.valueOf(COLOR_CARD_ELEVATED)
                        root.setTextColor(COLOR_TEXT_PRIMARY)
                    }
                } else if (bgTint == 0xFFD0BCFF.toInt() || bgTint == 0xFF4F378B.toInt() || bgTint == 0xFF6750A4.toInt()) {
                    root.backgroundTintList = ColorStateList.valueOf(COLOR_ACCENT)
                    root.setTextColor(Color.WHITE)
                }
            }
            is Button -> {
                // Keep custom styled buttons intact; only retint legacy purple if present
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyAppleThemeToViewTree(root.getChildAt(i))
            }
        }
    }
}


/**
 * MaterialAlertDialogBuilder を Apple Music 風の浮遊ダークポップアップとして表示するラッパー。
 * 既存の複雑なダイアログ（カスタムビュー・リスナー・ボタン制御付き）のロジックを壊さずに
 * 角丸 22dp サーフェス、ヘアライン境界線、Apple Music 配色のボタン・スイッチ・スライダーを適用する。
 */
internal class ApplePopupAlertDialogBuilder(context: Context) :
    com.google.android.material.dialog.MaterialAlertDialogBuilder(
        AppleMusicSettingsUi.wrapContext(context),
        R.style.ThemeOverlay_Kennys_ApplePopup
    ) {

    override fun create(): androidx.appcompat.app.AlertDialog {
        val dialog = super.create()
        dialog.window?.decorView?.post {
            styleDialog(dialog)
        }
        return dialog
    }

    override fun show(): androidx.appcompat.app.AlertDialog {
        val dialog = super.show()
        styleDialog(dialog)
        dialog.window?.decorView?.post { styleDialog(dialog) }
        return dialog
    }

    private fun styleDialog(dialog: androidx.appcompat.app.AlertDialog) {
        val ctx = dialog.context
        dialog.window?.apply {
            setBackgroundDrawable(
                AppleMusicSettingsUi.roundedBg(
                    ctx,
                    AppleMusicSettingsUi.COLOR_SURFACE,
                    22f,
                    AppleMusicSettingsUi.COLOR_BORDER,
                    1f
                )
            )
            setDimAmount(0.68f)
        }
        dialog.window?.decorView?.let { AppleMusicSettingsUi.applyAppleThemeToViewTree(it) }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            ?.setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
            ?.setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
            ?.setTextColor(AppleMusicSettingsUi.COLOR_BLUE)
    }
}
