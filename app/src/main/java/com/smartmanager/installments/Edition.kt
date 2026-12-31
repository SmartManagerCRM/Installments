package com.smartmanager.installments

import androidx.compose.runtime.Composable
import com.smartmanager.installments.data.repo.WriteGuard
import kotlinx.coroutines.flow.StateFlow

/**
 * Seam between the shared app and an "edition" that replaces the offline license system.
 *
 *  * DIRECT edition (default, source set `src/direct`): [EditionFactory.create] returns null and the existing offline license system runs exactly as before.
 *  * PLAY edition (`-Pedition=play`, source set `src/play`): Google Play subscription decides access; the license system is not used at all.
 *
 * Everything edition specific lives behind this interface, so the lifetime-license edition is not touched by subscription code.
 */
interface EditionRuntime {
    /** True while the app may change data. False = read-only (data stays visible and exportable). */
    val writesAllowed: StateFlow<Boolean>
    val writeGuard: WriteGuard

    /** Decides what the customer sees: loading, the paywall / locked screen, or [shell] (the normal app, optionally with a status banner). */
    @Composable fun Gate(shell: @Composable () -> Unit)

    @Composable fun settingsTitle(): String
    @Composable fun SettingsSection()

    /** App returned to the foreground: refresh purchase status. */
    fun onResume()

    /** Who the free AI assistant service sees in this edition, or null when the edition has no assistant backend (the direct edition uses its account runtime instead). */
    fun assistantIdentity(): com.smartmanager.installments.data.assistant.AssistantIdentity? = null
}
