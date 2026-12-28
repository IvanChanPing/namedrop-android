/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.content.Context
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.nfc.TapService
import dev.bluehouse.bada.nfc.NfcLinkHolder

/**
 * An iPhone that touches this phone first tries to read an ordinary NFC tag, and stops there if it gets one. While the
 * iPhone tap is on, the app's tag service therefore turns such reads away until the iPhone moves on to the swap.
 * DapTap's engine tells iPhones from Android phones, which still get the tag. A pairing link on screen always wins.
 */
internal object IphoneTagGate {
    fun turnsAway(context: Context): Boolean {
        val engine = (context.applicationContext as? DapTapApp)?.engine ?: return false
        TapService.tagSession(true)
        val away = NfcLinkHolder.currentUrl.isNullOrBlank() && engine.refuseNdef(daptapReader = false)
        if (away) engine.onNdefRefused()
        return away
    }

    fun readerLeft(context: Context) {
        TapService.tagSession(false)
        (context.applicationContext as? DapTapApp)?.engine?.onDeactivated()
    }
}
