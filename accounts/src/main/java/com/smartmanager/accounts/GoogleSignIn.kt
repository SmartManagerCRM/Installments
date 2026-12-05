package com.smartmanager.accounts

import android.app.Activity
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import java.security.SecureRandom

sealed interface GoogleResult {
    /** [idToken] is a Google-signed JWT for [webClientId]; the backend verifies it, the app never trusts it. */
    data class Token(val idToken: String, val nonce: String) : GoogleResult
    data object Cancelled : GoogleResult
    /** No Google account on this phone. */
    data object NoAccount : GoogleResult
    data class Failed(val message: String) : GoogleResult
}

/** "Sign in with Google" through Android Credential Manager (needs the OAuth *web* client id of your Google Cloud project). */
class GoogleSignIn(private val webClientId: String) {
    val enabled: Boolean get() = webClientId.isNotBlank()

    suspend fun getIdToken(activity: Activity): GoogleResult {
        if (!enabled) return GoogleResult.Failed("Google sign-in is not configured")
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val option = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false) // let the person pick any Google account on the phone
            .setServerClientId(webClientId)
            .setNonce(nonce)
            .setAutoSelectEnabled(false)
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        return try {
            val credential = CredentialManager.create(activity).getCredential(activity, request).credential
            if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                GoogleResult.Token(GoogleIdTokenCredential.createFrom(credential.data).idToken, nonce)
            } else {
                GoogleResult.Failed("unexpected credential type")
            }
        } catch (e: GetCredentialCancellationException) {
            GoogleResult.Cancelled
        } catch (e: NoCredentialException) {
            GoogleResult.NoAccount
        } catch (e: GetCredentialException) {
            GoogleResult.Failed(e.message ?: "credential error")
        } catch (e: GoogleIdTokenParsingException) {
            GoogleResult.Failed("invalid Google response")
        }
    }
}
