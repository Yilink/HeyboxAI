package io.github.yilink1.heyboxai.config

import io.github.yilink1.heyboxai.hook.SummaryScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiConfigStoreTest {

    private class InMemoryKeyValueStore : KeyValueStore {
        private val map = LinkedHashMap<String, Any>()

        override fun getString(key: String, defaultValue: String): String =
            map[key] as? String ?: defaultValue

        override fun getInt(key: String, defaultValue: Int): Int =
            map[key] as? Int ?: defaultValue

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            map[key] as? Boolean ?: defaultValue

        override fun edit(block: KeyValueStore.Editor.() -> Unit) {
            val editor = object : KeyValueStore.Editor {
                override fun putString(key: String, value: String): KeyValueStore.Editor {
                    map[key] = value
                    return this
                }

                override fun putInt(key: String, value: Int): KeyValueStore.Editor {
                    map[key] = value
                    return this
                }

                override fun putBoolean(key: String, value: Boolean): KeyValueStore.Editor {
                    map[key] = value
                    return this
                }

                override fun remove(key: String): KeyValueStore.Editor {
                    map.remove(key)
                    return this
                }
            }
            editor.block()
        }
    }

    @Test
    fun migratesLegacyV1ConfigPreservingCustomProxyUrlAndModels() {
        val kv = InMemoryKeyValueStore()
        kv.edit {
            putString(AiConfigStore.KEY_LEGACY_ACTIVE_PROVIDER, "OpenAI")
            putString(AiConfigStore.KEY_API_KEY, "sk-proxy-legacy")
            putString(AiConfigStore.KEY_BASE_URL, "https://my-proxy.example.com/v1")
            putString(AiConfigStore.KEY_MODEL, "gpt-4o-mini")
            putString("enabled_models_openai", """["gpt-4o-mini","gpt-4o"]""")
        }

        val store = AiConfigStore(kv)
        val cfg = store.load()
        assertEquals("sk-proxy-legacy", cfg.apiKey)
        assertEquals("https://my-proxy.example.com/v1", cfg.baseUrl)
        assertEquals("gpt-4o-mini", cfg.model)

        val providers = store.getProviders()
        assertEquals(1, providers.size)
        assertEquals("OpenAI", providers[0].name)
        assertEquals("https://my-proxy.example.com/v1", providers[0].baseUrl)
        assertTrue(providers[0].models.contains("gpt-4o"))
    }

    @Test
    fun migratesLegacyLocalLlmWithoutApiKeyAndPreservesUserSystemPrompt() {
        val kv = InMemoryKeyValueStore()
        val userPrompt = "请保持简洁，严禁编造楼层观点，切勿泄露隐私。"
        kv.edit {
            putString(AiConfigStore.KEY_LEGACY_ACTIVE_PROVIDER, "自定义")
            putString(AiConfigStore.KEY_BASE_URL, "http://127.0.0.1:11434/v1")
            putString(AiConfigStore.KEY_MODEL, "qwen2.5:14b")
            putString(AiConfigStore.KEY_SYSTEM_PROMPT, userPrompt)
        }

        val store = AiConfigStore(kv)
        val cfg = store.load()
        assertEquals("http://127.0.0.1:11434/v1", cfg.baseUrl)
        assertEquals("qwen2.5:14b", cfg.model)
        assertEquals(userPrompt, cfg.systemPrompt)
        assertTrue(store.isCustomSystemPrompt())
        assertEquals(1, store.getProviders().size)
    }

    @Test
    fun maxFloorsAndCustomSystemPromptPersistProperly() {
        val store = AiConfigStore(InMemoryKeyValueStore())
        assertEquals(200, store.load().maxFloors)

        store.setMaxFloors(300)
        assertEquals(300, store.load().maxFloors)

        store.setMaxFloors(9999)
        assertEquals(AiConfigStore.MAX_MAX_FLOORS, store.load().maxFloors)

        store.setMaxFloors(5)
        assertEquals(AiConfigStore.MIN_MAX_FLOORS, store.load().maxFloors)

        val customPrompt = "请用冷静客观、条理清晰的风格总结小黑盒社区讨论。"
        store.saveSystemPrompt(customPrompt)
        assertTrue(store.isCustomSystemPrompt())
        assertEquals(customPrompt, store.load().systemPrompt)
        assertEquals(customPrompt, store.load().systemPrompt)

        store.resetSystemPrompt()
        assertFalse(store.isCustomSystemPrompt())
        assertEquals(AiConfigStore.DEFAULT_SYSTEM_PROMPT, store.load().systemPrompt)
    }

    @Test
    fun providerCrudPinningFallbackAndResetOnDeletingLast() {
        val store = AiConfigStore(InMemoryKeyValueStore())
        val p1 = store.saveProvider(
            AiConfig.ProviderProfile(
                id = "p1",
                name = "LocalOllama",
                baseUrl = "http://127.0.0.1:11434/v1",
                apiKey = "",
                models = listOf("qwen2.5")
            )
        )
        val p2 = store.saveProvider(
            AiConfig.ProviderProfile(
                id = "p2",
                name = "MyRelay",
                baseUrl = "https://relay.example/v1#",
                apiKey = "sk-2",
                models = listOf("gpt-4o")
            )
        )

        store.setActiveModel(p2.id, "gpt-4o-mini")
        val loaded = store.load()
        assertEquals("sk-2", loaded.apiKey)
        assertEquals("gpt-4o-mini", loaded.model)
        assertTrue(store.getActiveProvider()!!.models.contains("gpt-4o-mini"))

        store.toggleProviderPinned(p1.id)
        assertTrue(store.getProviders().first { it.id == p1.id }.pinned)

        // 删除当前活跃供应商后自动切回可用供应商 p1
        store.deleteProvider(p2.id)
        val activeAfterDelete = store.getActiveProvider()
        assertNotNull(activeAfterDelete)
        assertEquals(p1.id, activeAfterDelete!!.id)

        // 删除最后一个供应商后清理遗留 baseUrl/model，不继续残留本地地址
        store.deleteProvider(p1.id)
        assertNull(store.getActiveProvider())
        assertEquals(AiConfigStore.DEFAULT_BASE_URL, store.load().baseUrl)
        assertEquals(AiConfigStore.DEFAULT_MODEL, store.load().model)
    }

    @Test
    fun featureTogglesAndQuickPromptsWork() {
        val store = AiConfigStore(InMemoryKeyValueStore())
        assertTrue(store.load().showReasoning)
        assertFalse(store.load().visionEnabled)
        assertTrue(store.load().filterSpam)

        store.setShowReasoningEnabled(false)
        store.setVisionEnabled(true)
        store.setFilterSpamEnabled(false)

        val cfg = store.load()
        assertFalse(cfg.showReasoning)
        assertTrue(cfg.visionEnabled)
        assertFalse(cfg.filterSpam)

        val customList = listOf(AiConfig.QuickPrompt("q1", "价格分析", "分析帖子里提到的价格区间", true))
        store.saveQuickPrompts(customList)
        assertEquals(1, store.getQuickPrompts().size)
        assertEquals("价格分析", store.getQuickPrompts()[0].label)

        store.resetQuickPrompts()
        assertEquals(AiConfigStore.DEFAULT_QUICK_PROMPTS.size, store.getQuickPrompts().size)
    }

    @Test
    fun defaultSummaryScopeDefaultsToTop50AndPersistsSelection() {
        val kv = InMemoryKeyValueStore()
        val store = AiConfigStore(kv)

        assertEquals(SummaryScope.TOP_50, store.getDefaultSummaryScope())
        assertEquals(SummaryScope.TOP_50, store.load().defaultScope)

        store.setDefaultSummaryScope(SummaryScope.TOP_20)
        assertEquals(SummaryScope.TOP_20, store.getDefaultSummaryScope())
        assertEquals(SummaryScope.TOP_20, store.load().defaultScope)

        store.setDefaultSummaryScope(SummaryScope.ALL_LOADED)
        assertEquals(SummaryScope.ALL_LOADED, store.getDefaultSummaryScope())
        assertEquals(SummaryScope.ALL_LOADED, store.load().defaultScope)

        // 损坏或未知枚举值安全回退至默认前 50 楼
        kv.edit { putString(AiConfigStore.KEY_DEFAULT_SCOPE, "UNKNOWN_SCOPE") }
        assertEquals(SummaryScope.TOP_50, store.getDefaultSummaryScope())
    }
}
