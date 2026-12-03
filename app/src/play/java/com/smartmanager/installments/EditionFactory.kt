package com.smartmanager.installments

import android.content.Context
import com.smartmanager.installments.play.PlayEditionRuntime

/** Google Play edition: access is decided by a Google Play subscription (see play/PlayEditionRuntime.kt). */
object EditionFactory {
    fun create(context: Context): EditionRuntime? = PlayEditionRuntime(context.applicationContext)
}
