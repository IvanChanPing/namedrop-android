/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.content.Intent
import android.nfc.Tag
import android.view.Choreographer
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.share.QuickShare
import dev.bluehouse.bada.protocol.connection.FileSource
import dev.bluehouse.bada.service.receiver.AdvertisedDeviceNames
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Lets the send sheet send to an iPhone: touch one while the sheet is open and it gets an AirDrop request for [files].
 *
 * The iPhone link, leave to send on it, opening Quick Share and the foreground service are DapTap's (:daptap). The
 * upload is :airdrop-protocol, because DapTap only swaps contact cards. Not yet run on a real iPhone.
 *
 * [onState] is called on the main thread, first with [IphoneSendState.Connecting] when an iPhone was touched. Tags that
 * are not an iPhone go to [otherTag], so tapping Android phones keeps working.
 */
internal class IphoneShare(
    private val activity: AppCompatActivity,
    private val files: () -> List<FileSource>,
    private val otherTag: (Tag) -> Unit,
    private val onState: (IphoneSendState) -> Unit,
) {
    private val app = activity.application as DapTapApp
    private var sender: IphoneSender? = null
    private var cover: QuickShareCover? = null
    private var linkRaised = false

    /** An iPhone was touched: this sheet now belongs to it, whatever comes of the send. */
    private var touched = false

    var job: Job? = null
        private set

    /** Starts looking for an iPhone. False when that is not possible and the caller should use NFC as usual. */
    fun listen(): Boolean {
        if (touched || job?.isActive == true) return true
        // AirDrop announces exact sizes up front, so files that do not know theirs cannot be offered.
        val toSend = files()
        if (toSend.isEmpty() || toSend.any { it.size <= 0 } || !IphoneSupport.isReady(app)) return false
        val run =
            IphoneSender(
                activity = activity,
                files = toSend,
                senderName = AdvertisedDeviceNames.resolve(activity),
                otherTag = otherTag,
                raiseLink = ::openQuickShareUnderCover,
                onState = { state -> activity.runOnUiThread { show(state) } },
            )
        sender = run
        job =
            activity.lifecycleScope.launch {
                val result = run.run()
                show(result)
                returnFromQuickShare()
            }
        return true
    }

    /** Stops looking. A send that has begun carries on. */
    fun stopListening() {
        if (!touched) job?.cancel()
    }

    /** Call from `onResume`: takes the cover down once the sheet has drawn a frame, as DapTap does. */
    fun onResume() {
        if (cover == null) return
        activity.window.decorView.post {
            val frames = Choreographer.getInstance()
            frames.postFrameCallback { frames.postFrameCallback { uncover() } }
        }
    }

    fun onDestroy() {
        cover?.hide()
        cover = null
        if (touched && job?.isActive == true) sender?.cancel()
        releaseLink()
    }

    private fun show(state: IphoneSendState) {
        touched = true
        cover?.update(state)
        onState(state)
    }

    /** Only Quick Share brings the iPhone link up, and only while it is on screen. It gets a contact card, never the files. */
    private fun openQuickShareUnderCover(): Boolean {
        val over = QuickShareCover(activity, ::cancelOnCover)
        if (!over.show(IphoneSendState.Connecting)) return false
        cover = over
        linkRaised = true
        app.sendingFiles = true
        app.engine.onSwapActive?.invoke(true) // DapTap's foreground service: One UI freezes apps behind Quick Share
        return QuickShare.launch(activity, app.prefs.card.value, null)
    }

    private fun cancelOnCover() {
        sender?.cancel()
        job?.cancel()
        show(IphoneSendState.Cancelled)
        returnFromQuickShare()
    }

    /** Brings the sheet forward under the cover; [onResume] then takes the cover down. */
    private fun returnFromQuickShare() {
        releaseLink()
        if (cover == null) return
        activity.startActivity(
            Intent(activity, activity.javaClass)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION),
        )
        activity.window.decorView.postDelayed(::uncover, UNCOVER_FALLBACK_MS)
    }

    private fun uncover() {
        if (linkRaised) return
        cover?.hide()
        cover = null
    }

    private fun releaseLink() {
        if (!linkRaised) return
        linkRaised = false
        app.engine.onSwapActive?.invoke(false)
        app.sendingFiles = false
    }

    private companion object {
        /** DapTap's value: the cover comes off this long after coming back, if no frame was reported. */
        const val UNCOVER_FALLBACK_MS = 700L
    }
}
