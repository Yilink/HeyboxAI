package io.github.yilink1.heyboxai.ui

import android.app.Activity
import android.util.Log
import android.util.LruCache
import android.view.View
import io.github.yilink1.heyboxai.ai.AiClient
import io.github.yilink1.heyboxai.ai.AiPayloadBuilder
import io.github.yilink1.heyboxai.ai.AiUrlNormalizer
import io.github.yilink1.heyboxai.ai.StreamEvent
import io.github.yilink1.heyboxai.config.AiConfig
import io.github.yilink1.heyboxai.hook.ExtractedData
import io.github.yilink1.heyboxai.hook.MainCommentPaginator
import io.github.yilink1.heyboxai.hook.SummaryScope
import io.github.yilink1.heyboxai.hook.XiaoheihePostExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * 聊天会话控制器与防竞态状态机：
 * - 统一管理会话内存缓存（含 lastScope 与推理过程）与异步磁盘历史恢复
 * - 严格按「先取消协程，再切断底层 HTTP」顺序停止任务，杜绝 Stop 误入异常分支
 * - 每轮生成持有独立 taskSeq 与 StreamingBubbleHandle，杜绝双击/清空引发的串台与历史复活
 * - 封装锁存式打字机（支持同步 stop、围栏/表格边界保护、不重复渲染尾帧）
 */
