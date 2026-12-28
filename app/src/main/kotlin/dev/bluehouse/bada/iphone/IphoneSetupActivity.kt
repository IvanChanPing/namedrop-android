/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.iphone

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.keshav.daptap.DapTapApp
import com.keshav.daptap.applink.AppleLink
import com.keshav.daptap.applink.PairingService
import dev.bluehouse.bada.R
import dev.bluehouse.bada.ui.theme.AppThemes
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * "iPhone tap" in Settings: a sheet that walks through the one-time setup, one step at a time. It watches for each
 * change itself and moves on, so there is nothing to confirm here. Works for contacts and files alike.
 */
public class IphoneSetupActivity : AppCompatActivity() {
    private val app get() = application as DapTapApp
    private lateinit var card: IphoneSendCard
    private var shown: IphoneSetup? = null
    private var shownProblem: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AppThemes.applyTo(this) // Settings > Theme; must precede super.onCreate().
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_iphone_setup)
        card = IphoneSendCard(findViewById(R.id.iphone_send_card))
        card.close.setOnClickListener { finish() }
        findViewById<View>(R.id.iphone_send_scrim).setOnClickListener { finish() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    refresh()
                    delay(CHECK_EVERY_MS)
                }
            }
        }
    }

    private fun refresh() {
        val step = IphoneSupport.check(app)
        val link = app.appleLink.state.value
        val problem = link.message.takeIf { step == IphoneSetup.STARTING && link.phase == AppleLink.Phase.STOPPED }
        if (step == IphoneSetup.STARTING) app.appleLink.poke()
        if (step == shown && problem == shownProblem) return
        shown = step
        shownProblem = problem
        // Listens for the pairing dialog, then asks for its code in a notification: Settings closes the dialog
        // when the user leaves it.
        if (step == IphoneSetup.PAIR) PairingService.start(this)
        card.show(step.title, step.body, step.action) {
            step.settingsPage(packageName)?.let { page -> runCatching { startActivity(page) } }
        }
        problem?.let(card::setBody)
        if (step == IphoneSetup.READY) card.close.setText(R.string.iphone_done)
    }

    private companion object {
        const val CHECK_EVERY_MS = 1_000L
    }
}
