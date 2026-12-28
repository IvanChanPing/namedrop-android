/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.nfc.NfcAdapter
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.Notifications
import com.keshav.daptap.applink.AppleLink
import com.keshav.daptap.nfc.NameDropBeacon
import com.keshav.daptap.share.QuickShare
import dev.bluehouse.bada.R

/** What this phone still needs before it can tap iPhones, in the order the user should fix it. One-time setup. */
internal enum class IphoneSetup(
    val title: Int,
    val body: Int,
    val action: Int? = null,
) {
    /** No amount of setup helps: Android, the NFC chip or Quick Share lacks something. */
    UNSUPPORTED(R.string.iphone_unsupported_title, R.string.iphone_unsupported_body),
    NFC_OFF(R.string.iphone_nfc_title, R.string.iphone_nfc_body, R.string.iphone_open_settings),
    OVERLAY(R.string.iphone_overlay_title, R.string.iphone_overlay_body, R.string.iphone_open_settings),

    /** The pairing code is typed into a notification. */
    NOTIFICATIONS(R.string.iphone_notifications_title, R.string.iphone_notifications_body, R.string.iphone_open_settings),
    WIFI(R.string.iphone_wifi_title, R.string.iphone_wifi_body, R.string.iphone_open_settings),
    DEVELOPER(R.string.iphone_developer_title, R.string.iphone_developer_body, R.string.iphone_open_settings),
    WIRELESS(R.string.iphone_wireless_title, R.string.iphone_wireless_body, R.string.iphone_open_settings),
    PAIR(R.string.iphone_pair_title, R.string.iphone_pair_body, R.string.iphone_open_settings),
    STARTING(R.string.iphone_starting_title, R.string.iphone_starting_body),
    READY(R.string.iphone_ready_title, R.string.iphone_ready_body),
    ;

    /** The Settings page for this step. The highlight key is what DapTap uses to scroll to the right row. */
    fun settingsPage(packageName: String): Intent? =
        when (this) {
            NFC_OFF -> Intent(Settings.ACTION_NFC_SETTINGS)
            OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri())
            NOTIFICATIONS ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            WIFI -> Intent(Settings.ACTION_WIFI_SETTINGS)
            DEVELOPER -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).putExtra(HIGHLIGHT, "build_number")
            WIRELESS, PAIR ->
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(HIGHLIGHT, "toggle_adb_wireless")
            else -> null
        }

    private companion object {
        const val HIGHLIGHT = ":settings:fragment_args_key"
    }
}

internal object IphoneSupport {
    /** Android 17: the first release that lets an app put its own frame into the NFC polling loop. */
    private const val ANDROID_17 = 37

    fun isReady(app: DapTapApp): Boolean = check(app) == IphoneSetup.READY

    fun check(app: DapTapApp): IphoneSetup {
        val nfc = NfcAdapter.getDefaultAdapter(app)
        return when {
            nfc == null || Build.VERSION.SDK_INT < ANDROID_17 -> IphoneSetup.UNSUPPORTED
            !nfc.isEnabled -> IphoneSetup.NFC_OFF
            !NameDropBeacon.isSupported(nfc) || QuickShare.findTarget(app) == null -> IphoneSetup.UNSUPPORTED
            !Settings.canDrawOverlays(app) -> IphoneSetup.OVERLAY
            app.appleLink.isDirect -> IphoneSetup.READY
            else -> linkStep(app)
        }
    }

    /** Leave to send on the iPhone link comes from one Wireless debugging pairing (DapTap's AppleLink). */
    private fun linkStep(app: DapTapApp): IphoneSetup {
        val settings = app.contentResolver
        return when {
            app.appleLink.paired -> IphoneSetup.STARTING
            !Notifications.canPost(app) -> IphoneSetup.NOTIFICATIONS
            !onWifi(app) -> IphoneSetup.WIFI
            Settings.Global.getInt(settings, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 0 -> IphoneSetup.DEVELOPER
            Settings.Global.getInt(settings, AppleLink.ADB_WIFI, 0) == 0 -> IphoneSetup.WIRELESS
            else -> IphoneSetup.PAIR
        }
    }

    private fun onWifi(app: DapTapApp): Boolean {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        return connectivity
            .getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
}
