package io.github.yilink1.heyboxai.ui

import io.github.yilink1.heyboxai.ai.AiClient
import io.github.yilink1.heyboxai.hook.SummaryScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCancelSettlerTest {

    @Test
    fun partialOutputOnCancelCommitsAndRequestsPersist() {
        val prevMessages = listOf(
            AiClient.Message("user", "总结本帖"),
            AiClient.Message("assistant", "第一轮总结")
        )
        val prevReasonings = listOf("", "第一轮思考")

        val outcome = SessionCancelSettler.settle(
            baseMessages = prevMessages,
            baseReasonings = prevReasonings,
            revertMessages = prevMessages,
            revertReasonings = prevReasonings,
            revertStatus = "总结完成 · 前 20 楼",
            currentScope = SummaryScope.TOP_20,
            pinnedScope = SummaryScope.TOP_50,
            question = "大家争议最大的是什么？",
            partialReply = "目前评论区主要分两派...",
            partialReasoning = "正在归纳争议焦点"
        )

        assertTrue(outcome.committedPartial)
        assertTrue(outcome.shouldPersist)
        assertEquals(4, outcome.snapshot.messages.size)
        assertEquals(AiClient.Message("user", "大家争议最大的是什么？"), outcome.snapshot.messages[2])
        assertEquals(AiClient.Message("assistant", "目前评论区主要分两派..."), outcome.snapshot.messages[3])
        assertEquals(listOf("", "第一轮思考", "", "正在归纳争议焦点"), outcome.snapshot.reasonings)
        assertEquals(SummaryScope.TOP_50, outcome.snapshot.lastScope)
        assertEquals("前 50 楼 · 已停止", outcome.snapshot.statusText)
    }

    @Test
    fun emptyReplyDuringRegenerateRollsBackPreviousTurn() {
        // regenerateLast 已先从 baseMessages 移除最后一轮，并把原对话存进 revertMessages
        val baseAfterStrip = listOf(
            AiClient.Message("user", "第一问"),
            AiClient.Message("assistant", "第一答")
        )
        val baseReasoningsAfterStrip = listOf("", "第一轮思考")

        val backupMessages = baseAfterStrip + listOf(
            AiClient.Message("user", "第二问"),
            AiClient.Message("assistant", "上一版有效第二答")
        )
        val backupReasonings = baseReasoningsAfterStrip + listOf("", "第二轮原思考")

        val outcome = SessionCancelSettler.settle(
            baseMessages = baseAfterStrip,
            baseReasonings = baseReasoningsAfterStrip,
            revertMessages = backupMessages,
            revertReasonings = backupReasonings,
            revertStatus = "回答完成 · 前 20 楼",
            currentScope = SummaryScope.TOP_20,
            pinnedScope = SummaryScope.TOP_20,
            question = "第二问",
            partialReply = "",
            partialReasoning = "刚思考了一半但未吐正文"
        )

        assertFalse(outcome.committedPartial)
        assertFalse(outcome.shouldPersist)
        assertEquals(backupMessages, outcome.snapshot.messages)
        assertEquals(backupReasonings, outcome.snapshot.reasonings)
        assertEquals(SummaryScope.TOP_20, outcome.snapshot.lastScope)
        assertEquals("回答完成 · 前 20 楼", outcome.snapshot.statusText)
    }

    @Test
    fun partialReplyDuringRegenerateCommitsNewAnswerInsteadOfOldBackup() {
        val baseAfterStrip = emptyList<AiClient.Message>()
        val backupMessages = listOf(
            AiClient.Message("user", "总结本帖"),
            AiClient.Message("assistant", "旧版回答")
        )

        val outcome = SessionCancelSettler.settle(
            baseMessages = baseAfterStrip,
            baseReasonings = emptyList(),
            revertMessages = backupMessages,
            revertReasonings = listOf("", ""),
            revertStatus = "总结完成 · 全帖讨论",
            currentScope = SummaryScope.ALL_LOADED,
            pinnedScope = SummaryScope.ALL_LOADED,
            question = "总结本帖",
            partialReply = "新版回答的前半段",
            partialReasoning = ""
        )

        assertTrue(outcome.committedPartial)
        assertTrue(outcome.shouldPersist)
        assertEquals(
            listOf(
                AiClient.Message("user", "总结本帖"),
                AiClient.Message("assistant", "新版回答的前半段")
            ),
            outcome.snapshot.messages
        )
        assertEquals("全帖讨论 · 已停止", outcome.snapshot.statusText)
    }
}
