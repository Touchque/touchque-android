package com.touchque.sdk.internal

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

/** Ending an enrollment (enroll's fresh start, unenroll, unlinked) keeps the app's FCM token for the next enrollment. */
class StorageTest {
    @Test
    fun clearKeepsOnlyThePushToken() {
        val prefs = MemoryPrefs()
        Storage.Key.values().forEach { prefs.map[it.name] = "iv.${it.name}" }
        Storage(PrefsContext(prefs)).clear()
        assertEquals(mapOf(Storage.Key.PUSH_TOKEN.name to "iv.PUSH_TOKEN"), prefs.map)
    }

    @Test
    fun clearWithoutAPushTokenLeavesNothing() {
        val prefs = MemoryPrefs()
        prefs.map[Storage.Key.DEVICE_SECRET.name] = "iv.secret"
        Storage(PrefsContext(prefs)).clear()
        assertEquals(emptyMap<String, Any?>(), prefs.map)
    }

    private class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    /** SharedPreferences in memory, with Android's order on commit: clear first, then removes and puts. */
    private class MemoryPrefs : SharedPreferences {
        val map = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        inner class Editor : SharedPreferences.Editor {
            private val puts = mutableMapOf<String, Any?>()
            private val removes = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = also { puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = also { puts[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = also { puts[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = also { puts[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = also { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = also { puts[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = also { removes += key }
            override fun clear(): SharedPreferences.Editor = also { clearAll = true }

            override fun commit(): Boolean {
                if (clearAll) map.clear()
                removes.forEach { map.remove(it) }
                map.putAll(puts)
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }
}
