/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.app.ActivityOptions
import android.content.Intent
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.appcompat.app.AppCompatActivity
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

    override fun touch() {
        screen.get()?.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    override fun received() {
        screen.get()?.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    override fun appInForeground(): Boolean = app.startedActivities > 0

    override fun prepareQuickShare(
        card: ContactCard,
        photo: ByteArray?,
    ) = QuickShare.prepare(app, card, photo)

    override fun launchQuickShare(
        card: ContactCard,
        photo: ByteArray?,
    ): Boolean = QuickShare.launch(app, card, photo)

    override fun coverAppleLink(on: Boolean): Boolean {
        cover?.hide()
        cover = null
        val activity = screen.get()
        if (!on || activity == null || !Settings.canDrawOverlays(app)) return false
        val over = QuickShareCover(activity) { app.engine.cancelAppleLink() }
        if (!over.show(IphoneSendState.Swapping)) return false
        cover = over
        return true
    }

    override fun coverCard(
        person: Person,
        photo: ByteArray?,
    ): Boolean {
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

    companion object {
        /** The screen a swap starts from; it lends the cover its theme. */
        private var screen = WeakReference<AppCompatActivity>(null)

        fun startFrom(activity: AppCompatActivity) {
            screen = WeakReference(activity)
        }
    }
}
