package io.github.yilink1.heyboxai.config

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import io.github.yilink1.heyboxai.ai.AiUrlNormalizer
import io.github.yilink1.heyboxai.hook.SummaryScope
import java.util.Locale
import java.util.UUID

/**
 * 纯 Kotlin 配置存储核心（零 Android/org.json 依赖，支持 JVM 单元测试）。
 *
 * 负责 v2 多供应商模型管理、旧版配置无感迁移、自定义快捷词、系统提示词与功能开关持久化。
 */
class AiConfigStore(private val store: KeyValueStore) {

    companion object {
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_KEY = "api_key"
        const val KEY_MODEL = "model_name"
        const val KEY_MAX_FLOORS = "max_floors"
        const val KEY_DEFAULT_SCOPE = "default_summary_scope"
        const val KEY_SYSTEM_PROMPT = "system_prompt"
        const val KEY_SYSTEM_PROMPT_USER_EDITED = "system_prompt_user_edited"
        const val KEY_SYSTEM_PROMPT_MIGRATED_V2 = "system_prompt_migrated_v2"

        const val KEY_PROVIDERS_V2 = "providers_v2_json"
        const val KEY_PROVIDERS_MIGRATED = "providers_v2_migrated"
        const val KEY_ACTIVE_PROVIDER_ID = "active_provider_id"
        const val KEY_ACTIVE_MODEL_ID = "active_model_id"
        const val KEY_QUICK_PROMPTS = "quick_prompts_v1_json"
        const val KEY_MAX_HISTORY_COUNT = "max_history_count"
        const val KEY_SHOW_REASONING = "show_reasoning"
        const val KEY_VISION_ENABLED = "vision_enabled"
        const val KEY_FILTER_SPAM = "filter_spam"
        const val KEY_LEGACY_ACTIVE_PROVIDER = "current_active_provider"

        const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_MODEL = "deepseek-chat"
        const val DEFAULT_MAX_FLOORS = 200
        val DEFAULT_SUMMARY_SCOPE: SummaryScope = SummaryScope.TOP_50
        const val MIN_MAX_FLOORS = 30
        const val MAX_MAX_FLOORS = 500
        const val DEFAULT_MAX_HISTORY_COUNT = 50
        const val MIN_HISTORY_COUNT = 10
        const val MAX_HISTORY_COUNT = 200
        const val MODULE_VERSION = "1.0.0"
        const val REPO_URL = "https://github.com/Yilink/HeyboxAI"

        const val DEFAULT_SYSTEM_PROMPT = """你是一个有帮助的 AI 助手，正在帮助用户理解和讨论一个小黑盒社区帖子。
用户可能会就话题内容向你提问，请基于提供的上下文回答。
请用 Markdown 格式回复。"""

        private val gson = Gson()

        val PRESET_TEMPLATES: List<AiConfig.ProviderTemplate> = listOf(
            AiConfig.ProviderTemplate("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
            AiConfig.ProviderTemplate("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
            AiConfig.ProviderTemplate("OpenRouter", "https://openrouter.ai/api/v1", "deepseek/deepseek-chat"),
            AiConfig.ProviderTemplate("硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3"),
            AiConfig.ProviderTemplate("Kimi", "https://api.moonshot.cn/v1", "moonshot-v1-32k"),
            AiConfig.ProviderTemplate("智谱", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash"),
            AiConfig.ProviderTemplate("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash")
        )

        val DEFAULT_QUICK_PROMPTS: List<AiConfig.QuickPrompt> = listOf(
            AiConfig.QuickPrompt("summary", "总结这个话题", "请简要总结这个话题的主要内容和讨论要点。", true),
            AiConfig.QuickPrompt("tldr", "极简省流", "请用精简的一句话或几个要点概括这个话题的核心内容。", true),
            AiConfig.QuickPrompt("core", "核心观点", "请列出这个话题中各楼层的主要观点和立场。", true),
            AiConfig.QuickPrompt("debate", "争议焦点", "请分析这个话题中各方的主要分歧与争议焦点。", true),
            AiConfig.QuickPrompt("highlights", "有什么值得关注的", "这个话题中有哪些值得关注的信息或亮点？", true),
            AiConfig.QuickPrompt("stances", "各方立场", "请梳理这个话题中各方阵营的立场倾向与主要依据。", true)
        )

        private fun normalizeKeySuffix(name: String): String =
            name.trim().lowercase(Locale.ROOT)
    }

    private data class ProviderDto(
        @SerializedName("id") val id: String? = null,
        @SerializedName("name") val name: String? = null,
        @SerializedName("baseUrl") val baseUrl: String? = null,
        @SerializedName("apiKey") val apiKey: String? = null,
        @SerializedName("models") val models: List<String?>? = null,
        @SerializedName("pinned") val pinned: Boolean? = null
    )

    private data class QuickPromptDto(
        @SerializedName("id") val id: String? = null,
        @SerializedName("label") val label: String? = null,
        @SerializedName("prompt") val prompt: String? = null,
        @SerializedName("enabled") val enabled: Boolean? = null
    )

    fun load(): AiConfig.ConfigData {
        ensureProvidersMigrated()
        ensureSystemPromptMigrated()

        val activeProvider = getActiveProvider()
        val activeModel = store.getString(KEY_ACTIVE_MODEL_ID, "").trim()

        val apiKey = activeProvider?.apiKey ?: store.getString(KEY_API_KEY, "").trim()
        val baseUrl = activeProvider?.baseUrl?.takeIf { it.isNotBlank() }
            ?: store.getString(KEY_BASE_URL, DEFAULT_BASE_URL).trim().ifBlank { DEFAULT_BASE_URL }
        val model = activeModel.ifBlank {
            activeProvider?.models?.firstOrNull()
                ?: store.getString(KEY_MODEL, DEFAULT_MODEL).trim().ifBlank { DEFAULT_MODEL }
        }
        val maxFloors = getMaxFloors()
        val defaultScope = getDefaultSummaryScope()
        val promptRaw = store.getString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT).trim()
        val prompt = promptRaw.ifBlank { DEFAULT_SYSTEM_PROMPT }

        return AiConfig.ConfigData(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            maxFloors = maxFloors,
            defaultScope = defaultScope,
            systemPrompt = prompt,
            showReasoning = isShowReasoningEnabled(),
            visionEnabled = isVisionEnabled(),
            filterSpam = isFilterSpamEnabled()
        )
    }

    private fun ensureSystemPromptMigrated() {
        if (store.getBoolean(KEY_SYSTEM_PROMPT_MIGRATED_V2, false)) return
        val userEdited = store.getBoolean(KEY_SYSTEM_PROMPT_USER_EDITED, false)
        val raw = store.getString(KEY_SYSTEM_PROMPT, "").trim()
        // 仅匹配旧版内置提示词的独有段落特征，避免误杀含“严禁/切勿”等常见词的用户自定义提示词
        val isLegacyBuiltIn = raw.isBlank() ||
            raw.contains("意图识别与响应规则") ||
            raw.contains("不要使用「#数字」代指人名") ||
            raw.contains("提到具体网友观点时")

        store.edit {
            if (!userEdited && isLegacyBuiltIn) {
                putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT)
                putBoolean(KEY_SYSTEM_PROMPT_USER_EDITED, false)
            } else if (raw.isNotBlank() && raw != DEFAULT_SYSTEM_PROMPT.trim()) {
                putBoolean(KEY_SYSTEM_PROMPT_USER_EDITED, true)
            }
            putBoolean(KEY_SYSTEM_PROMPT_MIGRATED_V2, true)
        }
    }

    // ==================== 多供应商配置 (v2) ====================

    /**
     * 将 v0.2.0 时代的扁平预设配置一次性无感迁移到多供应商列表，避免老用户升级丢 Key、反代 URL 或本地模型配置。
     */
    fun ensureProvidersMigrated() {
        if (store.getBoolean(KEY_PROVIDERS_MIGRATED, false)) return

        val legacyPresets = listOf(
            AiConfig.ProviderTemplate("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
            AiConfig.ProviderTemplate("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
            AiConfig.ProviderTemplate("OpenRouter", "https://openrouter.ai/api/v1", "deepseek/deepseek-chat"),
            AiConfig.ProviderTemplate("硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3"),
            AiConfig.ProviderTemplate("Kimi", "https://api.moonshot.cn/v1", "moonshot-v1-32k"),
            AiConfig.ProviderTemplate("智谱", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash"),
            AiConfig.ProviderTemplate("自定义", "", "")
        )

        val currentLegacyName = store.getString(KEY_LEGACY_ACTIVE_PROVIDER, "DeepSeek").trim().ifBlank { "DeepSeek" }
        val globalKey = store.getString(KEY_API_KEY, "").trim()
        val globalUrl = store.getString(KEY_BASE_URL, "").trim()
        val globalModel = store.getString(KEY_MODEL, "").trim()
        val globalIsLocal = globalUrl.isNotBlank() && AiUrlNormalizer.isLocalEndpoint(globalUrl)

        val migrated = mutableListOf<AiConfig.ProviderProfile>()
        var activeId = ""
        var activeModel = ""

        for (p in legacyPresets) {
            val suffix = normalizeKeySuffix(p.name)
            val savedKey = store.getString("api_key_provider_$suffix", "").trim()
            val savedUrl = store.getString("base_url_provider_$suffix", "").trim()
            val savedModel = store.getString("model_provider_$suffix", "").trim()
            val enabledModels = readLegacyEnabledModels(suffix)

            val isCurrent = p.name.equals(currentLegacyName, ignoreCase = true)
            val hasCustomData = savedKey.isNotBlank() ||
                enabledModels.isNotEmpty() ||
                (savedUrl.isNotBlank() && AiUrlNormalizer.isLocalEndpoint(savedUrl)) ||
                (isCurrent && (globalKey.isNotBlank() || globalIsLocal))

            if (!hasCustomData) continue

            val effectiveKey = savedKey.ifBlank { if (isCurrent) globalKey else "" }
            val effectiveUrl = when {
                savedUrl.isNotBlank() -> savedUrl
                isCurrent && globalUrl.isNotBlank() -> globalUrl
                else -> p.baseUrl
            }
            val modelSet = LinkedHashSet<String>()
            for (m in enabledModels) {
                val trimmed = m.trim()
                if (trimmed.isNotBlank()) modelSet.add(trimmed)
            }
            if (isCurrent && globalModel.isNotBlank()) modelSet.add(globalModel)
            if (savedModel.isNotBlank()) modelSet.add(savedModel)
            if (modelSet.isEmpty() && p.defaultModel.isNotBlank()) modelSet.add(p.defaultModel)

            val id = "migrated_$suffix"
            migrated.add(
                AiConfig.ProviderProfile(
                    id = id,
                    name = p.name,
                    baseUrl = effectiveUrl,
                    apiKey = effectiveKey,
                    models = modelSet.toList(),
                    pinned = isCurrent
                )
            )
            if (isCurrent) {
                activeId = id
                activeModel = globalModel.ifBlank { modelSet.firstOrNull().orEmpty() }
            }
        }

        if (migrated.isEmpty() && (globalKey.isNotBlank() || globalIsLocal)) {
            val id = "migrated_default"
            val models = if (globalModel.isNotBlank()) listOf(globalModel) else emptyList()
            migrated.add(
                AiConfig.ProviderProfile(
                    id = id,
                    name = currentLegacyName.ifBlank { "自定义" },
                    baseUrl = globalUrl.ifBlank { DEFAULT_BASE_URL },
                    apiKey = globalKey,
                    models = models,
                    pinned = true
                )
            )
            activeId = id
            activeModel = globalModel
        }

        if (activeId.isBlank() && migrated.isNotEmpty()) {
            val first = migrated.first()
            activeId = first.id
            // 避免把已跳过旧供应商的 globalModel 错误挂到另一个供应商上
            activeModel = first.models.firstOrNull().orEmpty()
        }

        val serialized = serializeProviders(migrated)
        store.edit {
            putString(KEY_PROVIDERS_V2, serialized)
            putBoolean(KEY_PROVIDERS_MIGRATED, true)
            putString(KEY_ACTIVE_PROVIDER_ID, activeId)
            putString(KEY_ACTIVE_MODEL_ID, activeModel)
        }
    }

    private fun readLegacyEnabledModels(suffix: String): List<String> {
        if (suffix.isBlank()) return emptyList()
        val raw = store.getString("enabled_models_$suffix", "")
        if (raw.isBlank()) return emptyList()
        return try {
            val root = JsonParser.parseString(raw)
            if (!root.isJsonArray) return emptyList()
            root.asJsonArray.mapNotNull { elem ->
                if (elem.isJsonPrimitive) elem.asString.trim().takeIf(String::isNotBlank) else null
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getProviders(): List<AiConfig.ProviderProfile> {
        ensureProvidersMigrated()
        val raw = store.getString(KEY_PROVIDERS_V2, "")
        if (raw.isBlank()) return emptyList()
        return parseProviders(raw)
    }

    private fun parseProviders(raw: String): List<AiConfig.ProviderProfile> {
        return try {
            val root = JsonParser.parseString(raw)
            if (!root.isJsonArray) return emptyList()
            val list = mutableListOf<AiConfig.ProviderProfile>()
            for (elem in root.asJsonArray) {
                if (!elem.isJsonObject) continue
                val dto = gson.fromJson(elem, ProviderDto::class.java) ?: continue
                val name = dto.name?.trim().orEmpty()
                if (name.isBlank()) continue
                val id = dto.id?.trim().orEmpty().ifBlank { UUID.randomUUID().toString() }
                val baseUrl = dto.baseUrl?.trim().orEmpty()
                val apiKey = dto.apiKey?.trim().orEmpty()
                val pinned = dto.pinned == true
                val models = dto.models
                    .orEmpty()
                    .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
                    .distinct()
                list.add(AiConfig.ProviderProfile(id, name, baseUrl, apiKey, models, pinned))
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun serializeProviders(list: List<AiConfig.ProviderProfile>): String {
        val dtos = list.map { p ->
            ProviderDto(
                id = p.id,
                name = p.name,
                baseUrl = p.baseUrl,
                apiKey = p.apiKey,
                models = p.models.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                pinned = p.pinned
            )
        }
        return gson.toJson(dtos)
    }

    fun saveProvider(profile: AiConfig.ProviderProfile): AiConfig.ProviderProfile {
        ensureProvidersMigrated()
        val current = getProviders().toMutableList()
        val normalized = profile.copy(
            id = profile.id.trim().ifBlank { UUID.randomUUID().toString() },
            name = profile.name.trim(),
            baseUrl = profile.baseUrl.trim(),
            apiKey = profile.apiKey.trim(),
            models = profile.models.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        )
        val idx = current.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) {
            current[idx] = normalized
        } else {
            current.add(normalized)
        }

        val activeId = store.getString(KEY_ACTIVE_PROVIDER_ID, "")
        val activeModel = store.getString(KEY_ACTIVE_MODEL_ID, "")
        val activeStillValid = current.any { it.id == activeId && (it.apiKey.isNotBlank() || it.baseUrl.isNotBlank()) }
        val shouldActivate = activeId == normalized.id ||
            (!activeStillValid && (normalized.apiKey.isNotBlank() || normalized.baseUrl.isNotBlank()))

        val chosenModel = if (shouldActivate) {
            when {
                activeId == normalized.id && activeModel.isNotBlank() &&
                    (normalized.models.isEmpty() || normalized.models.contains(activeModel)) -> activeModel
                normalized.models.isNotEmpty() -> normalized.models.first()
                else -> ""
            }
        } else {
            activeModel
        }

        val serialized = serializeProviders(current)
        store.edit {
            putString(KEY_PROVIDERS_V2, serialized)
            if (shouldActivate) {
                putString(KEY_ACTIVE_PROVIDER_ID, normalized.id)
                putString(KEY_ACTIVE_MODEL_ID, chosenModel)
                putString(KEY_API_KEY, normalized.apiKey)
                putString(KEY_BASE_URL, normalized.baseUrl.ifBlank { DEFAULT_BASE_URL })
                putString(KEY_MODEL, chosenModel.ifBlank { DEFAULT_MODEL })
                putString(KEY_LEGACY_ACTIVE_PROVIDER, normalized.name)
            }
        }
        return normalized
    }

    fun deleteProvider(providerId: String) {
        ensureProvidersMigrated()
        val remaining = getProviders().filterNot { it.id == providerId }
        val wasActive = store.getString(KEY_ACTIVE_PROVIDER_ID, "") == providerId
        val fallback = if (wasActive) {
            remaining.firstOrNull { it.apiKey.isNotBlank() } ?: remaining.firstOrNull()
        } else {
            null
        }

        val serialized = serializeProviders(remaining)
        store.edit {
            putString(KEY_PROVIDERS_V2, serialized)
            if (wasActive) {
                if (fallback != null) {
                    val m = fallback.models.firstOrNull().orEmpty()
                    putString(KEY_ACTIVE_PROVIDER_ID, fallback.id)
                    putString(KEY_ACTIVE_MODEL_ID, m)
                    putString(KEY_API_KEY, fallback.apiKey)
                    putString(KEY_BASE_URL, fallback.baseUrl.ifBlank { DEFAULT_BASE_URL })
                    putString(KEY_MODEL, m.ifBlank { DEFAULT_MODEL })
                    putString(KEY_LEGACY_ACTIVE_PROVIDER, fallback.name)
                } else {
                    putString(KEY_ACTIVE_PROVIDER_ID, "")
                    putString(KEY_ACTIVE_MODEL_ID, "")
                    putString(KEY_API_KEY, "")
                    putString(KEY_BASE_URL, DEFAULT_BASE_URL)
                    putString(KEY_MODEL, DEFAULT_MODEL)
                    putString(KEY_LEGACY_ACTIVE_PROVIDER, "")
                }
            }
        }
    }

    fun toggleProviderPinned(providerId: String) {
        val current = getProviders().map { p ->
            if (p.id == providerId) p.copy(pinned = !p.pinned) else p
        }
        store.edit {
            putString(KEY_PROVIDERS_V2, serializeProviders(current))
        }
    }

    fun getActiveProviderId(): String {
        ensureProvidersMigrated()
        return store.getString(KEY_ACTIVE_PROVIDER_ID, "")
    }

    fun getActiveModelId(): String {
        ensureProvidersMigrated()
        val saved = store.getString(KEY_ACTIVE_MODEL_ID, "").trim()
        if (saved.isNotBlank()) return saved
        return getActiveProvider()?.models?.firstOrNull()
            ?: store.getString(KEY_MODEL, "").trim()
    }

    fun getActiveProvider(): AiConfig.ProviderProfile? {
        val list = getProviders()
        if (list.isEmpty()) return null
        val id = store.getString(KEY_ACTIVE_PROVIDER_ID, "")
        return list.firstOrNull { it.id == id }
            ?: list.firstOrNull { it.apiKey.isNotBlank() }
            ?: list.first()
    }

    fun setActiveModel(providerId: String, model: String) {
        ensureProvidersMigrated()
        val providers = getProviders().toMutableList()
        val idx = providers.indexOfFirst { it.id == providerId }
        if (idx < 0) return

        var target = providers[idx]
        val trimmedModel = model.trim()
        val listChanged = trimmedModel.isNotBlank() && !target.models.contains(trimmedModel)
        if (listChanged) {
            target = target.copy(models = target.models + trimmedModel)
            providers[idx] = target
        }

        store.edit {
            if (listChanged) {
                putString(KEY_PROVIDERS_V2, serializeProviders(providers))
            }
            putString(KEY_ACTIVE_PROVIDER_ID, target.id)
            putString(KEY_ACTIVE_MODEL_ID, trimmedModel)
            putString(KEY_API_KEY, target.apiKey)
            putString(KEY_BASE_URL, target.baseUrl.ifBlank { DEFAULT_BASE_URL })
            putString(KEY_MODEL, trimmedModel.ifBlank { DEFAULT_MODEL })
            putString(KEY_LEGACY_ACTIVE_PROVIDER, target.name)
        }
    }

    // ==================== 系统提示词与楼层/功能开关 ====================

    fun getMaxFloors(): Int {
        val raw = store.getInt(KEY_MAX_FLOORS, DEFAULT_MAX_FLOORS)
        return raw.coerceIn(MIN_MAX_FLOORS, MAX_MAX_FLOORS)
    }

    fun setMaxFloors(floors: Int) {
        store.edit {
            putInt(KEY_MAX_FLOORS, floors.coerceIn(MIN_MAX_FLOORS, MAX_MAX_FLOORS))
        }
    }

    fun getDefaultSummaryScope(): SummaryScope {
        val raw = store.getString(KEY_DEFAULT_SCOPE, DEFAULT_SUMMARY_SCOPE.name).trim()
        return SummaryScope.values().firstOrNull { it.name == raw } ?: DEFAULT_SUMMARY_SCOPE
    }

    fun setDefaultSummaryScope(scope: SummaryScope) {
        store.edit {
            putString(KEY_DEFAULT_SCOPE, scope.name)
        }
    }

    fun isShowReasoningEnabled(): Boolean =
        store.getBoolean(KEY_SHOW_REASONING, true)

    fun setShowReasoningEnabled(enabled: Boolean) {
        store.edit { putBoolean(KEY_SHOW_REASONING, enabled) }
    }

    fun isVisionEnabled(): Boolean =
        store.getBoolean(KEY_VISION_ENABLED, false)

    fun setVisionEnabled(enabled: Boolean) {
        store.edit { putBoolean(KEY_VISION_ENABLED, enabled) }
    }

    fun isFilterSpamEnabled(): Boolean =
        store.getBoolean(KEY_FILTER_SPAM, true)

    fun setFilterSpamEnabled(enabled: Boolean) {
        store.edit { putBoolean(KEY_FILTER_SPAM, enabled) }
    }

    fun isCustomSystemPrompt(): Boolean {
        ensureSystemPromptMigrated()
        if (!store.getBoolean(KEY_SYSTEM_PROMPT_USER_EDITED, false)) return false
        val saved = store.getString(KEY_SYSTEM_PROMPT, "").trim()
        return saved.isNotBlank() && saved != DEFAULT_SYSTEM_PROMPT.trim()
    }

    fun saveSystemPrompt(prompt: String) {
        val trimmed = prompt.trim()
        if (trimmed.isBlank() || trimmed == DEFAULT_SYSTEM_PROMPT.trim()) {
            resetSystemPrompt()
            return
        }
        store.edit {
            putString(KEY_SYSTEM_PROMPT, trimmed)
            putBoolean(KEY_SYSTEM_PROMPT_USER_EDITED, true)
            putBoolean(KEY_SYSTEM_PROMPT_MIGRATED_V2, true)
        }
    }

    fun resetSystemPrompt() {
        store.edit {
            putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT)
            putBoolean(KEY_SYSTEM_PROMPT_USER_EDITED, false)
            putBoolean(KEY_SYSTEM_PROMPT_MIGRATED_V2, true)
        }
    }

    // ==================== 快捷词管理 ====================

    fun getQuickPrompts(): List<AiConfig.QuickPrompt> {
        val raw = store.getString(KEY_QUICK_PROMPTS, "")
        if (raw.isBlank()) return DEFAULT_QUICK_PROMPTS
        return try {
            val root = JsonParser.parseString(raw)
            if (!root.isJsonArray) return DEFAULT_QUICK_PROMPTS
            val list = mutableListOf<AiConfig.QuickPrompt>()
            for (elem in root.asJsonArray) {
                if (!elem.isJsonObject) continue
                val dto = gson.fromJson(elem, QuickPromptDto::class.java) ?: continue
                val label = dto.label?.trim().orEmpty()
                val prompt = dto.prompt?.trim().orEmpty()
                if (label.isNotBlank() && prompt.isNotBlank()) {
                    val id = dto.id?.trim().orEmpty().ifBlank { UUID.randomUUID().toString() }
                    list.add(AiConfig.QuickPrompt(id, label, prompt, dto.enabled ?: true))
                }
            }
            if (list.isEmpty()) DEFAULT_QUICK_PROMPTS else list
        } catch (_: Exception) {
            DEFAULT_QUICK_PROMPTS
        }
    }

    fun saveQuickPrompts(list: List<AiConfig.QuickPrompt>) {
        val dtos = list.mapNotNull { item ->
            val label = item.label.trim()
            val prompt = item.prompt.trim()
            if (label.isBlank() || prompt.isBlank()) return@mapNotNull null
            QuickPromptDto(
                id = item.id.trim().ifBlank { UUID.randomUUID().toString() },
                label = label,
                prompt = prompt,
                enabled = item.enabled
            )
        }
        store.edit {
            putString(KEY_QUICK_PROMPTS, gson.toJson(dtos))
        }
    }

    fun resetQuickPrompts() {
        store.edit { remove(KEY_QUICK_PROMPTS) }
    }

    // ==================== 会话记录上限 ====================

    fun getMaxHistoryCount(): Int =
        store.getInt(KEY_MAX_HISTORY_COUNT, DEFAULT_MAX_HISTORY_COUNT).coerceIn(MIN_HISTORY_COUNT, MAX_HISTORY_COUNT)

    fun setMaxHistoryCount(count: Int) {
        store.edit {
            putInt(KEY_MAX_HISTORY_COUNT, count.coerceIn(MIN_HISTORY_COUNT, MAX_HISTORY_COUNT))
        }
    }
}

/**
 * Android 宿主进程本地配置入口（纯本地 SharedPreferences，零跨进程延迟）。
 */
object AiConfig {
    const val PREF_NAME = "heybox_ai_local_cache"

    const val DEFAULT_BASE_URL = AiConfigStore.DEFAULT_BASE_URL
    const val DEFAULT_MODEL = AiConfigStore.DEFAULT_MODEL
    const val DEFAULT_MAX_FLOORS = AiConfigStore.DEFAULT_MAX_FLOORS
    val DEFAULT_SUMMARY_SCOPE: SummaryScope = AiConfigStore.DEFAULT_SUMMARY_SCOPE
    const val MODULE_VERSION = AiConfigStore.MODULE_VERSION
    const val REPO_URL = AiConfigStore.REPO_URL
    const val DEFAULT_SYSTEM_PROMPT = AiConfigStore.DEFAULT_SYSTEM_PROMPT

    val PRESET_TEMPLATES: List<ProviderTemplate> = AiConfigStore.PRESET_TEMPLATES

    data class ConfigData(
        val baseUrl: String = DEFAULT_BASE_URL,
        val apiKey: String = "",
        val model: String = DEFAULT_MODEL,
        val maxFloors: Int = DEFAULT_MAX_FLOORS,
        val defaultScope: SummaryScope = DEFAULT_SUMMARY_SCOPE,
        val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
        val showReasoning: Boolean = true,
        val visionEnabled: Boolean = false,
        val filterSpam: Boolean = true
    )

    data class ProviderProfile(
        val id: String,
        val name: String,
        val baseUrl: String,
        val apiKey: String,
        val models: List<String> = emptyList(),
        val pinned: Boolean = false
    )

    data class ProviderTemplate(
        val name: String,
        val baseUrl: String,
        val defaultModel: String
    )

    data class QuickPrompt(
        val id: String,
        val label: String,
        val prompt: String,
        val enabled: Boolean = true
    )

    fun getPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun store(context: Context): AiConfigStore =
        AiConfigStore(SharedPreferencesKeyValueStore(getPrefs(context)))

    fun load(context: Context): ConfigData = store(context).load()
    fun ensureProvidersMigrated(context: Context) = store(context).ensureProvidersMigrated()
    fun getProviders(context: Context): List<ProviderProfile> = store(context).getProviders()
    fun saveProvider(context: Context, profile: ProviderProfile): ProviderProfile = store(context).saveProvider(profile)
    fun deleteProvider(context: Context, providerId: String) = store(context).deleteProvider(providerId)
    fun toggleProviderPinned(context: Context, providerId: String) = store(context).toggleProviderPinned(providerId)
    fun getActiveProviderId(context: Context): String = store(context).getActiveProviderId()
    fun getActiveModelId(context: Context): String = store(context).getActiveModelId()
    fun getActiveProvider(context: Context): ProviderProfile? = store(context).getActiveProvider()
    fun setActiveModel(context: Context, providerId: String, model: String) = store(context).setActiveModel(providerId, model)

    fun getMaxFloors(context: Context): Int = store(context).getMaxFloors()
    fun setMaxFloors(context: Context, floors: Int) = store(context).setMaxFloors(floors)
    fun getDefaultSummaryScope(context: Context): SummaryScope = store(context).getDefaultSummaryScope()
    fun setDefaultSummaryScope(context: Context, scope: SummaryScope) = store(context).setDefaultSummaryScope(scope)
    fun isShowReasoningEnabled(context: Context): Boolean = store(context).isShowReasoningEnabled()
    fun setShowReasoningEnabled(context: Context, enabled: Boolean) = store(context).setShowReasoningEnabled(enabled)
    fun isVisionEnabled(context: Context): Boolean = store(context).isVisionEnabled()
    fun setVisionEnabled(context: Context, enabled: Boolean) = store(context).setVisionEnabled(enabled)
    fun isFilterSpamEnabled(context: Context): Boolean = store(context).isFilterSpamEnabled()
    fun setFilterSpamEnabled(context: Context, enabled: Boolean) = store(context).setFilterSpamEnabled(enabled)

    fun isCustomSystemPrompt(context: Context): Boolean = store(context).isCustomSystemPrompt()
    fun saveSystemPrompt(context: Context, prompt: String) = store(context).saveSystemPrompt(prompt)
    fun resetSystemPrompt(context: Context) = store(context).resetSystemPrompt()

    fun getQuickPrompts(context: Context): List<QuickPrompt> = store(context).getQuickPrompts()
    fun saveQuickPrompts(context: Context, list: List<QuickPrompt>) = store(context).saveQuickPrompts(list)
    fun resetQuickPrompts(context: Context) = store(context).resetQuickPrompts()

    fun getMaxHistoryCount(context: Context): Int = store(context).getMaxHistoryCount()
    fun setMaxHistoryCount(context: Context, count: Int) = store(context).setMaxHistoryCount(count)
}
