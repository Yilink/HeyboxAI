package io.github.yilink1.heyboxai.hook

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class HtmlJsonAndRepositoryTest {

    @Before
    fun resetRepo() {
        HeyboxDataRepository.clearAll()
    }

    @After
    fun tearDownRepo() {
        HeyboxDataRepository.clearAll()
    }

    @Test
    fun htmlCleanerPreservesEmoticonsPrefersDataOriginalAndSeparatesTableCells() {
        val raw = """<p>看看这个 (∠・ω< )⌒☆ &amp;lt;tag&amp;gt; <img src="https://img.heybox.cn/placeholder.gif" data-original="https://img.heybox.cn/real.png" /></p><table><tr><td>列1</td><td>列2</td></tr></table><br/>第二行 &#39;ok&#39;"""
        val imgs = HtmlCleaner.extractImgTagUrls(raw)
        assertEquals(listOf("https://img.heybox.cn/real.png"), imgs)

        val cleaned = HtmlCleaner.cleanHtml(raw)
        assertTrue(cleaned.contains("(∠・ω< )⌒☆"))
        assertTrue(cleaned.contains("&lt;tag&gt;"))
        assertTrue(cleaned.contains("列1 列2"))
        assertTrue(cleaned.contains("第二行 'ok'"))
        assertFalse(cleaned.contains("\uFFFC"))
    }

    @Test
    fun webViewParseJsStringDecodesJsonStrings() {
        assertEquals("C:\\new\\folder", WebViewContentExtractor.parseJsString("\"C:\\\\new\\\\folder\""))
        assertEquals("中文测试", WebViewContentExtractor.parseJsString("\"\\u4e2d\\u6587\\u6d4b\\u8bd5\""))
        assertEquals("", WebViewContentExtractor.parseJsString("null"))
    }

    @Test
    fun snifferSuppressionIsRequestScopedAndNeverBlocksHostSortSwitch() {
        val pluginPage2Suppressed = AtomicBoolean(false)
        val hostPage1Suppressed = AtomicBoolean(true)
        val otherPostSuppressed = AtomicBoolean(true)
        val otherThreadLocalSuppressed = AtomicBoolean(true)

        SnifferSuppression.withMainPageSuppressed(linkId = "123", page = "2", cursor = "cur_9") {
            assertTrue(SnifferSuppression.isCurrentThreadSuppressed())
            val t = Thread {
                // 模拟 OkHttp 异步线程与宿主 UI 线程并发
                otherThreadLocalSuppressed.set(SnifferSuppression.isCurrentThreadSuppressed())
                pluginPage2Suppressed.set(
                    SnifferSuppression.isUrlSuppressed("https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=123&page=2&lastval=cur_9")
                )
                hostPage1Suppressed.set(
                    SnifferSuppression.isUrlSuppressed("https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=123&page=1&sort_filter=time_desc")
                )
                otherPostSuppressed.set(
                    SnifferSuppression.isUrlSuppressed("https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=999&page=2")
                )
            }
            t.start()
            t.join()
        }

        assertTrue(pluginPage2Suppressed.get())
        assertFalse(hostPage1Suppressed.get())
        assertFalse(otherPostSuppressed.get())
        assertFalse(otherThreadLocalSuppressed.get())
        assertFalse(SnifferSuppression.isCurrentThreadSuppressed())

        val pluginSubSuppressed = AtomicBoolean(false)
        val otherSubSuppressed = AtomicBoolean(true)
        SnifferSuppression.withSubCommentSuppressed(commentId = "9001") {
            val t = Thread {
                pluginSubSuppressed.set(
                    SnifferSuppression.isUrlSuppressed("https://api.xiaoheihe.cn/bbs/app/comment/sub/comments?link_id=123&comment_id=9001")
                )
                otherSubSuppressed.set(
                    SnifferSuppression.isUrlSuppressed("https://api.xiaoheihe.cn/bbs/app/comment/sub/comments?link_id=123&comment_id=9002")
                )
            }
            t.start()
            t.join()
        }
        assertTrue(pluginSubSuppressed.get())
        assertFalse(otherSubSuppressed.get())

        assertTrue(HeyboxNetworkSniffer.isTargetUrl("https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=123"))
        assertTrue(HeyboxNetworkSniffer.isTargetUrl("https://api.xiaoheihe.cn/bbs/app/comment/sub/reply_list?link_id=123"))
        assertFalse(HeyboxNetworkSniffer.isTargetUrl("https://api.xiaoheihe.cn/bbs/app/comment/sub/reply?link_id=123"))
    }

    @Test
    fun repositoryParsesWrappedCommentArrayHandlesJsonNullsAndClearsOnSortSwitch() {
        val postUrl = "https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=987654&page=1&sort_filter=hot"
        val json = """
            {
              "result": {
                "link": {
                  "link_id": "987654",
                  "title": "黑神话测试帖",
                  "web_url": null,
                  "content": [
                    {"type": "text", "text": "正文第一段"},
                    {"type": "image", "origin_url": "https://img.heybox.cn/post_hero.jpg"}
                  ],
                  "user": {"username": "楼主大大"},
                  "comments_num": 42
                },
                "tree": [
                  {
                    "comment": [
                      {
                        "commentid": "1001",
                        "floor_num": "12楼",
                        "text": "<a href=\"#\">@楼主</a> 真实体验很好",
                        "user": {"username": "热心玩家"},
                        "praise_num": 25,
                        "media": null,
                        "imgs": ["https://img.heybox.cn/c1001.jpg"]
                      },
                      {
                        "commentid": "1002",
                        "text": "同感",
                        "user": {"username": "附议者"},
                        "reply_user": {},
                        "reply_user_name": "热心玩家"
                      }
                    ]
                  },
                  {
                    "comment": [
                      {
                        "commentid": "2001",
                        "floor_num": 2,
                        "text": "纯文字楼层",
                        "user": {"username": "路人"},
                        "media": null,
                        "images": []
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        HeyboxDataRepository.onNetworkResponse(postUrl, json)

        val post = HeyboxDataRepository.getPost("987654")
        assertNotNull(post)
        assertEquals("黑神话测试帖", post!!.title)
        assertEquals("", post.pageUrl)
        assertEquals(listOf("https://img.heybox.cn/post_hero.jpg"), post.imageUrls)

        val comments = HeyboxDataRepository.getComments("987654")
        assertEquals(2, comments.size)
        assertEquals(12, comments[0].floorNo)
        assertTrue(comments[0].hasMedia)
        assertEquals(listOf("https://img.heybox.cn/c1001.jpg"), comments[0].imageUrls)
        assertEquals(1, comments[0].subReplies.size)
        assertEquals("热心玩家", comments[0].subReplies[0].replyTo)
        assertFalse(comments[1].hasMedia)

        HeyboxDataRepository.onNetworkResponse(
            "https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=987654&page=2&sort_filter=time_desc",
            """{"result":{"link_id":"987654","tree":[]}}"""
        )
        assertEquals("hot", HeyboxDataRepository.getSortFilter("987654"))

        HeyboxDataRepository.onNetworkResponse(
            "https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=987654&page=1&sort_filter=time_desc",
            """{"result":{"link_id":"987654","tree":[]}}"""
        )
        assertEquals("time_desc", HeyboxDataRepository.getSortFilter("987654"))
        assertTrue(HeyboxDataRepository.getComments("987654").isEmpty())
    }

    @Test
    fun repositoryParsesSubCommentUsingUrlCommentIdFallback() {
        HeyboxDataRepository.onNetworkResponse(
            "https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=55555&page=1",
            """{"result":{"link_id":"55555","comments":[{"comment_id":"9001","floor_num":1,"text":"主评","user":{"username":"A"}}]}}"""
        )
        HeyboxDataRepository.onNetworkResponse(
            "https://api.xiaoheihe.cn/bbs/app/comment/sub/comments?link_id=55555&comment_id=9001",
            """{"result":{"comments":[{"commentid":"9002","text":"展开楼中楼","user":{"username":"B"}}]}}"""
        )

        val comments = HeyboxDataRepository.getComments("55555")
        assertEquals(1, comments.size)
        assertEquals(1, comments[0].subReplies.size)
        assertEquals("展开楼中楼", comments[0].subReplies[0].content)
    }

    @Test
    fun requestGuardExtractsHttpCodesAndTripsOnRateLimit() {
        assertEquals(429, RequestGuard.httpCode(RuntimeException("HTTP/1.1 429 Too Many Requests")))
        assertEquals(403, RequestGuard.httpCode(RuntimeException("HTTP 403 Forbidden")))
        assertTrue(RequestGuard.isRateLimitOrBlocked(RuntimeException("HTTP 429")))

        val breaker = RequestGuard.Breaker(maxConsecutiveFailures = 3)
        assertFalse(breaker.onFailure(RuntimeException("timeout")))
        assertFalse(breaker.onFailure(RuntimeException("timeout")))
        assertTrue(breaker.onFailure(RuntimeException("timeout")))

        val rateLimitBreaker = RequestGuard.Breaker(maxConsecutiveFailures = 3)
        assertTrue(rateLimitBreaker.onFailure(RuntimeException("HTTP 429")))
    }

    @Test
    fun totalCommentCountExtractedFromNestedStatsJsonAndInteractStatsModel() {
        HeyboxDataRepository.onNetworkResponse(
            "https://api.xiaoheihe.cn/bbs/app/link/tree?link_id=777888&page=1",
            """{"result":{"link_id":"777888","link":{"title":"测试贴","stats":{"comment_num":128}}}}"""
        )
        assertEquals(128, HeyboxDataRepository.getPost("777888")?.totalComments)

        val fakeStats = object {
            @Suppress("unused")
            fun getCommentCnt(): Int = 42
        }
        val fakeModel = object {
            @Suppress("unused")
            fun getInteractStats(): Any = fakeStats
        }
        assertEquals(42, HostPostReflector.extractTotalCommentCount(fakeModel))
    }

    @Test
    fun pageUrlSanitizerDropsLocalTemplatesAndStripsQuerySecrets() {
        val leakedLocal = "file:///data/user/0/com.max.xiaoheihe/files/web_link/web_link.html" +
            "?_rnd=14%3A13B826D6&os_version=15&hkey=8F680FBB&heybox_id=77758193&device_info=24117RK2CC&imei=bcd5acc2aabfd524"
        assertEquals("", PostPromptFormatter.sanitizePageUrl(leakedLocal))

        val formatted = PostPromptFormatter.formatPostMainBody(
            title = "测试标题",
            body = "测试正文内容超过十二个字符长度",
            pageUrl = leakedLocal
        )
        assertFalse(formatted.contains("文章网页来源"))
        assertFalse(formatted.contains("heybox_id"))
        assertFalse(formatted.contains("imei"))
        assertFalse(formatted.contains("file://"))

        // 内部域名与本地地址均拒绝
        assertEquals("", PostPromptFormatter.sanitizePageUrl("https://api.xiaoheihe.cn/v3/bbs/app/link?heybox_id=123"))
        assertEquals("", PostPromptFormatter.sanitizePageUrl("https://img.max-c.com/web_link.html?imei=abc"))
        assertEquals("", PostPromptFormatter.sanitizePageUrl("http://127.0.0.1:8080/test?a=1"))

        // 公开外链剥离 userinfo、query 和 fragment，仅保留干净路径
        assertEquals(
            "https://store.steampowered.com/app/1245620/ELDEN_RING/",
            PostPromptFormatter.sanitizePageUrl("https://user:pass@store.steampowered.com/app/1245620/ELDEN_RING/?heybox_id=99&utm_source=x#top")
        )

        // WebView 本地模板标题（无 <title> 时 Chromium 回退为含敏感参数的文件名）必须被拦截
        assertEquals(
            "",
            PostPromptFormatter.sanitizeWebTitle("web_link.html?_rnd=14%3A70DE87AF&hkey=F764D70F&heybox_id=77758193&device_info=24117RK2CC&imei=bcd5acc2aabfd524")
        )
        assertEquals("", PostPromptFormatter.sanitizeWebTitle("file:///data/user/0/com.max.xiaoheihe/files/a.html"))
        assertEquals("", PostPromptFormatter.sanitizeWebTitle("https://example.com/article?a=1"))
        assertEquals("黑神话：悟空 全成就攻略", PostPromptFormatter.sanitizeWebTitle("黑神话：悟空 全成就攻略"))

        // 诊断摘要不应暴露具体 linkId
        HeyboxDataRepository.lastActiveLinkId = "196887335"
        val diag = HeyboxDataRepository.diagnosticsSummary()
        assertFalse(diag.contains("196887335"))
        assertTrue(diag.contains("lastLinkId=yes(len=9)"))
    }
}
