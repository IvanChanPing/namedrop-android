/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada

import android.os.Build
import com.keshav.daptap.DapTapApp
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Private test build: sends DapTap's tap log to our own server, so nobody has to copy it off the phone. */
internal object IphoneTapLog {
    /** Set by the build; empty in a build without it, which then sends nothing. */
    private val endpoint = BuildConfig.TAP_LOG_URL
    private const val MAX_QUEUE = 4_000
    private const val MAX_LINE = 2_000
    private const val BATCH_WAIT_MS = 3_000L
    private const val RETRY_WAIT_MS = 15_000L
    private const val TIMEOUT_MS = 10_000

    private val queue = LinkedBlockingDeque<String>(MAX_QUEUE)

    fun start(app: DapTapApp) {
        if (endpoint.isEmpty()) return
        val previous = app.engine.logSink
        app.engine.logSink = { line ->
            previous?.invoke(line)
            add(line)
        }
        app.engine.log.value.forEach(::add) // written while DapTap was starting
        add("app started, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        thread(name = "iphone-tap-log", isDaemon = true) { while (true) sendNext() }
    }

    /** When full, the oldest line goes. */
    private fun add(line: String) {
        val entry = "${System.currentTimeMillis()} ${line.take(MAX_LINE)}"
        while (!queue.offerLast(entry)) queue.pollFirst()
    }

    private fun sendNext() {
        val batch = mutableListOf(queue.takeFirst())
        TimeUnit.MILLISECONDS.sleep(BATCH_WAIT_MS)
        queue.drainTo(batch)
        while (!post(batch.joinToString("\n"))) TimeUnit.MILLISECONDS.sleep(RETRY_WAIT_MS)
    }

    private fun post(body: String): Boolean =
        runCatching {
            val connection = URL(endpoint).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.setRequestProperty("X-Device", Build.MODEL)
                connection.outputStream.use { it.write(body.toByteArray()) }
                connection.responseCode in 200..299
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false)
}
