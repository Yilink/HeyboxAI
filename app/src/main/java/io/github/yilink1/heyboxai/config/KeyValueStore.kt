package io.github.yilink1.heyboxai.config

import android.content.SharedPreferences

/**
 * 轻量键值对存储抽象，隔离 Android SharedPreferences，使配置层支持纯 JVM 单元测试。
 */
interface KeyValueStore {
    fun getString(key: String, defaultValue: String = ""): String
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean
    fun edit(block: Editor.() -> Unit)

    interface Editor {
        fun putString(key: String, value: String): Editor
        fun putInt(key: String, value: Int): Editor
        fun putBoolean(key: String, value: Boolean): Editor
        fun remove(key: String): Editor
    }
}

internal class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences
) : KeyValueStore {

    override fun getString(key: String, defaultValue: String): String =
        prefs.getString(key, defaultValue) ?: defaultValue

    override fun getInt(key: String, defaultValue: Int): Int =
        prefs.getInt(key, defaultValue)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun edit(block: KeyValueStore.Editor.() -> Unit) {
        val spEditor = prefs.edit()
        val wrapper = object : KeyValueStore.Editor {
            override fun putString(key: String, value: String): KeyValueStore.Editor {
                spEditor.putString(key, value)
                return this
            }

            override fun putInt(key: String, value: Int): KeyValueStore.Editor {
                spEditor.putInt(key, value)
                return this
            }

            override fun putBoolean(key: String, value: Boolean): KeyValueStore.Editor {
                spEditor.putBoolean(key, value)
                return this
            }

            override fun remove(key: String): KeyValueStore.Editor {
                spEditor.remove(key)
                return this
            }
        }
        wrapper.block()
        spEditor.apply()
    }
}
