/*
 * Private test build. Taken from DapTap's applink/DirectLink.kt (no license: do not publish).
 */
package dev.bluehouse.bada.iphone

import android.net.Network
import android.os.ParcelFileDescriptor
import com.keshav.daptap.DapTapApp
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicInteger

/** DapTap's link socket for the sending side: any free port instead of the NameDrop one. */
internal class FileLinkSocket(
    private val app: DapTapApp,
    private val log: (String) -> Unit,
) : DatagramSocket() {
    private var bound: Network? = null
    private var linkIndex = 0
    private val failed = AtomicInteger()
    private val readdressed = AtomicInteger()

    init {
        followLink()
    }

    /** Ties the socket to the link's current network. The link can be rebuilt in the middle of a transfer. */
    private fun followLink() {
        val network = app.currentPeerNetwork ?: return
        if (network == bound) return
        // Not network.bindSocket(this): Android holds the socket's lock while kwik's receiver is blocked in receive().
        // A duplicate of the descriptor is the same kernel socket and does not need the lock.
        val descriptor = ParcelFileDescriptor.fromDatagramSocket(this) ?: throw IOException("socket has no descriptor")
        descriptor.use { network.bindSocket(it.fileDescriptor) }
        linkIndex = app.currentPeerIface?.let { NetworkInterface.getByName(it)?.index } ?: 0
        bound = network
        log("iPhone link: file socket bound to network ${network.networkHandle} (interface index $linkIndex)")
    }

    override fun send(p: DatagramPacket) {
        try {
            followLink()
            super.send(onCurrentLink(p))
        } catch (e: IOException) {
            // kwik treats a send exception as fatal; a lost datagram is just a lost datagram.
            val n = failed.incrementAndGet()
            if (n == 1 || n % LOG_EVERY == 0) log("iPhone link: couldn't send to ${p.socketAddress} ($n so far: ${e.message})")
        }
    }

    /** kwik keeps the address with the old interface index, and every packet to it fails once the link is rebuilt. */
    private fun onCurrentLink(p: DatagramPacket): DatagramPacket {
        val dst = p.address as? Inet6Address ?: return p
        val index = linkIndex
        if (!dst.isLinkLocalAddress || index == 0 || dst.scopeId == index) return p
        if (readdressed.incrementAndGet() == 1) log("iPhone link: interface index changed (${dst.scopeId} -> $index); following it")
        return DatagramPacket(p.data, p.offset, p.length, Inet6Address.getByAddress(null, dst.address, index), p.port)
    }

    private companion object {
        const val LOG_EVERY = 50
    }
}