internal class ChatSessionController(
    private val activity: Activity,
    private val linkId: String,
    initialData: ExtractedData,
    private val host: HostCallbacks
) {
    interface HostCallbacks {
        fun getUiPostView(): View
        fun isUiAlive(): Boolean
        fun onGeneratingChanged(generating: Boolean)
        fun onStatusChanged(text: String, isError: Boolean = false)
        fun onScopeRestored(scope: SummaryScope)
        fun onConfigRefreshed(config: AiConfig.ConfigData)
        fun onRebuildMessages(
            messages: List<AiClient.Message>,
            reasonings: List<String>,
            welcomeText: String?,
            showReasoning: Boolean
        )
        fun onAppendUserBubble(displayText: String)
        fun onCreateStreamingBubble(): ChatMessageViews.StreamingBubbleHandle
        fun onFollowScrollBottom()
        fun onRestoreUserInput(text: String)
        fun onNeedApiKey()
    }

    companion object {
        private const val TAG = "HeyboxAI_Session"
        private const val CONTEXT_PREFIX = "以下是话题内容："
        private const val CONTEXT_READY_ACK = "好的，我已经阅读了话题内容。请问你有什么问题？"

        data class SessionData(
            val messages: MutableList<AiClient.Message>,
            val reasonings: MutableList<String>,
            var lastScope: SummaryScope,
            var statusText: String
        )

        private val sessionCache = LruCache<String, SessionData>(20)

        fun removeFromMemoryCache(linkId: String) {
            if (linkId.isNotBlank()) sessionCache.remove(linkId)
        }

        fun clearAllMemoryCache() {
            sessionCache.evictAll()
        }
    }

    private val errorHandler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "coroutine failed", t)
        generating = false
        if (host.isUiAlive()) {
            host.onStatusChanged("出错: ${t.message ?: t.javaClass.simpleName}", isError = true)
            host.onGeneratingChanged(false)
        }
    }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob() + errorHandler)

    var config: AiConfig.ConfigData = AiConfig.load(activity)
        private set
    var currentData: ExtractedData = initialData
        private set
    var currentScope: SummaryScope = initialData.extractedScope
        private set
    var generating: Boolean = false
        private set

    private var streamJob: Job? = null
    private var currentClient: AiClient? = null
    private var activeTypewriter: StreamTypewriter? = null
    private var activeHandle: ChatMessageViews.StreamingBubbleHandle? = null
    private var activeStopSettler: (() -> Unit)? = null
    private var taskSeq: Int = 0
    private var enrichedFilterSpam: Boolean? = null
    private var enrichedMaxFloors: Int = -1

    private val ephemeralSession by lazy {
        SessionData(mutableListOf(), mutableListOf(), currentScope, "")
    }

    val currentSession: SessionData
        get() {
            if (linkId.isBlank()) return ephemeralSession
            var session = sessionCache.get(linkId)
            if (session == null) {
                session = SessionData(mutableListOf(), mutableListOf(), currentScope, "")
                sessionCache.put(linkId, session)
            }
            return session
        }

    fun refreshConfig(): AiConfig.ConfigData {
        config = AiConfig.load(activity)
        host.onConfigRefreshed(config)
        if (currentSession.messages.isEmpty() && !generating) {
            showWelcomeState()
        }
        return config
    }

    fun selectScope(newScope: SummaryScope) {
        if (newScope == currentScope) return
        if (!generating && currentSession.messages.isEmpty()) {
            // 使正在读盘的旧历史恢复失效，避免回写覆盖用户刚选的范围
            taskSeq++
        }
        currentScope = newScope
        currentSession.lastScope = newScope
        if (!generating) {
            host.onStatusChanged("已切换为 ${newScope.label}，可点击下方指令重新分析")
        }
    }

    fun loadSessionIntoView() {
        val session = currentSession
        if (session.messages.isNotEmpty()) {
            currentScope = session.lastScope
            host.onScopeRestored(currentScope)
            host.onRebuildMessages(
                messages = visibleMessages(session.messages),
                reasonings = visibleReasonings(session.messages, session.reasonings),
                welcomeText = null,
                showReasoning = config.showReasoning
            )
            host.onStatusChanged(session.statusText.ifBlank { "就绪 · ${currentScope.label}" })
            return
        }

        // 先展示欢迎占位，再异步读盘恢复历史，避免阻塞主线程；携带 loadSeq 防止与清空操作并发复活
        showWelcomeState()
        if (linkId.isBlank()) return
        val loadSeq = taskSeq
        scope.launch {
            val cached = SummaryHistoryManager.loadHistorySuspend(activity, linkId, currentScope)
            val latestSession = currentSession
            if (loadSeq != taskSeq || !host.isUiAlive() || generating || latestSession.messages.isNotEmpty()) {
                return@launch
            }
            if (cached != null) {
                latestSession.messages.clear()
                latestSession.reasonings.clear()
                if (cached.messages.isNotEmpty()) {
                    latestSession.messages.addAll(cached.messages)
                    for (i in cached.messages.indices) {
                        latestSession.reasonings.add(cached.messageReasonings.getOrNull(i).orEmpty())
                    }
                } else if (cached.displayText.isNotBlank()) {
                    latestSession.messages.add(AiClient.Message("assistant", cached.displayText))
                    latestSession.reasonings.add("")
                }
                currentScope = cached.scope
                latestSession.lastScope = cached.scope
                val relativeTime = SummaryHistoryManager.formatRelativeTime(cached.timestamp)
                latestSession.statusText = "已恢复历史 ($relativeTime)"
                host.onScopeRestored(currentScope)
                host.onRebuildMessages(
                    messages = visibleMessages(latestSession.messages),
                    reasonings = visibleReasonings(latestSession.messages, latestSession.reasonings),
                    welcomeText = null,
                    showReasoning = config.showReasoning
                )
                host.onStatusChanged(latestSession.statusText)
            }
        }
    }

    fun showWelcomeState() {
        val titleText = currentData.title.ifBlank { "本帖讨论" }
        val commentInfo = if (currentData.postTotalComments > 0) " (共 ${currentData.postTotalComments} 条讨论)" else ""
        val welcome = if (config.apiKey.isBlank() && isRemoteAuthRequired(config.baseUrl)) {
            "已载入《$titleText》$commentInfo。\n\n首次使用请点击右上角「设置」配置服务商与 API Key，即可开始帖子总结与追问。"
        } else {
            val visionHint = if (config.visionEnabled) "（已开启看图模式）" else ""
            "已载入《$titleText》$commentInfo$visionHint。点击下方快捷指令或直接输入问题，AI 将为你分析答疑。"
        }
        val session = currentSession
        session.messages.clear()
        session.reasonings.clear()
        session.statusText = "就绪 · ${currentScope.label}"
        host.onRebuildMessages(emptyList(), emptyList(), welcomeText = welcome, showReasoning = config.showReasoning)
        host.onStatusChanged(session.statusText)
    }

    fun clearSession() {
        invalidateTask()
        sessionCache.remove(linkId)
        SummaryHistoryManager.deleteHistory(activity, linkId)
        showWelcomeState()
    }

    /**
     * 重新生成最后一条 AI 回复：先校验 Key 并备份原对话，失败/取消时完整回滚上一条有效回答。
     */
    fun regenerateLast() {
        if (generating) return
        config = AiConfig.load(activity)
        if (config.apiKey.isBlank() && isRemoteAuthRequired(config.baseUrl)) {
            host.onNeedApiKey()
            return
        }
        val session = currentSession
        if (session.messages.isEmpty()) return
        val lastIdx = session.messages.indexOfLast { it.role == "assistant" }
        if (lastIdx <= 0) return
        val prevUser = session.messages[lastIdx - 1]
        if (prevUser.role != "user") return

        val backupMessages = session.messages.toList()
        val backupReasonings = session.reasonings.toList()
        val backupStatus = session.statusText

        session.messages.removeAt(lastIdx)
        if (lastIdx < session.reasonings.size) session.reasonings.removeAt(lastIdx)
        session.messages.removeAt(lastIdx - 1)
        if (lastIdx - 1 < session.reasonings.size) session.reasonings.removeAt(lastIdx - 1)

        host.onRebuildMessages(
            messages = visibleMessages(session.messages),
            reasonings = visibleReasonings(session.messages, session.reasonings),
            welcomeText = null,
            showReasoning = config.showReasoning
        )
        sendMessage(
            question = prevUser.content,
            display = prevUser.content,
            userTyped = false,
            rollbackMessages = backupMessages,
            rollbackReasonings = backupReasonings,
            rollbackStatus = backupStatus
        )
    }

    fun stopTask() {
        val prevJob = streamJob
        val prevClient = currentClient
        val settler = activeStopSettler
        activeStopSettler = null
        activeTypewriter?.stop()
        activeTypewriter = null
        // 关键顺序：先取消协程（置位 Cancelled），再切断底层 HTTP，再在主线程同步收尾气泡避免孤儿视图
        prevJob?.cancel()
        prevClient?.cancelActiveCall()
        settler?.invoke()
        setGenerating(false)
    }

    fun invalidateTask() {
        taskSeq++
        val prevJob = streamJob
        val prevClient = currentClient
        activeStopSettler = null
        activeTypewriter?.stop()
        activeTypewriter = null
        activeHandle?.dispose()
        activeHandle = null
        prevJob?.cancel()
        prevClient?.cancelActiveCall()
        setGenerating(false)
    }

    fun destroy() {
        invalidateTask()
        scope.cancel()
    }

    private fun setGenerating(g: Boolean) {
        generating = g
        host.onGeneratingChanged(g)
    }

    private fun isRemoteAuthRequired(url: String): Boolean =
        !AiUrlNormalizer.isLocalEndpoint(url)

    fun sendMessage(
        question: String,
        display: String = question,
        userTyped: Boolean = false,
        rollbackMessages: List<AiClient.Message>? = null,
        rollbackReasonings: List<String>? = null,
        rollbackStatus: String? = null
    ) {
        if (question.isBlank()) return
        if (generating) return
        config = AiConfig.load(activity)
        if (config.apiKey.isBlank() && isRemoteAuthRequired(config.baseUrl)) {
            if (userTyped) host.onRestoreUserInput(question)
            host.onNeedApiKey()
            return
        }

        // 若上次任务存在尚未彻底清理的句柄，先同步收尾，避免残留孤儿气泡
        val staleSettler = activeStopSettler
        if (staleSettler != null) {
            activeStopSettler = null
            staleSettler.invoke()
        }
        val prevJob = streamJob
        val prevClient = currentClient
        activeTypewriter?.stop()
        activeTypewriter = null
        activeHandle?.dispose()
        activeHandle = null
        prevJob?.cancel()
        prevClient?.cancelActiveCall()

        val id = ++taskSeq
        val pinnedScope = currentScope
        val session = currentSession
        val baseMessages = session.messages.toList()
        val baseReasonings = session.reasonings.toList()
        val revertMessages = rollbackMessages ?: baseMessages
        val revertReasonings = rollbackReasonings ?: baseReasonings
        val revertStatus = rollbackStatus ?: session.statusText

        setGenerating(true)

        streamJob = scope.launch {
            if (!host.isUiAlive() || id != taskSeq) return@launch
            host.onAppendUserBubble(display)
            val bubbleHandle = host.onCreateStreamingBubble()
            activeHandle = bubbleHandle
            bubbleHandle.showThinking("思考中")
            host.onStatusChanged("正在整理帖子讨论...")
            host.onFollowScrollBottom()

            val replySb = StringBuilder()
            val reasoningSb = StringBuilder()
            val newConversation = baseMessages.toMutableList()
            val newReasonings = baseReasonings.toMutableList()
            var client: AiClient? = null
            var latestUsage: StreamEvent.Usage? = null
            var finishReason = ""
            var charCount = 0
            var settled = false

            val typewriter = StreamTypewriter(
                hostView = host.getUiPostView(),
                isAlive = { host.isUiAlive() && id == taskSeq },
                source = replySb,
                onRender = { partial ->
                    bubbleHandle.updateAnswer(partial)
                    host.onFollowScrollBottom()
                    val est = (charCount * 0.65).toInt().coerceAtLeast(1)
                    host.onStatusChanged("正在生成 · 输出 ~$est Token")
                }
            )
            activeTypewriter = typewriter

            fun commit() {
                if (newConversation.size == baseMessages.size) {
                    newConversation.add(AiClient.Message("user", question))
                    newReasonings.add("")
                }
                newConversation.add(AiClient.Message("assistant", replySb.toString()))
                newReasonings.add(reasoningSb.toString())
                session.messages.clear()
                session.messages.addAll(newConversation)
                session.reasonings.clear()
                session.reasonings.addAll(newReasonings)
                session.lastScope = pinnedScope
            }

            fun persist() {
                SummaryHistoryManager.saveHistoryAsync(
                    context = activity,
                    linkId = linkId,
                    data = currentData,
                    scope = pinnedScope,
                    displayText = "",
                    messages = session.messages,
                    messageReasonings = session.reasonings
                )
            }

            fun revert() {
                bubbleHandle.dispose()
                session.messages.clear()
                session.messages.addAll(revertMessages)
                session.reasonings.clear()
                session.reasonings.addAll(revertReasonings)
                session.statusText = revertStatus
                if (revertMessages.isEmpty()) {
                    showWelcomeState()
                } else {
                    host.onRebuildMessages(
                        messages = visibleMessages(session.messages),
                        reasonings = visibleReasonings(session.messages, session.reasonings),
                        welcomeText = null,
                        showReasoning = config.showReasoning
                    )
                    host.onStatusChanged(revertStatus)
                }
            }

            fun settleOnCancel() {
                if (settled) return
                settled = true
                typewriter.stop()
                if (id != taskSeq) {
                    bubbleHandle.dispose()
                    return
                }
                if (replySb.isNotEmpty()) {
                    bubbleHandle.finalize(
                        answerMarkdown = replySb.toString(),
                        reasoningText = reasoningSb.toString(),
                        showReasoning = config.showReasoning,
                        onRegenerate = { regenerateLast() }
                    )
                    commit()
                    session.statusText = "${pinnedScope.label} · 已停止"
                    persist()
                    host.onStatusChanged(session.statusText)
                } else {
                    revert()
                    if (userTyped) host.onRestoreUserInput(question)
                    host.onStatusChanged("已停止")
                }
            }
            activeStopSettler = { settleOnCancel() }

            try {
                ensureData(pinnedScope)
                ensureActive()
                if (id != taskSeq) return@launch

                newConversation.add(AiClient.Message("user", question))
                newReasonings.add("")

                // 仅首轮附带主楼图片，避免多轮追问重复发送图片反复计费与拉图
                val attachImages = if (config.visionEnabled && baseMessages.isEmpty()) {
                    currentData.collectImageUrls(pinnedScope, AiPayloadBuilder.MAX_IMAGES_PER_MESSAGE)
                } else {
                    emptyList()
                }
                val apiMsgs = buildApiMessages(pinnedScope, newConversation, attachImages)
                val imgBadge = if (attachImages.isNotEmpty()) " · 含 ${attachImages.size} 图" else ""
                host.onStatusChanged("范围: ${pinnedScope.label}$imgBadge · 正在连接...")

                val c = AiClient(config.baseUrl, config.apiKey, config.model)
                client = c
                currentClient = c

                var lastReasoningRenderMs = 0L
                var reasoningDirty = false
                var visionFallbackNote = ""

                fun flushReasoningIfDirty(force: Boolean = false) {
                    if (!reasoningDirty) return
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (!force && nowMs - lastReasoningRenderMs < 60L) return
                    lastReasoningRenderMs = nowMs
                    reasoningDirty = false
                    bubbleHandle.updateReasoning(reasoningSb.toString(), config.showReasoning)
                    if (replySb.isEmpty()) {
                        host.onStatusChanged("正在思考 · ${reasoningSb.length} 字")
                    }
                    host.onFollowScrollBottom()
                }

                c.chatStreamEvents(apiMsgs, requestUsage = true).collect { ev ->
                    ensureActive()
                    if (id != taskSeq) return@collect
                    when (ev) {
                        is StreamEvent.ReasoningDelta -> {
                            reasoningSb.append(ev.text)
                            reasoningDirty = true
                            flushReasoningIfDirty(force = false)
                        }
                        is StreamEvent.ContentDelta -> {
                            flushReasoningIfDirty(force = true)
                            replySb.append(ev.text)
                            charCount += ev.text.length
                            typewriter.kick()
                        }
                        is StreamEvent.Usage -> {
                            latestUsage = ev
                        }
                        is StreamEvent.Finish -> {
                            finishReason = ev.reason
                        }
                        is StreamEvent.Notice -> {
                            visionFallbackNote = ev.message
                            host.onStatusChanged(ev.message)
                        }
                    }
                }
                flushReasoningIfDirty(force = true)

                // 仅暂停定时器而不置 stopped=true，确保尾帧循环能够正常推进剩余字符
                typewriter.pauseTimer()
                if (replySb.isEmpty()) {
                    if (reasoningSb.isNotEmpty()) {
                        replySb.append("（模型在思考阶段达到输出上限，未输出正文；可展开上方「思考过程」查看）")
                    } else {
                        throw IOException("模型未返回任何正文，请检查模型名称或更换模型")
                    }
                }

                var tailFrames = 0
                while (!typewriter.isCaughtUp() && tailFrames < 3) {
                    ensureActive()
                    if (id != taskSeq) return@launch
                    typewriter.advanceNow(minSteps = (4 - tailFrames).coerceAtLeast(1))
                    tailFrames++
                    if (!typewriter.isCaughtUp()) delay(24L)
                }
                typewriter.stop()

                settled = true
                activeStopSettler = null
                val finalAnswer = replySb.toString()
                val finalReasoning = reasoningSb.toString()
                bubbleHandle.finalize(
                    answerMarkdown = finalAnswer,
                    reasoningText = finalReasoning,
                    showReasoning = config.showReasoning,
                    onRegenerate = { regenerateLast() }
                )
                commit()

                val isSummaryAction = question.contains("总结") || question.contains("观点") || question.contains("讨论要点")
                val baseDone = if (isSummaryAction) "总结完成" else "回答完成"
                val report = currentData.completenessReport
                val scopeOrCoverage = if (pinnedScope == SummaryScope.ALL_LOADED && report != null) {
                    when (report.mainTerminationReason) {
                        MainCommentPaginator.TerminationReason.TARGET_REACHED ->
                            "已达 ${config.maxFloors} 楼上限(设置可调)"
                        MainCommentPaginator.TerminationReason.MAX_PAGES_REACHED ->
                            "仅抓到前 ${report.mainFloorsCount} 楼"
                        MainCommentPaginator.TerminationReason.REPO_NOT_FOUND,
                        MainCommentPaginator.TerminationReason.CURSOR_BLANK,
                        MainCommentPaginator.TerminationReason.CURSOR_DUPLICATE,
                        MainCommentPaginator.TerminationReason.NETWORK_ERROR,
                        MainCommentPaginator.TerminationReason.BUDGET_TIMEOUT ->
                            "仅抓到当前 ${report.mainFloorsCount} 楼"
                        else -> pinnedScope.label
                    }
                } else {
                    pinnedScope.label
                }
                val usageSuffix = latestUsage?.let { u ->
                    " · 输入 ${u.promptTokens} / 输出 ${u.completionTokens} Token"
                }.orEmpty()
                val truncSuffix = if (finishReason.equals("length", ignoreCase = true)) " (已达输出长度上限)" else ""
                val fallbackSuffix = if (visionFallbackNote.isNotBlank()) " · 纯文本降级" else ""
                session.statusText = "$baseDone · $scopeOrCoverage$usageSuffix$truncSuffix$fallbackSuffix"
                host.onStatusChanged(session.statusText)
                persist()
            } catch (e: CancellationException) {
                settleOnCancel()
                throw e
            } catch (e: Exception) {
                typewriter.stop()
                if (settled || id != taskSeq) {
                    bubbleHandle.dispose()
                    return@launch
                }
                settled = true
                activeStopSettler = null
                val msg = AiClient.friendlyError(e)
                if (replySb.isNotEmpty()) {
                    bubbleHandle.finalize(
                        answerMarkdown = replySb.toString(),
                        reasoningText = reasoningSb.toString(),
                        showReasoning = config.showReasoning,
                        onRegenerate = { regenerateLast() }
                    )
                    commit()
                    session.statusText = "${pinnedScope.label} · 已中断"
                    persist()
                    host.onStatusChanged("连接中断: $msg (已保留已生成内容)", isError = true)
                } else {
                    revert()
                    if (userTyped) host.onRestoreUserInput(question)
                    host.onStatusChanged("请求失败: $msg", isError = true)
                }
            } finally {
                typewriter.stop()
                if (client != null && currentClient === client) {
                    currentClient = null
                }
                if (activeTypewriter === typewriter) activeTypewriter = null
                if (activeHandle === bubbleHandle) activeHandle = null
                if (id == taskSeq) {
                    activeStopSettler = null
                    setGenerating(false)
                }
            }
        }
    }

    private suspend fun ensureData(targetScope: SummaryScope) {
        // 每次发送前均重新读取最新配置（含 MAIN_ONLY）
        config = AiConfig.load(activity)

        if (!currentData.hasCompleteBody) {
            try {
                val webContent = XiaoheihePostExtractor.extractWebViewContent(activity)
                if (webContent != null && webContent.text.isNotBlank()) {
                    val updatedTitle = currentData.title.ifBlank { webContent.title }
                    val updatedUrl = currentData.pageUrl.ifBlank { webContent.url }
                    val updatedBody = XiaoheihePostExtractor.formatPostMainBody(
                        title = updatedTitle,
                        body = webContent.text,
                        pageUrl = updatedUrl
                    )
                    currentData = currentData.copy(
                        title = updatedTitle,
                        mainPostBody = updatedBody,
                        pageUrl = updatedUrl
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "从 WebView 补齐正文失败: ${t.message}")
            }
        }

        if (targetScope == SummaryScope.MAIN_ONLY) return

        // 超集复用：若上次分页完整或达上限、且过滤开关与最大楼层上限未变，直接复用；上次分页失败时不锁缓存以便重试
        val prevReason = currentData.completenessReport?.mainTerminationReason
        val prevPaginationFailed = prevReason != null && prevReason in setOf(
            MainCommentPaginator.TerminationReason.REPO_NOT_FOUND,
            MainCommentPaginator.TerminationReason.NETWORK_ERROR,
            MainCommentPaginator.TerminationReason.BUDGET_TIMEOUT,
            MainCommentPaginator.TerminationReason.CURSOR_BLANK,
            MainCommentPaginator.TerminationReason.CANCELLED
        )
        val alreadyEnriched = currentData.enrichmentResult != null &&
            !prevPaginationFailed &&
            currentData.formattedFloors.isNotEmpty() &&
            enrichedFilterSpam == config.filterSpam &&
            (targetScope != SummaryScope.ALL_LOADED || enrichedMaxFloors >= config.maxFloors) &&
            scopeCovers(existing = currentData.extractedScope, requested = targetScope)
        if (alreadyEnriched) return

        if (currentData.baseComments.isEmpty() ||
            currentData.formattedFloors.isEmpty() ||
            enrichedFilterSpam != config.filterSpam ||
            prevPaginationFailed ||
            currentData.linkPostModel == null
        ) {
            try {
                val fresh = XiaoheihePostExtractor.extractBasePost(activity, config.filterSpam)
                if (fresh.baseComments.isNotEmpty() || fresh.formattedFloors.isNotEmpty() || fresh.linkPostModel != null) {
                    currentData = fresh.copy(
                        title = currentData.title.ifBlank { fresh.title },
                        mainPostBody = if (currentData.hasCompleteBody) currentData.mainPostBody else fresh.mainPostBody,
                        pageUrl = currentData.pageUrl.ifBlank { fresh.pageUrl },
                        postImageUrls = (currentData.postImageUrls + fresh.postImageUrls).distinct().take(12)
                    )
                }
            } catch (_: Throwable) {}
        }

        host.onStatusChanged("正在整理帖子讨论...")
        try {
            currentData = withContext(Dispatchers.IO) {
                XiaoheihePostExtractor.enrichPostData(
                    activity = activity,
                    baseData = currentData,
                    scope = targetScope,
                    targetMaxFloors = config.maxFloors,
                    filterSpam = config.filterSpam
                )
            }
            enrichedFilterSpam = config.filterSpam
            enrichedMaxFloors = config.maxFloors
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "enrichPostData failed", e)
            host.onStatusChanged("使用当前已有讨论分析")
        }
    }

    private fun scopeCovers(existing: SummaryScope, requested: SummaryScope): Boolean {
        if (existing == requested) return true
        if (existing == SummaryScope.ALL_LOADED) return true
        if (requested == SummaryScope.ALL_LOADED) return false
        return existing.floorLimit >= requested.floorLimit
    }

    private fun buildApiMessages(
        scopeEnum: SummaryScope,
        conversation: List<AiClient.Message>,
        attachImages: List<String>
    ): List<AiPayloadBuilder.ChatMessageInput> {
        val titleText = currentData.title.ifBlank { "本帖讨论" }
        // 避免与 DEFAULT_SYSTEM_PROMPT 末尾重复拼接相同指令
        val basePrompt = config.systemPrompt.trim()
        val systemContent = "$basePrompt\n话题标题：$titleText"
        val contextPrompt = currentData.buildPrompt(scopeEnum)

        val apiMessages = mutableListOf<AiPayloadBuilder.ChatMessageInput>()
        apiMessages.add(AiPayloadBuilder.ChatMessageInput("system", systemContent))
        if (contextPrompt.isNotBlank() || attachImages.isNotEmpty()) {
            val contextText = if (contextPrompt.isNotBlank()) {
                "$CONTEXT_PREFIX\n\n$contextPrompt"
            } else {
                "$CONTEXT_PREFIX\n\n（请结合附带图片分析本帖内容）"
            }
            apiMessages.add(AiPayloadBuilder.ChatMessageInput("user", contextText, attachImages))
            apiMessages.add(AiPayloadBuilder.ChatMessageInput("assistant", CONTEXT_READY_ACK))
        }
        for (m in conversation) {
            if (m.role == "system") continue
            if (m.content.startsWith(CONTEXT_PREFIX)) continue
            if (m.content == CONTEXT_READY_ACK) continue
            apiMessages.add(AiPayloadBuilder.ChatMessageInput(m.role, m.content))
        }
        return apiMessages
    }

    private fun visibleMessages(raw: List<AiClient.Message>): List<AiClient.Message> =
        raw.filter { m ->
            m.role != "system" &&
                !m.content.startsWith(CONTEXT_PREFIX) &&
                m.content != CONTEXT_READY_ACK &&
                m.content.isNotBlank()
        }

    private fun visibleReasonings(raw: List<AiClient.Message>, reasonings: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (i in raw.indices) {
            val m = raw[i]
            if (m.role != "system" &&
                !m.content.startsWith(CONTEXT_PREFIX) &&
                m.content != CONTEXT_READY_ACK &&
                m.content.isNotBlank()
            ) {
                out.add(reasonings.getOrNull(i).orEmpty())
            }
        }
        return out
    }
}

