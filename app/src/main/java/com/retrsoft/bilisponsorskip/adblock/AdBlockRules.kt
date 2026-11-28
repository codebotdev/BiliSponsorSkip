package com.retrsoft.bilisponsorskip.adblock

import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.net.URI

/** Small, host-independent rules shared by the hooks and their regression tests. */
internal object AdBlockRules {
    fun isAdIdentifier(value: String?): Boolean = value != null && ':' !in value &&
        ("ad_av" in value || value.equals("cm", ignoreCase = true) ||
            value.equals("cm_v2", ignoreCase = true))

    fun isActivityMaterialUrl(value: String): Boolean = runCatching {
        val url = URI(value)
        (url.scheme.equals("https", true) || url.scheme.equals("http", true)) &&
            url.userInfo == null &&
            API_HOSTS.any { it.equals(url.host, true) } &&
            url.rawPath in MATERIAL_PATHS
    }.getOrDefault(false)

    /** Keep the success wrapper and its primitive status fields intact. */
    fun clearMaterialReferences(body: Any, onFailure: (Throwable) -> Unit): Int {
        var cleared = 0
        body.javaClass.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive && !it.isSynthetic
        }.forEach { field ->
            runCatching {
                field.isAccessible = true
                if (field.get(body) != null) {
                    field.set(body, null)
                    cleared++
                }
            }.onFailure(onFailure)
        }
        return cleared
    }

    private val API_HOSTS = setOf("api.bilibili.com", "app.bilibili.com")
    private val MATERIAL_PATHS = setOf(
        "/pgc/activity/deliver/material/receive",
        "/x/vip/gsm/activity/preload",
        "/pgc/season/player/ogv/cards",
    )
}

/** Only entries actually replaced by us may bypass their original view binder. */
internal class AdPlaceholderEntries {
    private val entries = mutableListOf<WeakReference<Any>>()

    @Synchronized
    fun add(entry: Any) {
        entries.removeAll { it.get() == null }
        if (entries.none { it.get() === entry }) entries += WeakReference(entry)
    }

    @Synchronized
    fun containsAny(arguments: Array<out Any?>): Boolean {
        entries.removeAll { it.get() == null }
        return entries.any { reference ->
            val entry = reference.get()
            entry != null && arguments.any { it === entry }
        }
    }
}
