package com.smartmanager.installments.data.access

import android.content.Context
import com.smartmanager.installments.BuildConfig
import com.smartmanager.installments.core.access.AccessApi
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.repo.LicenseManager
import com.smartmanager.installments.data.repo.SecretStore
import com.smartmanager.installments.util.AppClock

object AccessFactory {
    /** Returns null (feature fully off, legacy licensing only) unless the backend URL is configured AND a valid entitlement public key is bundled. */
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context, secrets: SecretStore, clock: AppClock, license: LicenseManager): AccessRuntime? = try {
        build(context, secrets, clock)
    } catch (e: Throwable) {
        null // never let the optional account/trial feature stop the app from starting: legacy licensing keeps working
    }

    /** The backend client, or null when no backend / public key is built in (debug, tests, Play edition). Used by the first-launch e-mail gate, which must NOT start the account/trial machinery. */
    fun createApi(context: Context): AccessApi? = try { apiAndRing(context)?.first } catch (e: Throwable) { null }

    /** Play edition: the backend client used ONLY when the customer chooses "restore my SmartManager license". Null when no restore URL is built in. */
    fun createForRestore(context: Context, secrets: SecretStore, clock: AppClock): AccessRuntime? = try {
        val (api, ring) = apiAndRing(context, BuildConfig.RESTORE_URL) ?: return null
        val seed = { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }
        AccessRuntime(api, secrets, clock, ring, BuildConfig.ACTIVATION_PRODUCT_ID, BuildConfig.VERSION_NAME, deviceSeed = seed)
    } catch (e: Throwable) { null }

    private fun apiAndRing(context: Context, url: String = BuildConfig.ACTIVATION_URL): Pair<AccessApi, PublicKeyRing>? {
        if (url.isBlank()) return null
        // Referenced statically (R.raw): looking it up by NAME can fail in release builds, where resource names may be optimised away.
        val pem = runCatching { context.resources.openRawResource(com.smartmanager.installments.R.raw.activation_public_key).bufferedReader().use { it.readText() } }.getOrDefault("")
        val ring = runCatching { PublicKeyRing.fromPems(listOf(pem)) }.getOrNull()?.takeUnless { it.isEmpty() } ?: return null
        val api = AccessApi(url, BuildConfig.ACTIVATION_PRODUCT_ID, ring)
        return if (api.configured) api to ring else null
    }

    private fun build(context: Context, secrets: SecretStore, clock: AppClock): AccessRuntime? {
        val (api, ring) = apiAndRing(context) ?: return null
        val seed = { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }
        return AccessRuntime(api, secrets, clock, ring, BuildConfig.ACTIVATION_PRODUCT_ID, BuildConfig.VERSION_NAME, deviceSeed = seed)
    }
}
