/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.app.Activity
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.bluehouse.bada.R

/** The text, progress bar and buttons of `view_iphone_send_card`, used by the screen and by the cover alike. */
internal class IphoneSendCard(
    root: View,
) {
    private val title: TextView = root.findViewById(R.id.iphone_send_title)
    private val body: TextView = root.findViewById(R.id.iphone_send_body)
    private val progress: LinearProgressIndicator = root.findViewById(R.id.iphone_send_progress)
    private val action: Button = root.findViewById(R.id.iphone_send_action)
    val close: Button = root.findViewById(R.id.iphone_send_close)

    fun show(
        titleRes: Int,
        bodyRes: Int,
        actionRes: Int? = null,
        onAction: () -> Unit = {},
    ) {
        title.setText(titleRes)
        body.setText(bodyRes)
        action.isVisible = actionRes != null
        actionRes?.let(action::setText)
        action.setOnClickListener { onAction() }
        progress.isVisible = false
        close.setText(android.R.string.cancel)
    }

    fun setBody(text: String) {
        body.text = text
    }

    fun show(state: IphoneSendState) {
        when (state) {
            IphoneSendState.Connecting -> {
                show(R.string.iphone_send_connecting_title, R.string.iphone_send_connecting_body)
                showProgress(null)
            }
            IphoneSendState.WaitingForAccept -> {
                show(R.string.iphone_send_waiting_title, R.string.iphone_send_waiting_body)
                showProgress(null)
            }
            is IphoneSendState.Sending -> {
                show(R.string.iphone_send_sending_title, R.string.iphone_send_sending_body)
                showProgress(state.percent)
            }
            IphoneSendState.Swapping -> {
                show(R.string.iphone_swap_title, R.string.iphone_swap_body)
                showProgress(null)
            }
            IphoneSendState.CardReceived -> {
                show(R.string.iphone_swap_received_title, R.string.iphone_swap_received_body)
                showProgress(null)
            }
            IphoneSendState.Cancelled -> show(R.string.send_phase_cancelled, R.string.iphone_send_failed_interrupted)
            IphoneSendState.Sent -> show(R.string.iphone_send_sent_title, R.string.iphone_send_sent_body)
            is IphoneSendState.Failed ->
                show(R.string.iphone_send_failed_title, state.reason.message())
        }
        if (state is IphoneSendState.Sent) close.setText(R.string.iphone_done)
    }

    private fun showProgress(percent: Int?) {
        // The indicator refuses to turn indeterminate while it is visible.
        if (progress.isIndeterminate != (percent == null)) {
            progress.isVisible = false
            progress.isIndeterminate = percent == null
        }
        percent?.let { progress.progress = it }
        progress.isVisible = true
    }
}

internal fun IphoneSendState.Reason.message(): Int =
    when (this) {
        IphoneSendState.Reason.NO_LINK -> R.string.iphone_send_failed_no_link
        IphoneSendState.Reason.NOT_FOUND -> R.string.iphone_send_failed_not_found
        IphoneSendState.Reason.DECLINED -> R.string.iphone_send_failed_declined
        IphoneSendState.Reason.INTERRUPTED -> R.string.iphone_send_failed_interrupted
    }

/**
 * Bada's sheet over Quick Share, which has to be on screen for the Apple link to exist. The backdrop is opaque on
 * purpose: Quick Share fills the screen, so a see-through sheet would show it. Needs "Display over other apps".
 */
internal class QuickShareCover(
    private val activity: Activity,
    private val onClose: () -> Unit,
) {
    private val windows = activity.applicationContext.getSystemService(WindowManager::class.java)
    private var view: View? = null
    private var card: IphoneSendCard? = null

    fun show(state: IphoneSendState): Boolean {
        val root = activity.layoutInflater.inflate(R.layout.overlay_iphone_send, null)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
            insets
        }
        val params =
            WindowManager
                .LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE,
                ).apply {
                    gravity = Gravity.BOTTOM
                    windowAnimations = 0
                }
        return runCatching { windows.addView(root, params) }
            .onSuccess {
                view = root
                card = IphoneSendCard(root).also { it.close.setOnClickListener { onClose() } }
                update(state)
            }.isSuccess
    }

    fun update(state: IphoneSendState) {
        card?.show(state)
    }

    fun hide() {
        view?.let { runCatching { windows.removeViewImmediate(it) } }
        view = null
        card = null
    }
}
