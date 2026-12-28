/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Bundle
import android.os.SystemClock
import dev.bluehouse.bada.airdrop.SnapReader
import dev.bluehouse.bada.airdrop.TapIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * Finds an iPhone by touch. In short bursts the NFC field carries the frame an iPhone sends to another iPhone;
 * one that hears it turns into a card, and the next poll reads it with [SnapReader].
 *
 * Android sends the frame only when reader mode is switched on afresh, so every burst turns it off and on again.
 * The timing is namedrop-re-public's for an unrooted phone, with one difference: it switches NFC reading off between
 * bursts, here it stays on for Android phones ([otherTag]). Needs a resumed activity.
 */
internal class IphoneTap(
    private val activity: Activity,
    identity: TapIdentity,
    private val otherTag: (Tag) -> Unit,
    private val log: (String) -> Unit,
) {
    private val adapter = NfcAdapter.getDefaultAdapter(activity)
    private val reader = SnapReader(identity)
    private val random = SecureRandom()
    private val found = CompletableDeferred<String>()

    /** Reader mode must stay as it is until then: the iPhone is mid-handshake. */
    @Volatile
    private var holdUntil = 0L

    /** Waits for a complete tap. Returns the name the iPhone now listens under. */
    suspend fun awaitIphone(): String =
        coroutineScope {
            val bursts =
                launch {
                    while (true) {
                        burst()
                        delay(BURST_MS)
                        waitForHandshake()
                        rest()
                        delay(REST_MS)
                        waitForHandshake()
                    }
                }
            try {
                found.await()
            } finally {
                bursts.cancel()
                runCatching { adapter?.disableReaderMode(activity) }
            }
        }

    private suspend fun waitForHandshake() {
        while (SystemClock.elapsedRealtime() < holdUntil) delay(HOLD_CHECK_MS)
    }

    /** Between bursts NFC looks for Android phones, as the send sheet always has. */
    private fun rest() {
        runCatching { adapter?.enableReaderMode(activity, ::onTag, REST_FLAGS, null) }
            .onFailure { log("tag search: ${it.message}") }
    }

    private fun burst() {
        runCatching { adapter?.disableReaderMode(activity) }
        val extras = Bundle().apply { putByteArray(EXTRA_POLLING_LOOP_ANNOTATION, SnapReader.tapFrame(random)) }
        runCatching { adapter?.enableReaderMode(activity, ::onTag, READER_FLAGS, extras) }
            .onFailure { log("tap frame: ${it.message}") }
    }

    /** On a binder thread. */
    private fun onTag(tag: Tag) {
        val card = IsoDep.get(tag) ?: return
        holdUntil = SystemClock.elapsedRealtime() + SnapReader.RESUME_WINDOW_MS
        val outcome =
            runCatching {
                card.timeout = CARD_TIMEOUT_MS
                card.connect()
                reader.run(card::transceive, System.currentTimeMillis())
            }.getOrDefault(SnapReader.Outcome.FAILED)
        runCatching { card.close() }
        log("tap: $outcome (${reader.detail()})")
        when (outcome) {
            SnapReader.Outcome.REDIRECTED -> {
                // The iPhone stays a card for about a second. Drop it now so that the poll finds it again.
                holdUntil = SystemClock.elapsedRealtime() + SnapReader.RESUME_WINDOW_MS
                adapter?.ignore(tag, IGNORE_MS, null, null)
            }
            SnapReader.Outcome.COMPLETE -> found.complete(reader.peerUuid())
            SnapReader.Outcome.NOT_SNAP -> {
                holdUntil = SystemClock.elapsedRealtime() + SnapReader.RESUME_WINDOW_MS
                otherTag(tag)
                holdUntil = 0L
            }
            else -> holdUntil = 0L
        }
    }

    private companion object {
        /** `NfcAdapter.EXTRA_READER_TECH_A_POLLING_LOOP_ANNOTATION`, API 37. */
        const val EXTRA_POLLING_LOOP_ANNOTATION = "android.nfc.extra.READER_TECH_A_POLLING_LOOP_ANNOTATION"

        /** An NFC service flag without a public name; namedrop-re-public sends its frames with it set. */
        const val FLAG_KEEP_LISTENING = 0x1000
        const val READER_FLAGS =
            NfcAdapter.FLAG_READER_NFC_A or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS or
                FLAG_KEEP_LISTENING
        const val REST_FLAGS =
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        const val BURST_MS = 500L
        const val REST_MS = 2_000L
        const val HOLD_CHECK_MS = 50L
        const val IGNORE_MS = 50
        const val CARD_TIMEOUT_MS = 1_500
    }
}
