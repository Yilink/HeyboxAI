package io.github.yilink1.heyboxai.hook

import android.app.Activity
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 外部网页/资讯帖（WebNews）的 WebView 正文异步提取器。
 *
 * 使用面向真实 DOM 的块级遍历提取文本（保留 <header><h1> 标题与段落换行），
 * 规避在离屏 cloneNode 上调用 innerText 导致换行丢失的问题。
 */
object WebViewContentExtractor {

    private const val TAG = "HeyboxAI_WebExtractor"

    private val EXTRACT_JS = """
        (function() {
            try {
                var root = document.querySelector('article') || document.querySelector('main') || document.body;
                if (!root) return "";
                var skipTags = {
                    SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, IFRAME: 1,
                    NAV: 1, FOOTER: 1, SVG: 1, BUTTON: 1, TEMPLATE: 1
                };
                var blockTags = {
                    P: 1, DIV: 1, LI: 1, TR: 1, BLOCKQUOTE: 1, PRE: 1,
                    SECTION: 1, ARTICLE: 1, HEADER: 1, H1: 1, H2: 1, H3: 1, H4: 1, H5: 1, H6: 1
                };
                var out = [];
                function walk(node) {
                    if (!node) return;
                    if (node.nodeType === 3) {
                        var v = node.nodeValue;
                        if (v && v.trim()) out.push(v);
                        return;
                    }
                    if (node.nodeType !== 1) return;
                    var tag = node.tagName;
                    if (skipTags[tag]) return;
                    try {
                        var cs = window.getComputedStyle(node);
                        if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) return;
                    } catch (ignored) {}
                    if (tag === 'BR') {
                        out.push('\n');
                        return;
                    }
                    var isBlock = !!blockTags[tag];
                    if (isBlock) out.push('\n');
                    var children = node.childNodes;
                    for (var i = 0; i < children.length; i++) {
                        walk(children[i]);
                    }
                    if (isBlock) out.push('\n');
                }
                walk(root);
                return out.join('').replace(/[ \t]+\n/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
            } catch (e) {
                return (document.body && (document.body.innerText || document.body.textContent) || "").trim();
            }
        })();
    """.trimIndent()

    fun findWebView(root: View?): WebView? {
        if (root == null) return null
        val list = mutableListOf<WebView>()
        fun scan(v: View) {
            if (v is WebView) {
                list.add(v)
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    scan(v.getChildAt(i))
                }
            }
        }
        scan(root)
        return list.firstOrNull { it.visibility == View.VISIBLE && it.width > 0 && it.height > 0 }
            ?: list.firstOrNull { it.visibility == View.VISIBLE }
            ?: list.firstOrNull()
    }

    suspend fun extract(activity: Activity): WebViewContent? = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext null
        try {
            val decorView = activity.window?.decorView ?: return@withContext null
            val webView = findWebView(decorView) ?: return@withContext null

            val curUrl = PostPromptFormatter.sanitizePageUrl(webView.url.orEmpty())
            val curTitle = PostPromptFormatter.sanitizeWebTitle(webView.title.orEmpty())

            val extractedText = withTimeoutOrNull(2500L) {
                suspendCancellableCoroutine<String> { cont ->
                    webView.evaluateJavascript(EXTRACT_JS) { raw ->
                        if (cont.isActive) {
                            cont.resume(parseJsString(raw))
                        }
                    }
                }
            }.orEmpty()

            Log.i(TAG, "WebView 正文提取完成: titleLen=${curTitle.length}, hasPublicUrl=${curUrl.isNotBlank()}, textLen=${extractedText.length}")
            WebViewContent(url = curUrl, title = curTitle, text = extractedText)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "WebView 提取正文异常: ${t.message}")
            null
        }
    }

    internal fun parseJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null" || raw == "undefined") return ""
        val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull()
        if (parsed != null && parsed.isJsonPrimitive) {
            return runCatching { parsed.asString }.getOrDefault("").trim()
        }
        return raw.trim().trim('"')
    }
}
