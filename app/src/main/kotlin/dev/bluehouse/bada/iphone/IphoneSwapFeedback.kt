/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.app.ActivityOptions
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.Notifications
import com.keshav.daptap.core.ContactCard
import com.keshav.daptap.data.Person
import com.keshav.daptap.share.QuickShare
import com.keshav.daptap.tap.TapEngine
import java.lang.ref.WeakReference

/** What a contact swap with an iPhone looks and feels like in this app. DapTap's engine decides when. */
internal class IphoneSwapFeedback(
    private val app: DapTapApp,
) : TapEngine.Feedback {
    private var cover: QuickShareCover? = null
    private val iosSwap = IosSwapScreen(app).also { iosScreen = it }

    override fun touch() {
        screen.get()?.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    override fun received() {
        screen.get()?.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    /** Only the screen that offers received cards counts; with anything else in front, a card needs a notification. */
    override fun appInForeground(): Boolean = screen.get()?.lifecycle?.currentState == Lifecycle.State.RESUMED

    override fun prepareQuickShare(
        card: ContactCard,
        photo: ByteArray?,
    ) {
        // The engine calls this once per iPhone touch, on a background thread.
        val touchedAt = SystemClock.uptimeMillis()
        Handler(Looper.getMainLooper()).post {
            val activity = screen.get()
            if (activity != null && appInForeground() && iosAnimationWanted()) iosSwap.begin(activity, card, touchedAt)
        }
        QuickShare.prepare(app, card, photo)
    }

    override fun launchQuickShare(
        card: ContactCard,
        photo: ByteArray?,
    ): Boolean = QuickShare.launch(app, card, photo)

    override fun coverAppleLink(on: Boolean): Boolean {
        cover?.hide()
        cover = null
        if (!on) iosSwap.uncover()
        val activity = screen.get()
        if (!on || activity == null || !Settings.canDrawOverlays(app)) return false
        if (iosAnimationWanted() && iosSwap.cover(activity, app.prefs.card.value, SystemClock.uptimeMillis())) return true
        val over = QuickShareCover(activity) { app.engine.cancelAppleLink() }
        if (!over.show(IphoneSendState.Swapping)) return false
        cover = over
        return true
    }

    override fun coverCard(
        person: Person,
        photo: ByteArray?,
    ): Boolean {
        if (iosSwap.covering) {
            iosSwap.received(person.card, photo)
            return true
        }
        val over = cover ?: return false
        over.update(IphoneSendState.CardReceived)
        return true
    }

    /** No window animation: it would run under the cover and only delay our first frame. */
    override fun bringAppForward() {
        runCatching {
            app.startActivity(
                Intent(app, app.homeScreen).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION,
                ),
                ActivityOptions.makeCustomAnimation(app, 0, 0).toBundle(),
            )
        }
    }

    override fun notifyIncoming(person: Person) = Notifications.incoming(app, person)

    private fun iosAnimationWanted() = IosAnimationPreference.isOn(app) && Settings.canDrawOverlays(app)

    companion object {
        /** The screen a swap starts from; it lends the cover its theme. */
        private var screen = WeakReference<AppCompatActivity>(null)

        fun startFrom(activity: AppCompatActivity) {
            screen = WeakReference(activity)
        }

        private var iosScreen: IosSwapScreen? = null

        fun onScreenLeft() {
            iosScreen?.leave()
        }

        /** With the iOS animation: whether the user tapped Save on the poster. Null when no poster showed the card. */
        suspend fun posterChoice(): Boolean? {
            val save = iosScreen?.choice?.await()
            iosScreen?.clearChoice()
            return save
        }
    }
}
