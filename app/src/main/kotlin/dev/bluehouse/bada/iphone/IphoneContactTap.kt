/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.view.Choreographer
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.core.ContactCard
import com.keshav.daptap.nfc.NameDropBeacon
import com.keshav.daptap.nfc.TapService
import dev.bluehouse.bada.R
import dev.bluehouse.bada.namecard.NameCardSaver
import dev.bluehouse.bada.namecard.WebCard
import dev.bluehouse.bada.protocol.namecard.NameCard
import dev.bluehouse.bada.protocol.namecard.NameCardEntry
import dev.bluehouse.bada.protocol.namecard.NameCardEntryKind
import dev.bluehouse.bada.ui.theme.AppThemes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Name Card for iPhones: while [activity] is open, touching an iPhone swaps contacts with it, as NameDrop does between
 * two iPhones. The card sent is the user's Name Card; the one received is offered for saving like any Name Card.
 *
 * Create it in `onCreate`. [ourCard] returns null when Name Card is off or empty, and the tap then stays off.
 * [otherTag] gets another Android phone's tag met while looking for iPhones, and says whether it took it.
 */
internal class IphoneContactTap(
    private val activity: AppCompatActivity,
    private val ourCard: () -> NameCard?,
    private val otherTag: (Tag) -> Boolean = { false },
) : DefaultLifecycleObserver {
    private val app = activity.application as DapTapApp
    private var beacon: NameDropBeacon? = null
    private var toSave: NameCard? = null

    private val contactsPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val card = toSave
            toSave = null
            if (card != null) save(card, allowed = result[Manifest.permission.WRITE_CONTACTS] == true)
        }

    init {
        activity.lifecycle.addObserver(this)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch { app.engine.events.collect { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() } }
                app.engine.incoming.collect { incoming -> incoming?.let { present(it.person.card) } }
            }
        }
    }

    /** Whether this screen looks for iPhones, which takes NFC reader mode for itself. */
    fun isWanted(): Boolean = IphoneSupport.isReady(app) && ourCard() != null

    /** The user is still here: the search rests after two minutes without a touch. */
    fun nudge() {
        beacon?.nudge()
    }

    override fun onResume(owner: LifecycleOwner) {
        IphoneSwapFeedback.startFrom(activity)
        WebCard.checkReplies(app)
        // Back from a swap: the cover over Quick Share goes once this screen has drawn a frame. A frame callback runs
        // before that frame is drawn, so wait for the next one.
        activity.window.decorView.post {
            val frames = Choreographer.getInstance()
            frames.postFrameCallback { frames.postFrameCallback { app.engine.onAppShown() } }
        }
        val card = ourCard()
        if (card == null || !IphoneSupport.isReady(app)) return
        app.prefs.saveCard(card.forIphone())
        preferTapService(true)
        val search =
            beacon ?: NameDropBeacon(activity, app.engine, activity.lifecycleScope, otherTag = otherTag).also { beacon = it }
        search.start()
    }

    override fun onPause(owner: LifecycleOwner) {
        beacon?.stop()
        preferTapService(false)
    }

    override fun onStop(owner: LifecycleOwner) = IphoneSwapFeedback.onScreenLeft()

    private fun preferTapService(on: Boolean) {
        runCatching {
            val cards = CardEmulation.getInstance(NfcAdapter.getDefaultAdapter(activity))
            if (on) {
                cards.setPreferredService(activity, ComponentName(activity, TapService::class.java))
            } else if (beacon != null) {
                cards.unsetPreferredService(activity)
            }
        }
    }

    /** The iOS poster, when it is on, already showed the card and asked; otherwise ask with a dialog. */
    private suspend fun present(received: ContactCard) {
        val save = IphoneSwapFeedback.posterChoice()
        app.engine.dismissIncoming()
        WebCard.shown(app)
        when (save) {
            null -> offer(received)
            true -> requestSave(received.toNameCard())
            false -> Unit
        }
    }

    private fun offer(received: ContactCard) {
        val card = received.toNameCard()
        AppThemes
            .alertDialogBuilder(activity)
            .setTitle(received.name.ifBlank { activity.getString(R.string.iphone_card_no_name) })
            .setMessage(listOfNotNull(card.phoneNumber, card.email).plus(card.entries.map { it.value }).joinToString("\n"))
            .setPositiveButton(R.string.iphone_card_save) { _, _ -> requestSave(card) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun requestSave(card: NameCard) {
        if (NameCardSaver.hasWritePermission(activity)) {
            save(card, allowed = true)
        } else {
            toSave = card
            contactsPermission.launch(arrayOf(Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CONTACTS))
        }
    }

    /** Straight into Contacts, or the system's own "add contact" screen when that is not allowed or fails. */
    private fun save(
        card: NameCard,
        allowed: Boolean,
    ) {
        activity.lifecycleScope.launch {
            val saved = if (allowed) withContext(Dispatchers.IO) { NameCardSaver.saveDirect(app, card) } else null
            val next = saved?.let { Intent(Intent.ACTION_VIEW, it) } ?: NameCardSaver.systemInsertIntent(card)
            runCatching { activity.startActivity(next) }
        }
    }
}

internal fun NameCard.forIphone(): ContactCard {
    fun entry(kind: NameCardEntryKind) = entries.firstOrNull { it.kind == kind }?.value.orEmpty()
    return ContactCard(
        name = displayName.orEmpty(),
        phone = phoneNumber.orEmpty(),
        email = email.orEmpty(),
        company = entry(NameCardEntryKind.COMPANY),
        title = entry(NameCardEntryKind.TITLE),
        website = entry(NameCardEntryKind.WEBSITE),
    )
}

/** DapTap only passes on cards with a name, a phone number or an email address, which is what [NameCard] needs. */
private fun ContactCard.toNameCard(): NameCard =
    NameCard(
        displayName = name.ifBlank { null },
        phoneNumber = phone.ifBlank { null },
        email = email.ifBlank { null },
        entries =
            listOf(
                NameCardEntryKind.COMPANY to company,
                NameCardEntryKind.TITLE to title,
                NameCardEntryKind.WEBSITE to website,
            ).filter { it.second.isNotBlank() }.map { NameCardEntry(it.first, it.second) },
    )
