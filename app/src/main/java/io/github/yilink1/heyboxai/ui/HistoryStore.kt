package io.github.yilink1.heyboxai.ui

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.google.gson.annotations.SerializedName
import io.github.yilink1.heyboxai.ai.AiClient
import io.github.yilink1.heyboxai.config.AiConfigStore
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * 纯 Kotlin 会话历史文件存储引擎（Gson 序列化，零 Android/org.json 依赖，支持 JVM 单元测试）。
 *
 * 特性：
 * - 防冲突哈希文件名（兼容读取旧版 `$safe.json`），严格校验 `savedLinkId == linkId`
 * - 崩溃安全原子写入（绝不在新文件未写妥前删除旧文件，清理遗留 `.tmp`）
 * - 真 LRU：读取命中时刷新文件修改时间，淘汰时按最久未用删除
 * - 损坏隔离：单条畸形消息跳过；高版本 schema 不破坏性删除
 */
class FileHistoryStore(
    private val historyDir: File,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val SCHEMA_V1 = 1
        const val SCHEMA_V2 = 2
        const val CURRENT_VERSION = SCHEMA_V2

        private val SAFE_CHARS_REGEX = Regex("[^A-Za-z0-9_-]")
        private val gson = Gson()
    }

    data class StoredMessage(
        @SerializedName("role") val role: String? = "",
        @SerializedName("content") val content: String? = "",
        @SerializedName("reasoning") val reasoning: String? = ""
    )

    data class HistoryDocument(
        @SerializedName("version") val version: Int = CURRENT_VERSION,
        @SerializedName("linkId") val linkId: String? = "",
        @SerializedName("title") val title: String? = "",
        @SerializedName("scope") val scope: String? = "ALL_LOADED",
        @SerializedName("displayText") val displayText: String? = "",
        @SerializedName("timestamp") val timestamp: Long = 0L,
        @SerializedName("messages") val messages: List<StoredMessage?>? = emptyList()
    )

    data class Record(
        val linkId: String,
        val title: String,
        val scopeName: String,
        val displayText: String,
        val timestamp: Long,
        val messages: List<AiClient.Message>,
        val messageReasonings: List<String> = emptyList()
    )

    private fun ensureDir(): File {
        if (!historyDir.exists()) historyDir.mkdirs()
        return historyDir
    }

    internal fun hashedCacheFile(linkId: String): File {
        val prefix = SAFE_CHARS_REGEX.replace(linkId, "_").take(48).ifBlank { "post" }
        val hash = sha256Hex(linkId).take(12)
        return File(ensureDir(), "${prefix}_${hash}.json")
    }

    internal fun legacyCacheFile(linkId: String): File {
        val safe = SAFE_CHARS_REGEX.replace(linkId, "_").take(120)
        return File(ensureDir(), "$safe.json")
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b))
        }
        return sb.toString()
    }

    fun load(linkId: String, fallbackScopeName: String = "ALL_LOADED"): Record? {
        if (linkId.isBlank()) return null
        val primary = hashedCacheFile(linkId)
        val legacy = legacyCacheFile(linkId)

        val primaryRecord = readAndValidateFile(primary, expectedLinkId = linkId, fallbackScopeName = fallbackScopeName)
        if (primaryRecord != null) {
            runCatching { primary.setLastModified(clock()) }
            return primaryRecord
        }

        if (legacy != primary && legacy.exists()) {
            val legacyRecord = readAndValidateFile(legacy, expectedLinkId = linkId, fallbackScopeName = fallbackScopeName)
            if (legacyRecord != null) {
                runCatching { legacy.setLastModified(clock()) }
                return legacyRecord
            }
        }
        return null
    }

    private fun readAndValidateFile(
        file: File,
        expectedLinkId: String?,
        fallbackScopeName: String
    ): Record? {
        if (!file.exists() || !file.isFile) return null
        if (file.length() == 0L) {
            runCatching { file.delete() }
            return null
        }
        val jsonStr = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            // 瞬态 I/O 失败不删旧文件
            return null
        }

        val doc = try {
            gson.fromJson(jsonStr, HistoryDocument::class.java)
        } catch (_: JsonSyntaxException) {
            // 确认 JSON 损坏才清理
            runCatching { file.delete() }
            return null
        } catch (_: Exception) {
            return null
        }

        if (doc == null) {
            runCatching { file.delete() }
            return null
        }

        // 低于 v1 视为损坏；高于当前版本仅跳过不删除，避免降级丢数据
        if (doc.version < SCHEMA_V1) {
            runCatching { file.delete() }
            return null
        }
        if (doc.version > CURRENT_VERSION) {
            return null
        }

        val savedLinkId = doc.linkId?.trim().orEmpty()
        if (savedLinkId.isBlank()) return null
        if (expectedLinkId != null && savedLinkId != expectedLinkId) {
            // 命中旧版同名冲突文件，拒绝串台
            return null
        }

        val validMsgs = mutableListOf<AiClient.Message>()
        val reasonings = mutableListOf<String>()
        for (m in doc.messages.orEmpty()) {
            val role = m?.role?.trim().orEmpty()
            val content = m?.content.orEmpty()
            val reasoning = m?.reasoning.orEmpty()
            if (role.isNotBlank() && (content.isNotBlank() || reasoning.isNotBlank())) {
                validMsgs.add(AiClient.Message(role, content))
                reasonings.add(reasoning)
            }
        }

        val docDisplayText = doc.displayText.orEmpty()
        if (validMsgs.isEmpty() && docDisplayText.isBlank()) return null

        return Record(
            linkId = savedLinkId,
            title = doc.title.orEmpty(),
            scopeName = doc.scope?.ifBlank { fallbackScopeName } ?: fallbackScopeName,
            displayText = docDisplayText,
            timestamp = if (doc.timestamp > 0L) doc.timestamp else file.lastModified(),
            messages = validMsgs,
            messageReasonings = reasonings
        )
    }

    fun save(
        linkId: String,
        title: String,
        scopeName: String,
        displayText: String,
        messages: List<AiClient.Message>,
        messageReasonings: List<String> = emptyList(),
        maxFiles: Int = AiConfigStore.DEFAULT_MAX_HISTORY_COUNT
    ): Boolean {
        if (linkId.isBlank() || messages.isEmpty()) return false
        val dir = ensureDir()
        val now = clock()

        val storedMsgs = messages.mapIndexed { idx, m ->
            StoredMessage(
                role = m.role,
                content = m.content,
                reasoning = messageReasonings.getOrNull(idx).orEmpty()
            )
        }
        val doc = HistoryDocument(
            version = CURRENT_VERSION,
            linkId = linkId,
            title = title,
            scope = scopeName,
            displayText = displayText,
            timestamp = now,
            messages = storedMsgs
        )

        val targetFile = hashedCacheFile(linkId)
        val tmpFile = File(dir, "${targetFile.name}.tmp")
        val backupFile = File(dir, "${targetFile.name}.bak")

        return try {
            val payload = gson.toJson(doc)
            tmpFile.writeText(payload, Charsets.UTF_8)

            val replaced = if (tmpFile.renameTo(targetFile)) {
                true
            } else {
                // Windows / 部分文件系统 rename 不覆盖已有文件：先移至 .bak 再替换，失败则恢复旧文件
                val hadExisting = targetFile.exists()
                if (backupFile.exists()) backupFile.delete()
                val backedUp = !hadExisting || targetFile.renameTo(backupFile)
                if (backedUp && tmpFile.renameTo(targetFile)) {
                    backupFile.delete()
                    true
                } else {
                    if (hadExisting && backupFile.exists() && !targetFile.exists()) {
                        backupFile.renameTo(targetFile)
                    }
                    tmpFile.delete()
                    false
                }
            }

            if (replaced) {
                runCatching { targetFile.setLastModified(now) }
                // 若存在对应同 linkId 的旧命名文件，平滑清理避免重复条目
                val legacy = legacyCacheFile(linkId)
                if (legacy != targetFile && legacy.exists()) {
                    val legacyRec = readAndValidateFile(legacy, expectedLinkId = linkId, fallbackScopeName = scopeName)
                    if (legacyRec != null) {
                        runCatching { legacy.delete() }
                    }
                }
                trimOldHistory(maxFiles)
            }
            replaced
        } catch (_: Exception) {
            runCatching { tmpFile.delete() }
            false
        }
    }

    fun delete(linkId: String): Boolean {
        if (linkId.isBlank()) return false
        var deleted = false
        val primary = hashedCacheFile(linkId)
        if (primary.exists() && primary.delete()) deleted = true
        File(primary.parentFile, "${primary.name}.tmp").delete()
        File(primary.parentFile, "${primary.name}.bak").delete()

        val legacy = legacyCacheFile(linkId)
        if (legacy != primary && legacy.exists()) {
            val legacyRec = readAndValidateFile(legacy, expectedLinkId = linkId, fallbackScopeName = "ALL_LOADED")
            if (legacyRec != null && legacy.delete()) {
                deleted = true
            }
        }
        return deleted
    }

    fun listAll(): List<Record> {
        val dir = ensureDir()
        val files = dir.listFiles { _, name -> name.endsWith(".json") } ?: return emptyList()
        val byLinkId = LinkedHashMap<String, Record>()
        for (f in files) {
            val rec = readAndValidateFile(f, expectedLinkId = null, fallbackScopeName = "ALL_LOADED") ?: continue
            val existing = byLinkId[rec.linkId]
            if (existing == null || rec.timestamp > existing.timestamp) {
                byLinkId[rec.linkId] = rec
            }
        }
        return byLinkId.values.sortedByDescending { it.timestamp }
    }

    fun getStats(): Pair<Int, Long> {
        val dir = ensureDir()
        val files = dir.listFiles { _, name -> name.endsWith(".json") } ?: return Pair(0, 0L)
        var count = 0
        var bytes = 0L
        for (f in files) {
            val len = f.length()
            if (len > 0L) {
                count++
                bytes += len
            }
        }
        return Pair(count, bytes)
    }

    fun clearAll(): Int {
        val dir = ensureDir()
        val files = dir.listFiles() ?: return 0
        var count = 0
        for (f in files) {
            if (f.isFile && f.delete()) {
                if (f.name.endsWith(".json")) count++
            }
        }
        return count
    }

    fun trimOldHistory(maxFiles: Int) {
        val limit = maxFiles.coerceIn(AiConfigStore.MIN_HISTORY_COUNT, AiConfigStore.MAX_HISTORY_COUNT)
        val dir = ensureDir()

        // 清理异常退出遗留的 .tmp / .bak 文件（采用系统墙钟与文件 OS mtime 比较，避免测试假时钟失效）
        val wallNow = System.currentTimeMillis()
        dir.listFiles { _, name -> name.endsWith(".tmp") || name.endsWith(".bak") }?.forEach { orphan ->
            if (wallNow - orphan.lastModified() > 60_000L) {
                runCatching { orphan.delete() }
            }
        }

        val files = dir.listFiles { _, name -> name.endsWith(".json") } ?: return
        if (files.size <= limit) return

        files.sortBy { it.lastModified() }
        val toDeleteCount = files.size - limit
        for (i in 0 until toDeleteCount) {
            runCatching { files[i].delete() }
        }
    }
}

object RelativeTimeFormatter {
    fun format(timestamp: Long, nowMs: Long = System.currentTimeMillis()): String {
        val diff = (nowMs - timestamp).coerceAtLeast(0L)
        val minutes = diff / (1000L * 60L)
        val hours = minutes / 60L
        val days = hours / 24L

        return when {
            minutes < 1L -> "刚刚"
            minutes < 60L -> "${minutes}分钟前"
            hours < 24L -> "${hours}小时前"
            days < 7L -> "${days}天前"
            else -> "较早前"
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
