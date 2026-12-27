package io.github.yilink1.heyboxai.ui

import io.github.yilink1.heyboxai.ai.AiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileHistoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun savesLoadsReasoningAndPreventsFilenameCollisions() {
        var now = 1_000_000L
        val store = FileHistoryStore(tempFolder.root) { now }

        assertTrue(
            store.save(
                linkId = "post/a:1",
                title = "帖子一",
                scopeName = "TOP_20",
                displayText = "",
                messages = listOf(
                    AiClient.Message("user", "总结"),
                    AiClient.Message("assistant", "这是结论")
                ),
                messageReasonings = listOf("", "先梳理观点")
            )
        )
        now += 1000L
        assertTrue(
            store.save(
                linkId = "post:a/1",
                title = "帖子二",
                scopeName = "ALL_LOADED",
                displayText = "",
                messages = listOf(AiClient.Message("assistant", "帖子二结论"))
            )
        )

        val r1 = store.load("post/a:1")
        val r2 = store.load("post:a/1")
        assertNotNull(r1)
        assertNotNull(r2)
        assertEquals("帖子一", r1!!.title)
        assertEquals("先梳理观点", r1.messageReasonings[1])
        assertEquals("帖子二", r2!!.title)
        assertEquals(2, store.listAll().size)

        val (count, bytes) = store.getStats()
        assertEquals(2, count)
        assertTrue(bytes > 0L)

        assertTrue(store.delete("post/a:1"))
        assertNull(store.load("post/a:1"))
        assertNotNull(store.load("post:a/1"))
    }

    @Test
    fun readsLegacyV1FileAndEnforcesTrueLruEviction() {
        val store = FileHistoryStore(tempFolder.root) { 10_000L }

        val legacyFile = File(tempFolder.root, "123456.json")
        legacyFile.writeText(
            """{"version":1,"linkId":"123456","title":"旧版存档","scope":"TOP_10","messages":[{"role":"assistant","content":"旧内容"}]}""",
            Charsets.UTF_8
        )
        val loadedLegacy = store.load("123456")
        assertNotNull(loadedLegacy)
        assertEquals("旧版存档", loadedLegacy!!.title)
        assertEquals("旧内容", loadedLegacy.messages[0].content)

        val lruDir = tempFolder.newFolder("lru")
        var t = 1_000_000L
        val lruStore = FileHistoryStore(lruDir) { t }
        for (i in 0 until 10) {
            t += 5_000L
            lruStore.save(
                linkId = "id_$i",
                title = "T$i",
                scopeName = "ALL_LOADED",
                displayText = "",
                messages = listOf(AiClient.Message("assistant", "m$i")),
                maxFiles = 10
            )
        }
        t += 5_000L
        assertNotNull(lruStore.load("id_0"))

        t += 5_000L
        lruStore.save(
            linkId = "id_10",
            title = "T10",
            scopeName = "ALL_LOADED",
            displayText = "",
            messages = listOf(AiClient.Message("assistant", "m10")),
            maxFiles = 10
        )

        assertNotNull(lruStore.load("id_0"))
        assertNull(lruStore.load("id_1"))
        assertNotNull(lruStore.load("id_10"))
    }

    @Test
    fun corruptAndEmptyFilesCleanedWhileFutureSchemaPreserved() {
        val store = FileHistoryStore(tempFolder.root) { 100_000L }

        val corrupt = store.hashedCacheFile("broken_1")
        corrupt.writeText("{not valid json", Charsets.UTF_8)
        assertNull(store.load("broken_1"))
        assertFalse(corrupt.exists())

        val emptyFile = store.hashedCacheFile("empty_1")
        emptyFile.writeText("", Charsets.UTF_8)
        assertNull(store.load("empty_1"))
        assertFalse(emptyFile.exists())

        // 高版本 schema（如降级场景）仅跳过读取，绝不破坏性删除
        val futureFile = store.hashedCacheFile("future_1")
        futureFile.writeText(
            """{"version":99,"linkId":"future_1","title":"新版存档","messages":[{"role":"assistant","content":"hi"}]}""",
            Charsets.UTF_8
        )
        assertNull(store.load("future_1"))
        assertTrue(futureFile.exists())

        assertEquals("刚刚", RelativeTimeFormatter.format(90_000L, nowMs = 100_000L))
        assertEquals("5分钟前", RelativeTimeFormatter.format(100_000L - 5 * 60_000L, nowMs = 100_000L))
        assertEquals("2小时前", RelativeTimeFormatter.format(100_000L - 2 * 3600_000L, nowMs = 100_000L))
        assertEquals("1.5 KB", RelativeTimeFormatter.formatSize(1536L))
    }
}
