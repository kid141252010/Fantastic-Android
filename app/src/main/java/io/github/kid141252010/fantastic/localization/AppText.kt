package io.github.kid141252010.fantastic.localization

import android.content.Context
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/** Resource access for service callbacks and other non-Compose presentation code. */
internal object AppText {
    @Volatile
    private lateinit var resources: Resources

    fun refresh(context: Context) {
        resources = AppLanguages.wrap(context.applicationContext).resources
    }

    fun get(@StringRes id: Int): String = resources.getString(id)

    fun get(@StringRes id: Int, vararg args: Any): String = resources.getString(id, *args)

    fun quantity(@PluralsRes id: Int, count: Int): String = resources.getQuantityString(id, count)

    fun quantity(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        resources.getQuantityString(id, count, *args)
}
