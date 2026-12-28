/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.app.Activity
import android.nfc.Tag
import com.keshav.daptap.DapTapApp
import dev.bluehouse.bada.airdrop.AirDropArchive
import dev.bluehouse.bada.airdrop.AirDropFileSender
import dev.bluehouse.bada.airdrop.AsquicWatcher
import dev.bluehouse.bada.airdrop.TapIdentity
import dev.bluehouse.bada.airdrop.shaded.kwik.core.DatagramSocketFactory
import dev.bluehouse.bada.protocol.connection.FileSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.channels.Channels
import kotlin.concurrent.thread

/** What the sheet shows. */
internal sealed interface IphoneSendState {
    data object Connecting : IphoneSendState

    data object WaitingForAccept : IphoneSendState

    data class Sending(
        val percent: Int,
    ) : IphoneSendState

    data object Sent : IphoneSendState

    data object Cancelled : IphoneSendState

    /** A contact swap, waiting for the other person to tap Share. */
    data object Swapping : IphoneSendState

    data object CardReceived : IphoneSendState

    data class Failed(
        val reason: Reason,
    ) : IphoneSendState

    enum class Reason { NO_LINK, NOT_FOUND, DECLINED, INTERRUPTED }
}

/**
 * One send, from the tap to the last byte. [raiseLink] opens Quick Share once the iPhone is known; from then on
 * Bada's own screen is behind it, so [onState] must draw somewhere that stays visible.
 */
internal class IphoneSender(
    private val activity: Activity,
    private val files: List<FileSource>,
    private val senderName: String,
    private val otherTag: (Tag) -> Unit,
    private val raiseLink: () -> Boolean,
    private val onState: (IphoneSendState) -> Unit,
) {
    private val app = activity.application as DapTapApp
    private val control = AirDropFileSender.Control()

    /** Closes the connection, which is network work and has to outlive the screen. */
    fun cancel() {
        thread(name = "iphone-send-cancel") { control.cancel() }
    }

    suspend fun run(): IphoneSendState {
        val identity = withContext(Dispatchers.Default) { TapIdentity.create() }
        val iphone = IphoneTap(activity, identity, otherTag, ::log).awaitIphone()
        onState(IphoneSendState.Connecting)
        val linkName = if (raiseLink()) awaitLink() else null
        log("iPhone link: ${linkName ?: "did not come up"}")
        return if (linkName == null) failed(IphoneSendState.Reason.NO_LINK) else deliver(linkName, iphone, identity)
    }

    /** DapTap watches for the link. Its interface can lag its network by a moment. */
    private suspend fun awaitLink(): String? {
        val name =
            withTimeoutOrNull(LINK_TIMEOUT_MS) {
                while (app.currentPeerNetwork == null) delay(POLL_MS)
                app.currentPeerIface
            } ?: return null
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(INTERFACE_TIMEOUT_MS) {
                while (runCatching { NetworkInterface.getByName(name) }.getOrNull() == null) delay(POLL_MS)
                name
            }
        }
    }

    private suspend fun deliver(
        linkName: String,
        iphone: String,
        identity: TapIdentity,
    ): IphoneSendState =
        withContext(Dispatchers.IO) {
            val address =
                runCatching {
                    AsquicWatcher.await(linkName, iphone, FIND_TIMEOUT_MS, control::isCancelled, ::log)
                }.onFailure { log("mDNS: ${it.message}") }.getOrNull()
            if (address == null) failed(IphoneSendState.Reason.NOT_FOUND) else send(address, iphone, identity)
        }

    private fun send(
        address: InetSocketAddress,
        iphone: String,
        identity: TapIdentity,
    ): IphoneSendState {
        val scratch = File(activity.cacheDir, "iphone-send").apply { mkdirs() }
        val outcome =
            AirDropFileSender.send(
                address,
                iphone,
                identity,
                files.map(::toItem),
                senderName,
                scratch,
                DatagramSocketFactory { FileLinkSocket(app, ::log) },
                control,
                progress,
            )
        log("finished: $outcome")
        return when {
            outcome.ok() -> IphoneSendState.Sent
            outcome.declined() -> failed(IphoneSendState.Reason.DECLINED)
            else -> failed(IphoneSendState.Reason.INTERRUPTED)
        }
    }

    private val progress =
        object : AirDropFileSender.Listener {
            private var shown = -1

            override fun onStage(stage: AirDropFileSender.Stage) {
                when (stage) {
                    AirDropFileSender.Stage.CONNECTING -> Unit
                    AirDropFileSender.Stage.WAITING_FOR_ACCEPT -> onState(IphoneSendState.WaitingForAccept)
                    AirDropFileSender.Stage.UPLOADING -> onState(IphoneSendState.Sending(0))
                }
            }

            override fun onProgress(
                sent: Long,
                total: Long,
            ) {
                val percent = (sent * PERCENT / total.coerceAtLeast(1)).toInt()
                if (percent != shown) {
                    shown = percent
                    onState(IphoneSendState.Sending(percent))
                }
            }

            override fun onLog(line: String) {
                log(line)
            }
        }

    private fun toItem(file: FileSource) =
        AirDropArchive.Item({ Channels.newInputStream(file.openChannel()) }, file.name, file.mimeType, file.size)

    private fun failed(reason: IphoneSendState.Reason) = IphoneSendState.Failed(reason)

    private fun log(line: String) = app.engine.log("files: $line")

    private companion object {
        const val LINK_TIMEOUT_MS = 10_000L
        const val INTERFACE_TIMEOUT_MS = 3_000L
        const val POLL_MS = 50L
        const val FIND_TIMEOUT_MS = 12_000L
        const val PERCENT = 100L
    }
}
