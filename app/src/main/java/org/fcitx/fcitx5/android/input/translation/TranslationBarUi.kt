/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.translation

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.ImageView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.translation.TranslationDisplayMode
import org.fcitx.fcitx5.android.data.translation.TranslationTriggerMode
import org.fcitx.fcitx5.android.utils.borderlessRippleDrawable
import org.fcitx.fcitx5.android.utils.circlePressHighlightDrawable
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.imageResource
import kotlin.math.max

class TranslationBarUi(
    override val ctx: Context,
    private val theme: Theme
) : Ui {

    sealed interface State {
        data object Unconfigured : State
        data object Ready : State
        data object Sensitive : State
        data object Translating : State
        data class Translated(val source: String, val translated: String) : State
        data class Replaced(val translated: String) : State
        data class Error(val message: String, val isAuthError: Boolean) : State
    }

    private val disableAnimation by AppPrefs.getInstance().advanced.disableAnimation
    private val keyBorder by ThemeManager.prefs.keyBorder

    private var pulseAnimator: ObjectAnimator? = null
    private var copiedResetRunnable: Runnable? = null

    val badgeView = textView {
        text = "EN"
        textSize = 10f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        letterSpacing = 0.06f
        setTextColor(theme.altKeyTextColor)
        setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
        background = GradientDrawable().apply {
            cornerRadius = ctx.dp(5).toFloat()
            setColor(theme.keyPressHighlightColor)
        }
        isSingleLine = true
    }

    val textView = textView {
        isSingleLine = true
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textSize = 13f
        setTextColor(theme.candidateCommentColor)
        setPadding(0, 0, ctx.dp(6), 0)
    }

    val scrollView = view(::HorizontalScrollView) {
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(ctx.dp(16))
        overScrollMode = View.OVER_SCROLL_NEVER
        isFillViewport = true
        add(textView, lParams(wrapContent, matchParent))
    }

    private val actionIcon = imageView {
        isClickable = false
        isFocusable = false
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageResource = R.drawable.ic_baseline_settings_24
        imageTintList = ColorStateList.valueOf(theme.altKeyTextColor)
    }

    private val actionRipple by lazy {
        if (disableAnimation) {
            circlePressHighlightDrawable(theme.keyPressHighlightColor)
        } else {
            borderlessRippleDrawable(theme.keyPressHighlightColor, ctx.dp(14))
        }
    }

    private val textRipple by lazy {
        rippleDrawable(theme.keyPressHighlightColor)
    }

    val actionButton = frameLayout {
        val iconSize = ctx.dp(15)
        add(actionIcon, lParams(iconSize, iconSize, gravityCenter))
        background = actionRipple
        visibility = View.GONE
    }

    private val divider = view(::View) {
        backgroundColor = theme.dividerColor
    }

    override val root = constraintLayout {
        minHeight = ctx.dp(HEIGHT)
        backgroundColor = if (keyBorder) Color.TRANSPARENT else theme.barColor
        layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            ctx.dp(HEIGHT)
        )
        add(badgeView, lParams(wrapContent, wrapContent) {
            startOfParent(ctx.dp(10))
            topOfParent()
            above(divider)
        })
        add(actionButton, lParams(ctx.dp(28), ctx.dp(28)) {
            endOfParent(ctx.dp(6))
            topOfParent()
            above(divider)
        })
        add(scrollView, lParams(matchConstraints, matchConstraints) {
            after(badgeView, ctx.dp(8))
            before(actionButton, ctx.dp(4))
            topOfParent()
            above(divider)
        })
        add(divider, lParams(matchConstraints, max(1, ctx.dp(1) / 2)) {
            startOfParent(ctx.dp(12))
            endOfParent(ctx.dp(12))
            bottomOfParent()
        })
    }

    fun render(
        state: State,
        displayMode: TranslationDisplayMode,
        triggerMode: TranslationTriggerMode,
        tapToReplace: Boolean,
        keepDisplayedTranslation: Boolean
    ) {
        cancelCopiedFeedback()
        val textTappable = state is State.Unconfigured ||
            state is State.Error ||
            (state is State.Ready && triggerMode == TranslationTriggerMode.ManualOrSend) ||
            (state is State.Translated && tapToReplace)
        textView.isClickable = textTappable
        textView.background = if (textTappable) textRipple else null
        when (state) {
            State.Unconfigured -> {
                stopLoadingPulse()
                badgeView.alpha = 0.75f
                textView.animate().cancel()
                textView.alpha = 0.85f
                textView.textSize = 12f
                textView.setTextColor(theme.candidateCommentColor)
                textView.text = ctx.getString(R.string.translation_bar_unconfigured)
                showActionIcon(R.drawable.ic_baseline_settings_24, 0.65f, theme.altKeyTextColor)
                actionButton.contentDescription = ctx.getString(R.string.bilingual_translation)
            }
            State.Ready -> {
                stopLoadingPulse()
                badgeView.alpha = 0.6f
                textView.animate().cancel()
                textView.alpha = 0.55f
                textView.textSize = 12f
                textView.setTextColor(theme.candidateCommentColor)
                textView.text = if (triggerMode == TranslationTriggerMode.ManualOrSend) {
                    ctx.getString(R.string.translation_bar_ready_manual)
                } else {
                    ctx.getString(R.string.translation_bar_ready)
                }
                showActionIcon(R.drawable.ic_baseline_language_24, 0.45f, theme.altKeyTextColor)
                actionButton.contentDescription = ctx.getString(R.string.translation_manual_trigger)
            }
            State.Sensitive -> {
                stopLoadingPulse()
                badgeView.alpha = 0.45f
                textView.animate().cancel()
                textView.alpha = 0.45f
                textView.textSize = 12f
                textView.setTextColor(theme.candidateCommentColor)
                textView.text = ctx.getString(R.string.translation_bar_sensitive)
                actionButton.visibility = View.GONE
            }
            State.Translating -> {
                startLoadingPulse()
                textView.animate().cancel()
                if (keepDisplayedTranslation) {
                    if (!disableAnimation) {
                        textView.animate().alpha(0.5f).setDuration(120L).start()
                    } else {
                        textView.alpha = 0.5f
                    }
                } else {
                    textView.alpha = 0.55f
                    textView.textSize = 12f
                    textView.setTextColor(theme.candidateCommentColor)
                    textView.text = ctx.getString(R.string.translation_bar_translating)
                    actionButton.visibility = View.GONE
                }
            }
            is State.Translated -> {
                stopLoadingPulse()
                badgeView.alpha = 1f
                textView.textSize = 13f
                textView.setTextColor(theme.candidateTextColor)
                textView.text = formatTranslation(state.source, state.translated, displayMode)
                scrollView.scrollTo(0, 0)
                textView.animate().cancel()
                if (!disableAnimation) {
                    textView.alpha = 0.45f
                    textView.animate().alpha(1f).setDuration(160L).start()
                } else {
                    textView.alpha = 1f
                }
                showActionIcon(R.drawable.ic_baseline_content_copy_24, 0.55f, theme.altKeyTextColor)
                actionButton.contentDescription = ctx.getString(R.string.translation_copy)
            }
            is State.Replaced -> {
                stopLoadingPulse()
                badgeView.alpha = 1f
                textView.animate().cancel()
                textView.alpha = 0.8f
                textView.textSize = 12f
                textView.setTextColor(theme.candidateCommentColor)
                textView.text = ctx.getString(R.string.translation_bar_replaced, state.translated)
                scrollView.scrollTo(0, 0)
                showActionIcon(R.drawable.ic_baseline_check_24, 1f, theme.genericActiveBackgroundColor)
                actionButton.contentDescription = ctx.getString(R.string.translation_tap_to_replace)
            }
            is State.Error -> {
                stopLoadingPulse()
                badgeView.alpha = 0.7f
                textView.animate().cancel()
                textView.alpha = 0.8f
                textView.textSize = 12f
                textView.setTextColor(theme.candidateCommentColor)
                textView.text = if (state.isAuthError) {
                    ctx.getString(R.string.translation_bar_auth_error)
                } else {
                    ctx.getString(R.string.translation_bar_error, state.message)
                }
                scrollView.scrollTo(0, 0)
                val icon = if (state.isAuthError) {
                    R.drawable.ic_baseline_settings_24
                } else {
                    R.drawable.ic_baseline_sync_24
                }
                showActionIcon(icon, 0.65f, theme.altKeyTextColor)
                actionButton.contentDescription = ctx.getString(R.string.bilingual_translation)
            }
        }
    }

    fun showCopiedFeedback() {
        cancelCopiedFeedback()
        showActionIcon(R.drawable.ic_baseline_check_24, 1f, theme.genericActiveBackgroundColor)
        val runnable = Runnable {
            showActionIcon(R.drawable.ic_baseline_content_copy_24, 0.55f, theme.altKeyTextColor)
            copiedResetRunnable = null
        }
        copiedResetRunnable = runnable
        actionButton.postDelayed(runnable, 1200L)
    }

    fun dispose() {
        stopLoadingPulse()
        cancelCopiedFeedback()
        textView.animate().cancel()
    }

    private fun showActionIcon(iconRes: Int, iconAlpha: Float, tint: Int) {
        actionIcon.imageResource = iconRes
        actionIcon.imageTintList = ColorStateList.valueOf(tint)
        actionIcon.alpha = iconAlpha
        actionButton.visibility = View.VISIBLE
    }

    private fun cancelCopiedFeedback() {
        copiedResetRunnable?.let {
            actionButton.removeCallbacks(it)
            copiedResetRunnable = null
        }
    }

    private fun startLoadingPulse() {
        if (disableAnimation) {
            badgeView.alpha = 0.55f
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ObjectAnimator.ofFloat(badgeView, View.ALPHA, 1f, 0.35f).apply {
            duration = 550L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopLoadingPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    private fun formatTranslation(
        source: String,
        translated: String,
        displayMode: TranslationDisplayMode
    ): CharSequence {
        if (displayMode == TranslationDisplayMode.EnglishOnly) {
            return translated
        }
        return SpannableStringBuilder().apply {
            val sourceEnd = source.length
            append(source)
            setSpan(
                ForegroundColorSpan(theme.candidateCommentColor),
                0,
                sourceEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            setSpan(
                AbsoluteSizeSpan(12, true),
                0,
                sourceEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val sepStart = length
            append("  ·  ")
            setSpan(
                ForegroundColorSpan(theme.candidateCommentColor),
                sepStart,
                length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            append(translated)
        }
    }

    companion object {
        const val HEIGHT = 30
    }
}
