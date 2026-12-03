package com.smartmanager.installments

import android.content.Context

/** Direct edition: the offline license system is the only access control (no edition runtime). */
object EditionFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context): EditionRuntime? = null
}
