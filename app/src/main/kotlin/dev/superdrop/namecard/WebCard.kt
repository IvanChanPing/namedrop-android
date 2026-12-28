/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.superdrop.namecard

import android.app.KeyguardManager
import android.content.Context
import androidx.core.content.edit
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.core.WirePayload
import com.keshav.daptap.relay.Relay
import dev.superdrop.iphone.forIphone
import dev.superdrop.protocol.namecard.NameCardEntry
import com.keshav.daptap.BuildConfig as DapTapConfig

/**
 * The user's Name Card as a web page, for phones without this app: the page's link goes first in the NFC tag. The card
 * itself is in the link's fragment, which a browser never sends to the web server. The page can send a card back; that
 * reply waits, encrypted, on a public relay (DapTap's [Relay]) and ends up in the same dialog as an iPhone's card.
 *
 * Switch: "Web card" on the My Name Card screen, on by default, and only used while Name Card itself is on.
 * Main thread only.
 */
internal object WebCard {
    /** Tells the page which app's name to show. */
    private const val APP = "superdrop"

    private const val PREFS_NAME = "web_card"
    private const val KEY_ON = "on"
    private const val KEY_WAITING = "waiting"

    /** Replies that come while the app is alive arrive at once; for later ones the app looks again when opened. */
    private const val LISTEN_AFTER_TAP_MS = 10 * 60_000L
    private const val LISTEN_ON_OPEN_MS = 60_000L

    /** The relay forgets messages after 12 hours. */
    private const val KEEP_MS = 12 * 60 * 60_000L
    private const val MAX_WAITING = 5

    /** Replies already received but not shown yet: they stay in the waiting list, in case the app is killed first. */
    private val answered = mutableSetOf<String>()

    /** One tap's link. Each has its own [session], so a reply can only come from the phone that read it. */
    class Offer(
        val link: String,
        val session: Relay.Session,
    )

    private class Waiting(
        val session: Relay.Session,
        val since: Long,
    )

    fun isOn(context: Context): Boolean = prefs(context).getBoolean(KEY_ON, true)

    fun setOn(
        context: Context,
        on: Boolean,
    ) = prefs(context).edit { putBoolean(KEY_ON, on) }

    /** Null while switched off, while the phone is locked, or until the user has saved a card of their own. */
    fun offer(context: Context): Offer? {
        if (!isOn(context) || !NameCardPreferences.from(context).isEnabled()) return null
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) return null
        val store = NameCardProfileStore.from(context)
        if (store.load() == null) return null
        val card = NameCardResolver(store::load, OnlySavedCard, store::shareSelection).resolve() ?: return null
        val session = Relay.newSession()
        val payload = WirePayload.of(card.forIphone(), session.id, session.keyText)
        return Offer("${DapTapConfig.WEB_BASE}c/?$APP#${payload.encode()}", session)
    }

    /** Another phone has read [offer]: a reply may come from now on. */
    fun wasRead(
        context: Context,
        offer: Offer,
    ) {
        save(context, waiting(context) + Waiting(offer.session, System.currentTimeMillis()))
        listen(context, offer.session, LISTEN_AFTER_TAP_MS)
    }

    /** The app was opened: fetch replies that came while it was not running. */
    fun checkReplies(context: Context) =
        waiting(context)
            .filter { it.session.id !in answered }
            .forEach { listen(context, it.session, LISTEN_ON_OPEN_MS) }

    /** The received card is on screen. */
    fun shown(context: Context) {
        if (answered.isEmpty()) return
        save(context, waiting(context).filter { it.session.id !in answered })
        answered.clear()
    }

    private fun listen(
        context: Context,
        session: Relay.Session,
        forMs: Long,
    ) = (context.applicationContext as DapTapApp).engine.listenForReply(session, forMs) { answered += session.id }

    private fun waiting(context: Context): List<Waiting> {
        val now = System.currentTimeMillis()
        return prefs(context)
            .getString(KEY_WAITING, null)
            .orEmpty()
            .lines()
            .mapNotNull { line ->
                val (id, key, since) = line.split(' ').takeIf { it.size == 3 } ?: return@mapNotNull null
                Relay.sessionOf(id, key)?.let { Waiting(it, since.toLong()) }
            }.filter { now - it.since < KEEP_MS }
    }

    private fun save(
        context: Context,
        list: List<Waiting>,
    ) = prefs(context).edit {
        putString(KEY_WAITING, list.takeLast(MAX_WAITING).joinToString("\n") { "${it.session.id} ${it.session.keyText} ${it.since}" })
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Anyone can read the web card, so it holds only what the user typed in, nothing taken from the phone. */
    private object OnlySavedCard : DeviceContactSources {
        override fun profileDisplayName(): String? = null

        override fun profilePhoneNumber(): String? = null

        override fun profileEmail(): String? = null

        override fun profileEntries(): List<NameCardEntry> = emptyList()

        override fun simPhoneNumber(): String? = null
    }
}
