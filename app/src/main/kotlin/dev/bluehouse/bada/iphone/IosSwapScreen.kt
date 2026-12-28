/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.WindowManager
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.core.ContactCard
import com.namedrop.ui.NameDropUi
import com.namedrop.ui.NameDropView
import dev.bluehouse.bada.R
import kotlinx.coroutines.CompletableDeferred
import com.namedrop.ui.ContactCard as Poster

/** The "iOS animation" switch in Settings. Off unless the user turns it on. */
internal object IosAnimationPreference {
    private const val PREFS_NAME = "iphone_tap"
    private const val KEY = "ios_animation"

    fun isOn(context: Context): Boolean = prefs(context).getBoolean(KEY, false)

    fun set(
        context: Context,
        on: Boolean,
    ) = prefs(context).edit().putBoolean(KEY, on).apply()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

/**
 * A contact swap shown the way iPhones show it: the glow from the first touch, then the contact poster. Takes the place
 * of [QuickShareCover] and of the "save contact" dialog. The drawing is namedrop-re-public's [NameDropView]; this class
 * hosts it in a window over everything, because Quick Share has to be open underneath during the swap.
 *
 * Main thread only.
 */
internal class IosSwapScreen(
    private val app: DapTapApp,
) : NameDropUi.Listener {
    private val windows = app.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val view by lazy { NameDropView(app).also { it.setListener(this) } }
    private val giveUp = Runnable { if (attached && !covering) view.onBumpFizzled() }
    private var attached = false

    /** Quick Share is open underneath, so the window has to stay. */
    var covering = false
        private set

    /** Set while their poster is up: true once the user taps Save, false for Done. */
    var choice: CompletableDeferred<Boolean>? = null
        private set

    /** An iPhone touched us at [touchedAt] (uptime): start the glow. It sinks back if no swap follows. */
    fun begin(
        activity: Activity,
        ours: ContactCard,
        touchedAt: Long,
    ): Boolean {
        if (attached && choice == null) {
            view.onBumpContinued()
            return true
        }
        remove()
        choice = null
        val added = runCatching { windows.addView(view, windowParams()) }
        added.exceptionOrNull()?.let { Log.w(TAG, "could not show the iOS animation", it) }
        if (added.isFailure) return false
        attached = true
        view.background = null
        view.onBumpStarted(null, ours.toPoster(null), touchedAt)
        copyScreen(activity)
        main.postDelayed(giveUp, GIVE_UP_MS)
        return true
    }

    /** The phones have agreed on a swap and Quick Share is about to open: hide it from here on. */
    fun cover(
        activity: Activity,
        ours: ContactCard,
        now: Long,
    ): Boolean {
        if (!begin(activity, ours, now)) return false
        covering = true
        // Normally hidden behind the picture of our own screen; without that picture, Quick Share must still not show.
        view.setBackgroundColor(Color.BLACK)
        view.onHandshakeComplete()
        view.onWaiting()
        return true
    }

    fun received(
        theirs: ContactCard,
        photo: ByteArray?,
    ) {
        choice = CompletableDeferred()
        view.onCardReceived(theirs.toPoster(photo?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }))
    }

    /** Our own screen is back underneath. Their poster stays until the user has chosen. */
    fun uncover() {
        if (!covering) return
        covering = false
        view.background = null
        if (choice?.isCompleted != false) view.dismiss()
    }

    /** The user went elsewhere: do not stay on top of other apps. The normal dialog offers the card when they return. */
    fun leave() {
        if (covering) return
        if (choice?.isCompleted == false) choice = null
        remove()
    }

    fun clearChoice() {
        choice = null
    }

    // The poster never offers Share / Receive Only: touching an iPhone with Name Card on already means "share".
    override fun onShare() = Unit

    override fun onReceiveOnly() = Unit

    override fun onCancel() = app.engine.cancelAppleLink()

    override fun onSave() = choose(true)

    override fun onDone() = choose(false)

    override fun onDismissed() = remove()

    private fun choose(save: Boolean) {
        choice?.complete(save)
        // Our card may still be on its way, with Quick Share open underneath; uncover() closes the poster then.
        if (covering) view.onFinished(app.getString(R.string.iphone_swap_received_body)) else view.dismiss()
    }

    private fun remove() {
        main.removeCallbacks(giveUp)
        if (attached) runCatching { windows.removeViewImmediate(view) }
        attached = false
        covering = false
    }

    /** The glow bends a picture of our own screen; until it arrives the glow runs over the live screen. */
    private fun copyScreen(activity: Activity) {
        val screen = activity.window.decorView
        if (screen.width == 0 || screen.height == 0) return
        val picture = Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888)
        runCatching {
            PixelCopy.request(activity.window, picture, { result ->
                if (result == PixelCopy.SUCCESS && attached) view.updateStill(picture)
            }, main)
        }.onFailure { Log.w(TAG, "no picture of our screen for the iOS animation", it) }
    }

    private fun windowParams() =
        WindowManager
            .LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                windowAnimations = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
            }

    private fun ContactCard.toPoster(photo: Bitmap?) = Poster(name, phone.ifBlank { email }.ifBlank { null }, photo)

    private companion object {
        const val TAG = "IosSwapScreen"

        /** Longer than a handshake takes, so the glow only sinks when the iPhone really left. */
        const val GIVE_UP_MS = 5_000L
    }
}