/**
 * 自适应平滑打字机渲染器（支持同步 stop、表格/代码围栏边界保护、锁存 hasTable 避免 O(N) 重复扫描）。
 */
internal class StreamTypewriter(
    private val hostView: View,
    private val isAlive: () -> Boolean,
    private val source: StringBuilder,
    private val onRender: (String) -> Unit
) {
    private var displayedLen = 0
    private var running = false
    private var stopped = false
    private var hasTable = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (stopped || !isAlive()) {
                running = false
                return
            }
            if (displayedLen < source.length) {
                advanceNow()
            }
            if (!stopped && isAlive() && displayedLen < source.length) {
                hostView.postDelayed(this, tickIntervalMs())
            } else {
                running = false
            }
        }
    }

    fun isCaughtUp(): Boolean = displayedLen >= source.length

    fun kick() {
        if (stopped || !isAlive()) return
        if (!hasTable && source.length > 8) {
            // 仅在首次出现表格特征时锁存，避免每帧扫描整个 StringBuilder
            val checkFrom = (displayedLen - 4).coerceAtLeast(0)
            if ((checkFrom == 0 && source.startsWith("|")) || source.indexOf("\n|", checkFrom) >= 0) {
                hasTable = true
            }
        }
        if (!running) {
            running = true
            tickRunnable.run()
        }
    }

    fun advanceNow(minSteps: Int = 5) {
        if (stopped || !isAlive()) return
        val total = source.length
        if (displayedLen >= total) return

        val backlog = total - displayedLen
        val step = when {
            backlog <= 2 -> 1
            backlog <= 6 -> 2
            backlog <= 18 -> (backlog + 3) / 4
            else -> (backlog + minSteps - 1) / minSteps
        }
        var nextEnd = (displayedLen + step).coerceAtMost(total)

        // 1. 避免在 UTF-16 代理对中间切断
        if (nextEnd < total && Character.isHighSurrogate(source[nextEnd - 1])) {
            nextEnd++
        }
        // 2. 避免拆断连续星号 (** / ***) 或反引号围栏 (```)
        while (nextEnd < total && (source[nextEnd - 1] == '*' || source[nextEnd - 1] == '`') && source[nextEnd] == source[nextEnd - 1]) {
            nextEnd++
        }
        displayedLen = nextEnd.coerceAtMost(total)
        onRender(source.substring(0, displayedLen))
    }

    fun pauseTimer() {
        running = false
        hostView.removeCallbacks(tickRunnable)
    }

    fun stop() {
        stopped = true
        running = false
        hostView.removeCallbacks(tickRunnable)
    }

    private fun tickIntervalMs(): Long = when {
        hasTable && displayedLen > 2000 -> 64L
        hasTable && displayedLen > 800 -> 48L
        displayedLen > 3500 -> 50L
        displayedLen > 1500 -> 36L
        else -> 28L
    }
}
