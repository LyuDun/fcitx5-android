/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.imageResource
import java.util.Locale

class VoiceBarUi(
    override val ctx: Context,
    private val theme: Theme
) : Ui {

    private val disableAnimation by AppPrefs.getInstance().advanced.disableAnimation
    private var micPulseAnimator: ObjectAnimator? = null

    private val barMultipliers = floatArrayOf(0.42f, 0.72f, 1.0f, 0.88f, 0.62f, 0.38f)

    private val micIcon = imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageResource = R.drawable.ic_baseline_keyboard_voice_24
        imageTintList = ColorStateList.valueOf(theme.genericActiveBackgroundColor)
    }

    private val waveformBars = List(barMultipliers.size) { index ->
        view(::View) {
            background = GradientDrawable().apply {
                cornerRadius = ctx.dp(2).toFloat()
                setColor(theme.genericActiveBackgroundColor)
            }
            alpha = if (index in 1..4) 0.9f else 0.6f
        }
    }

    private val waveformContainer = horizontalLayout {
        gravity = android.view.Gravity.CENTER_VERTICAL
        waveformBars.forEachIndexed { idx, bar ->
            add(bar, LinearLayout.LayoutParams(ctx.dp(3), ctx.dp(6)).apply {
                if (idx > 0) marginStart = ctx.dp(3)
            })
        }
    }

    val statusLabel = textView {
        isSingleLine = true
        textSize = 13f
        setTextColor(theme.candidateTextColor)
        text = ctx.getString(R.string.voice_bar_listening)
    }

    private val timerLabel = textView {
        isSingleLine = true
        textSize = 12f
        fontFeatureSettings = "tnum"
        setTextColor(theme.candidateCommentColor)
        text = "00:00"
    }

    val cancelButton = ToolButton(ctx, R.drawable.ic_baseline_delete_24, theme).apply {
        contentDescription = ctx.getString(R.string.voice_bar_cancel)
    }

    val confirmButton = ToolButton(ctx, R.drawable.ic_baseline_check_24, theme).apply {
        contentDescription = ctx.getString(R.string.voice_bar_done)
        image.imageTintList = ColorStateList.valueOf(theme.genericActiveBackgroundColor)
    }

    override val root = constraintLayout {
        visibility = View.GONE
        backgroundColor = Color.TRANSPARENT
        val btnSize = ctx.dp(40)
        add(micIcon, lParams(ctx.dp(20), ctx.dp(20)) {
            startOfParent(ctx.dp(12))
            centerVertically()
        })
        add(waveformContainer, lParams(wrapContent, ctx.dp(22)) {
            after(micIcon, ctx.dp(10))
            centerVertically()
        })
        add(timerLabel, lParams(wrapContent, wrapContent) {
            after(waveformContainer, ctx.dp(10))
            centerVertically()
        })
        add(statusLabel, lParams(matchConstraints, wrapContent) {
            after(timerLabel, ctx.dp(8))
            before(cancelButton, ctx.dp(4))
            centerVertically()
        })
        add(cancelButton, lParams(btnSize, btnSize) {
            before(confirmButton)
            centerVertically()
        })
        add(confirmButton, lParams(btnSize, btnSize) {
            endOfParent()
            centerVertically()
        })
    }

    fun showListening(modelTitle: String) {
        root.visibility = View.VISIBLE
        waveformContainer.visibility = View.VISIBLE
        timerLabel.visibility = View.VISIBLE
        confirmButton.isEnabled = true
        confirmButton.alpha = 1f
        timerLabel.text = "00:00"
        statusLabel.text = modelTitle
        statusLabel.setTextColor(theme.candidateCommentColor)
        updateAmplitude(0f)
        startMicPulse()
    }

    fun showTranscribing() {
        stopMicPulse()
        micIcon.alpha = 0.65f
        waveformContainer.visibility = View.GONE
        timerLabel.visibility = View.GONE
        confirmButton.isEnabled = false
        confirmButton.alpha = 0.35f
        statusLabel.text = ctx.getString(R.string.voice_bar_transcribing)
        statusLabel.setTextColor(theme.candidateTextColor)
    }

    fun hide() {
        stopMicPulse()
        micIcon.alpha = 1f
        root.visibility = View.GONE
    }

    fun updateElapsed(elapsedMs: Long) {
        val totalSeconds = (elapsedMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        timerLabel.text = String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    fun updateAmplitude(normalized: Float) {
        val clamped = normalized.coerceIn(0f, 1f)
        val minPx = ctx.dp(4)
        val maxSpanPx = ctx.dp(14)
        waveformBars.forEachIndexed { idx, bar ->
            val factor = barMultipliers[idx]
            val targetH = minPx + (maxSpanPx * clamped * factor).toInt()
            val lp = bar.layoutParams
            if (lp.height != targetH) {
                lp.height = targetH
                bar.layoutParams = lp
            }
        }
    }

    private fun startMicPulse() {
        if (disableAnimation) {
            micIcon.alpha = 1f
            return
        }
        if (micPulseAnimator?.isRunning == true) return
        micPulseAnimator = ObjectAnimator.ofFloat(micIcon, View.ALPHA, 1f, 0.35f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopMicPulse() {
        micPulseAnimator?.cancel()
        micPulseAnimator = null
    }
}
