package com.bluetriangle.analytics.screenTracking

import android.content.Context
import android.content.SharedPreferences
import com.bluetriangle.analytics.Payload
import com.bluetriangle.analytics.caching.classifier.CacheType
import org.json.JSONObject

/**
 * SDK-364: a screen view held while the app is in the background lives only in memory. If the
 * process is killed before the app returns, the view would be lost. A ready-to-send copy of each
 * held view is kept here and removed once the view is continued or sent. Copies still here at the
 * next [com.bluetriangle.analytics.Tracker.init] belong to a process that died, and are sent then.
 */
internal class HeldScreenStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun save(screenKey: String, payload: Payload) {
        val json = JSONObject()
            .put(KEY_URL, payload.url)
            .put(KEY_DATA, payload.data)
            .put(KEY_CREATED_AT, payload.createdAt)
        prefs.edit().putString(screenKey, json.toString()).apply()
    }

    fun remove(screenKey: String) {
        if (prefs.contains(screenKey)) {
            prefs.edit().remove(screenKey).apply()
        }
    }

    /** Returns every saved copy and clears the store. */
    fun takeAll(): List<Payload> {
        val payloads = prefs.all.values.mapNotNull { value ->
            runCatching {
                val json = JSONObject(value as String)
                Payload(
                    url = json.getString(KEY_URL),
                    data = json.getString(KEY_DATA),
                    type = CacheType.Analytics,
                    createdAt = json.getLong(KEY_CREATED_AT)
                )
            }.getOrNull()
        }
        prefs.edit().clear().commit()
        return payloads
    }

    companion object {
        private const val PREFS_NAME = "com.bluetriangle.analytics.held_screens"
        private const val KEY_URL = "url"
        private const val KEY_DATA = "data"
        private const val KEY_CREATED_AT = "createdAt"
    }
}
