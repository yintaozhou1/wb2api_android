package com.wb.api.server

import com.wb.api.Gateway
import com.wb.api.core.AppJson
import com.wb.api.core.objOrNull
import com.wb.api.core.Mask
import com.wb.api.core.primText
import com.wb.api.core.primTextOrNull
import com.wb.api.core.Ids
import com.wb.api.core.LogBus
import com.wb.api.core.safeTake
import com.wb.api.model.AuthEntry
import com.wb.api.model.UsageRecord
import com.wb.api.scheduler.BalanceAutoRefresh
import com.wb.api.upstream.CredentialService
import com.wb.api.upstream.Classify
import com.wb.api.upstream.ConvIds
import com.wb.api.upstream.SessionProof
import com.wb.api.upstream.SessionVerdict
import com.wb.api.upstream.Dsml
import com.wb.api.upstream.ErrKind
import com.wb.api.upstream.Rewrite
import com.wb.api.upstream.SseSplit
import com.wb.api.upstream.ThinkTag
import com.wb.api.upstream.UpstreamException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * OpenAI 兼容入口：`/v1/chat/completions` 与 `/v1/responses`。
 *
 * 两个端点共用同一条管线（选号 → 改写 → 上游 SSE → 回写/聚合 → 记账）。
 * Responses 端点由 [Responses] 做**双向**协议适配（官方规格见
 * https://platform.openai.com/docs/guides/migrate-to-responses）：
 *  - 请求侧：扁平 tools → 嵌套 tools；function_call / function_call_output items → assistant.tool_calls / role:tool；
 *    reasoning.effort → 顶层 reasoning_effort；text.format → response_format。
 *  - 响应侧：tool_calls → function_call items；reasoning_content → reasoning item；
 *    流式额外产出 response.function_call_arguments.delta 等事件（否则客户端只会看到空回复）。
 */
object ChatHandler {
    private const val MAX_ROTATE = 3

    /** 11-128 / 11128「请求被拦截，请重新发送」的同账号同 body 重发预算（对齐上游 PR #358）。 */
    private const val ADVISORY_RESEND_MAX = 2
    private const val ADVISORY_RESEND_BASE_MS = 400L

    /**
     * 请求级**确定性**错误：同一 body 换任何账号结果都不变，立即透传上游原文并终止轮转
     * （对齐 Go fail-fast：仅 ErrBadParams / ErrPromptTooLong / ErrImageInvalid / ErrContentBlocked）。
     *
     * **不含 ErrKind.CLIENT**：未知 4xx 可能只是「这一个号」的偶发问题，上游对它走
     * applyErrorPolicy 的 default 分支（连败降权）并**继续轮转**，换号后常常就成功；
     * 直接 fail-fast 会白白放弃池里其它健康账号。
     */
    private val failFastKinds = setOf(
        ErrKind.BAD_PARAMS, ErrKind.CONTENT_BLOCKED,
        ErrKind.PROMPT_TOO_LONG, ErrKind.IMAGE_INVALID,
        // 11102/14401「该模型 id 不存在」：同一 body 换任何号都是同一句（上游 issue #280
        // 实测三个号 4.1s 全 11102，换个 id 立刻 200）→ fail-fast 400 透传原文。
        ErrKind.MODEL_MISSING,
        // 注意：6020/6021（ErrKind.UPSTREAM_BUSY）**不在这里**。上游 10-29（PR #108）做了
        // 语义修正：实测同一模型同一分钟内既有 6021 也有成功（两个号连续 6021 后 33 秒就通），
        // 说明**换号有意义**；因此恢复请求内轮转，终态改回 429 + Retry-After（见 mapError）。
        // 11-01 再细分（#125）：**6020 且带 data.retry_after** 时不再换号（上游已给出通道级
        // 等待口径，换号必撞同一堵墙），在下方分支里直接 mapError；6021 仍轮转。
    )

    private val frameWhitelist = setOf(
        "id", "object", "created", "model", "system_fingerprint", "service_tier", "choices", "usage",
    )

    /**
     * 一跳的结果（带上 token 用量，供 usage 落盘与账号速率统计）。
     *
     * @param sent 是否**已向客户端发送过任何数据**（响应头 / 字节）。SSE 一旦发出字节就无法
     *   再改状态码，因此只有 sent=false 的失败才允许换号重试（对客户端无痕）。
     * @param errKind / errStatus / errBody 首帧前失败时的**真实原因**。没有它们时，轮转耗尽后
     *   `runPipeline` 只能拿 lastKind=NONE 去 mapError，最终报「号都挂了」（no_healthy_account），
     *   而实际可能是渠道校验 / 模型配额 / 内容拦截 —— 错误文案指向错误的方向，用户无从判断。
     * @param answered 本次失败**已经把错误响应写完给客户端**（responder 内部调过 mapError）。
     *   语义与 [sent] 不同：`sent` 是「有字节出去了，不能再改状态码」，而 `answered` 是
     *   「这一跳是我们自己回的错误（4xx），不是一次 2xx 成功」——`/status` 的 http_success
     *   必须按它排除，否则「上游 11102 模型不存在」也会被记成 HTTP 成功（指标失真）。
     */
    internal data class Hop(
        val ok: Boolean,
        val promptTokens: Long = 0,
        val completionTokens: Long = 0,
        val totalTokens: Long = 0,
        val sent: Boolean = false,
        val errKind: ErrKind = ErrKind.NONE,
        val errStatus: Int = 0,
        val errBody: String = "",
        val answered: Boolean = false,
    )

    /**
     * 取上游响应的字节流。`okhttp3.Response.body` 是**可空**的：正常网络响应几乎总有 body，
     * 但「2xx 且无 body」在极端/异常路径下可能出现 —— 原实现四处用 `resp.body!!`，一旦落空
     * 就是 NPE，冒到 HttpServer 兜底 catch 变成 500（错误信息还不可读）。
     * 这里统一收敛成一个可分类的上游异常（等价「上游异常」，可被上层按服务器错误处置）。
     */
    private fun bodyStreamOf(resp: okhttp3.Response): java.io.InputStream =
        resp.body?.byteStream()
            ?: throw UpstreamException(ErrKind.SERVER, resp.code, "上游返回 2xx 但响应体为空")

    // ============================================================
    // 入口
    // ============================================================

    fun handle(req: Req, res: Res) {
        val bodyObj = parseBody(req, res) ?: return
        val stream = streamFlag(bodyObj)
        // DSML 还原用的工具名单（请求体里没有 tool 相关键时直接空集，省一次遍历）。
        val allowedTools = Dsml.allowlistIfPresent(bodyObj, String(req.body))
        runPipeline(req, res, bodyObj, stream) { r, resp, auth, model, realm, rq, reqId, start ->
            if (stream) forwardStream(r, resp, auth, model, realm, rq, reqId, start, allowedTools)
            else aggregate(r, resp, auth, model, realm, rq, reqId, start, allowedTools)
        }
    }

    fun handleResponses(req: Req, res: Res) {
        val raw = parseBody(req, res) ?: return
        val conv = Responses.toChatRequest(raw)
        // 本网关无法支持的请求形态（如 background:true、需要服务端任务存储）→ 明确 400，
        // 不静默降级成「看起来在跑其实什么都没做」。
        conv.reject?.let { res.sendError(400, it, "invalid_request_error"); return }
        // 客户端省略 model 时与 chat 端点同口径：交给 runPipeline 按可用账号域回落 `auto`
        // （原实现在 responses 端点单独回 400，同一客户端换端点行为不一致）。
        val clientModel = conv.chat["model"]?.primText() ?: "" 
        val inputEmpty = when (val i = raw["input"]) {
            null -> true
            is JsonPrimitive -> i.content.isBlank()
            is JsonArray -> i.isEmpty()
            else -> true
        }
        if (inputEmpty) {
            res.sendError(
                400,
                "this gateway is stateless: please send the full conversation in `input`. " +
                    "`previous_response_id` is accepted for session stickiness but conversation state is not stored.",
                "invalid_request_error",
            )
            return
        }
        val stream = streamFlag(raw)
        // 指纹脱敏开着时，被丢弃的字段**不能回显**——否则等于告诉客户端「参数已被接受」，
        // 与实际上游根本没收到这件事矛盾。
        val sanitize = Gateway.store.config.features.sanitize_blacklist_fingerprints
        val echo = if (sanitize) {
            JsonObject(conv.echo.filterKeys { it !in Responses.SANITIZED_ECHO })
        } else conv.echo
        val allowedTools = Dsml.allowlistIfPresent(raw, String(req.body))
        runPipeline(req, res, conv.chat, stream) { r, resp, auth, model, realm, rq, reqId, start ->
            val echoModel = clientModel.ifBlank { model }
            if (stream) Responses.forwardStream(r, resp, auth.uid, echoModel, realm, model, reqId, start, conv.effort, echo, allowedTools)
            else Responses.aggregate(r, resp, auth.uid, echoModel, realm, model, reqId, start, rq, conv.effort, echo, allowedTools)
        }
    }

    // ============================================================
    // 公共管线
    // ============================================================

    private fun parseBody(req: Req, res: Res): JsonObject? {
        val obj = runCatching { AppJson.parseToJsonElement(String(req.body)).jsonObject }.getOrNull()
        if (obj == null) res.sendError(400, "invalid JSON body", "invalid_request_error")
        return obj
    }

    private fun streamFlag(body: JsonObject): Boolean =
        body["stream"]?.primText()?.toBoolean() ?: false

    private fun runPipeline(
        req: Req,
        res: Res,
        chatBody: JsonObject,
        stream: Boolean,
        responder: (Res, okhttp3.Response, AuthEntry, String, String, Req, String, Long) -> Hop,
    ) {
        // 客户端省略 model（只配置了一个模型时很常见）：上游有 "auto" 路由器，直接发空 id
        // 会拿到 11102（1.7.5 起是请求级 400）—— 把一个无害的省略变成硬错误。
        // 域按「第一个可用账号」的 realm 选，避免只有 global 账号时落到 cn 域白失败。
        val modelRaw = chatBody["model"]?.primText()?.takeIf { it.isNotBlank() } ?: run {
            // 与选号同口径：跳过 disabled / paused / 凭证死号，避免把请求钉在一条不可用的域上。
            val a = Gateway.store.auths().firstOrNull { a ->
                val s = Gateway.store.stateOf(a.uid)
                !s.disabled && !s.paused && !Gateway.pool.credentialDead(a)
            } ?: Gateway.store.auths().firstOrNull()
            val realm = a?.realm ?: "cn"
            "$realm:auto"
        }
        val (realm, model) = resolveModel(modelRaw)
        val cfg = Gateway.store.config

        var prepared = Rewrite.prepare(
            chatBody,
            cfg.features.sanitize_blacklist_fingerprints,
            model,
            ModelService.supportedEfforts(realm, model),
            ModelService.defaultEfforts(realm, model),
            ModelService.maxOutputTokens(realm, model),
        )

        val conversationId = chatBody["conversation_id"]?.primText()?.takeIf { it.isNotBlank() }
        // 入站 X-BuddyHub-Session-ID 优先于内容派生键（上游 PR #356）：客户端显式声明
        // 「同一个会话」后，上下文压缩导致 messages 变化也不会让会话键漂移。
        val sessionKey = req.header("X-BuddyHub-Session-ID")?.trim()?.takeIf { it.isNotBlank() }
            ?: conversationId ?: Rewrite.deriveSessionKey(chatBody)
        // 会话头族（渠道校验三件套，见 ConvIds 注释）：**轮转循环外生成一次**，
        // 循环内每次出站复用同一个轮级 ID —— 上游后台按 X-Conversation-Request-ID
        // 聚合「一次用户发送」，轮内换 ID 会让它在后台碎成多条。
        val conv = ConvIds(
            clientConversationId = conversationId.orEmpty(),
            sessionKey = sessionKey.orEmpty(),
            turnId = Ids.randomHex(32),
            traceId = req.header("X-Trace-ID").orEmpty(),
        )

        val reqId = Ids.requestId()
        val start = System.currentTimeMillis()
        Gateway.noteRequestStart()

        var lastKind = ErrKind.NONE
        var lastBody = ""
        var hop = Hop(ok = false)
        val tried = HashSet<String>()
        // 实际**服务成功**的那个账号。`tried` 是 HashSet（无插入序），用它取 `lastOrNull()`
        // 得到的是「哈希序最后一个」，会把用量记账到被淘汰的账号上（代码审查 P0-1）。
        var servedUid = ""
        // HTTP 层是否真的把一个 **2xx** 交给了客户端（驱动 `/status` 的 http_success）。
        // 不能再用 `hop.ok || hop.sent`：错误响应（4xx/5xx）发出后 sent 也是 true，
        // 于是 http_success 恒等于 completed —— 指标失去意义（与注释的修复目标矛盾）。
        var httpOk = false
        // 选号返回 null 的两种成因要分开报：这里记下「是否因选不到号而终止」，
        // 供 mapError 判定是不是「号都在、只是都对这个模型冷却」（上游 issue #102）。
        var selectionFailed = false
        // 选号失败的成因拆解（对齐上游 pool/nopick.go，issue #276）：no_healthy_account
        // 太笼统 —— 池里 15 个有余额的号时，真实原因可能是禁用/暂停/死号/冷却/在途占满/
        // 模型冷却/本轮已试过，处置完全不同。失败时填，随 503/429 的 hint 与日志一起给出。
        var noPick: com.wb.api.pool.AccountPool.PickBreakdown? = null
        // 「模型繁忙」只等一次的额度（上游 issue #46）：不占换号次数、等待期间不占在途名额。
        var busyWaited = false
        // 「号都在途占满」只等一次的额度（上游 issue #117）：与上面同一套「不占换号次数」的语义。
        var slotWaited = false

        try {
            var attempt = 0
            // 11153 抢救用：插空 assistant 后用**同一个号**重试一次（不占轮转预算）。
            var forcedUid: String? = null
            var afterToolsFixed = false
            while (attempt < MAX_ROTATE) {
                val forcedAuth = forcedUid?.let { uid -> forcedUid = null; Gateway.store.getAuth(uid) }
                val auth = forcedAuth ?: pickAccount(realm, model, sessionKey, tried)
                if (auth == null) {
                    // 全池只是被 14003「模型繁忙」的短冷却挡住：先等一次（≤10s）再挑。
                    // 上游繁忙是间歇的，等几秒大概率就好；直接回 503 会让客户端几秒内
                    // 连撞几次后熔断，用户体验就是「经常断」（上游 issue #46）。
                    if (!busyWaited) {
                        // 上限 5s（原 10s）：14003 的冷却基数就是 10s，剩余超 5s 时不值得
                        // 占着一个工作线程干等 —— 那时 mapError 会带 Retry-After 告诉客户端
                        // 「几秒后再来」，让客户端侧退避比在这里阻塞更省资源。
                        val waitMs = Gateway.pool.modelBusyWaitMs(model, 5_000, realm)
                        if (waitMs > 0) {
                            busyWaited = true
                            LogBus.log("$realm|$model 全池模型繁忙 → 等 ${waitMs}ms 后重试一次")
                            Thread.sleep(waitMs)
                            continue
                        }
                    }
                    // 号都在途占满（不是冷却）：腾出名额通常只要几十毫秒，等到就能继续。
                    // 直接 503 会让「只差一个并发槽」的请求失败（issue #117）。
                    if (!slotWaited && Gateway.pool.slotWaitForModel(model, realm)) {
                        slotWaited = true
                        // 名额随请求收尾释放，正常只要几十毫秒；5s 已是极宽的上界，
                        // 再长只是把工作线程睡住（HTTP 池只有 32 个工作线程）。
                        val deadline = System.currentTimeMillis() + 5_000
                        LogBus.log("$realm|$model 全池在途占满 → 等一个名额（最多 5s）后重试一次")
                        while (System.currentTimeMillis() < deadline &&
                            Gateway.pool.slotWaitForModel(model, realm)
                        ) {
                            Thread.sleep(50)
                        }
                        if (!Gateway.pool.slotWaitForModel(model, realm)) continue
                    }
                    noPick = Gateway.pool.pickBreakdown(realm, model, tried)
                    LogBus.log("$realm|$model 无可用账号：${noPick.compact}")
                    selectionFailed = true
                    break
                }
                tried += auth.uid
                // 凭证确定不可用（无 AT/RT，或 AT 已过期且 RT 也按本地记录过期）：直接跳过这一跳。
                // 之前这类号会被选中、白撞一次 401 再触发求证与冷却 —— 用户看到的是「号在，
                // 但每次请求都失败得莫名其妙」，账号页却显示「可用」。
                if (Gateway.pool.credentialDead(auth)) {
                    LogBus.log(
                        "$realm|$model 跳过凭证不可用的号 uid=${auth.uid.take(8)}" +
                            "（${com.wb.api.model.CredentialHealth.of(auth)}）-> 换号",
                    )
                    attempt++
                    continue
                }
                // 临期先续（避免把「token 自然过期」当成账号故障走一遍 401 求证）。
                val live = ensureFreshToken(auth)
                Gateway.pool.acquire(live.uid)
                try {
                    val outbound = Rewrite.finalize(prepared, auth.uid, sessionKey, conv.turnId)
                    if (attempt == 0) LogBus.log(outboundSummary(prepared, realm, model, auth.uid, stream))
                    val firstResp = try {
                        runBlocking { Gateway.upstream.chat(live, outbound, req.clientIp, conv) }
                    } catch (e: Throwable) {
                        val why = e.message ?: e.javaClass.simpleName
                        lastKind = ErrKind.SERVER
                        lastBody = "upstream transport error: $why"
                        // 传输层失败只换号、不喂熔断（对齐 Go 网络抖动分支）：改喂连败降权，
                        // 否则上游网络一抖就会把健康账号熔断。
                        Gateway.pool.onTransportFailure(auth.uid, model, why)
                        sessionKey?.let { Gateway.pool.stickyUnbind(it) }
                        LogBus.log("$realm|$model 出站传输异常 uid=${auth.uid.take(8)}: $why -> 换号")
                        null
                    }
                    // 11-128 / 11128「请求被拦截，请重新发送」：先用**同一个账号、同一份 body**
                    // 重发最多 2 次（400ms / 800ms，上游 PR #358）。旧实现一次拦截就把健康号
                    // 软冷却 600s 并换号 —— 换号必撞同一堵墙，等于把一次抖动放大成整池停摆。
                    val resp = if (firstResp != null && firstResp.code == 400) {
                        resendAdvisoryIfNeeded(firstResp, live, outbound, req.clientIp, conv)
                    } else firstResp
                    if (resp != null && resp.isSuccessful) {
                        // responder 内部（读流 / 解析 / 序列化）抛异常时必须**落在轮转语义里**：
                        // 原来这里没有 try，`bodyStreamOf` 抛出的「可分类上游异常」会直接冒到
                        // HttpServer 的兜底 catch，变成一条匿名 500 —— 该号不被罚、也不换号，
                        // 而 bodyStreamOf 的注释恰恰声称「可被上层按服务器错误处置」。
                        hop = try {
                            // 必须传 live：实际发出的是 live.access_token（可能刚续期）。
                            // 传旧 auth 会让 401 求证把 live 的更新误判成「别的线程刷过」→
                            // 真死的 token 永远判不出来（只有 30s 软冷却，最后 503）。
                            responder(res, resp, live, model, realm, req, reqId, start)
                        } catch (e: UpstreamException) {
                            LogBus.log("$realm|$model responder 异常 uid=${auth.uid.take(8)} kind=${e.kind}: ${e.message}")
                            Gateway.pool.onTransportFailure(auth.uid, model, e.message ?: "responder")
                            // sent 必须取实际状态：responses 流式在读到首帧前就 beginStream，
                            // 写死 false 会让 runPipeline 判成「首帧前失败」而换号重发——同一轮
                            // 对话打两次上游（真实计费），第二次的事件还写进同一条已开流。
                            Hop(ok = false, sent = res.isStreaming, errKind = e.kind, errStatus = e.status, errBody = e.body)
                        } catch (e: Throwable) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            LogBus.log("$realm|$model responder 异常 uid=${auth.uid.take(8)}: ${e.javaClass.simpleName} ${e.message}")
                            Gateway.pool.onTransportFailure(auth.uid, model, e.message ?: e.javaClass.simpleName)
                            Hop(ok = false, sent = res.isStreaming,
                                errKind = ErrKind.SERVER, errStatus = 502,
                                errBody = "responder: ${e.message ?: e.javaClass.simpleName}")
                        }
                        if (hop.ok) {
                            servedUid = auth.uid
                            httpOk = true
                            Gateway.pool.clearModelBlock(auth.uid, model)
                            sessionKey?.let { Gateway.pool.stickyBind(it, auth.uid) }
                            return
                        }
                        // 首帧 error 帧里的**请求级**错误（参数非法 / 内容拦截 / 提示词过长 / 图片不合法）：
                        // 换号也救不了（同一份请求发给任何号都会被同样拒绝），立即按原状态码回给客户端。
                        // 旧行为是烧完 MAX_ROTATE 次轮转再统一回 503，用户白等、上游白打（上游 11-17 修复）。
                        if (!hop.sent && hop.errKind in failFastKinds) {
                            mapError(res, hop.errKind, hop.errBody, model, false, realm)
                            return
                        }
                        if (!hop.sent && hop.errKind == ErrKind.UPSTREAM_BUSY && Classify.isQueueWaiting(hop.errBody)) {
                            val bodyRetry = Classify.parseQueueRetryAfter(hop.errBody)
                            if (bodyRetry > 0) {
                                mapError(res, hop.errKind, hop.errBody, model, false, realm)
                                return
                            }
                        }
                        // 失败但**尚未向客户端发送任何数据**（首帧前上游断流 / 首帧即 error 帧）：
                        // 这次尝试对客户端无痕，换号重试（SSE 发过字节后无法改状态码，故仅 sent=false 生效）。
                        if (hop.sent) {
                            // 已发过 2xx 头（流式中途断掉）：HTTP 层确实成功过，但业务失败。
                            // ⚠️ 必须补 chunked 终止块：半截流（没有 "0\r\n\r\n"）留在
                            // keep-alive 连接上，下一条响应会被客户端当成上一条流的延续
                            // （表现为「响应解析失败 / 串包」，且该连接必然被复用）。
                            runCatching { res.endStream() }
                            // 只有「真的 2xx」才算 HTTP 成功：responder 自己回的错误
                            // （answered=true，如 400 模型不存在 / 内容拦截）不能记成成功。
                            if (!hop.answered) httpOk = true
                            sessionKey?.let { Gateway.pool.stickyUnbind(it) }
                            return
                        }
                        // 把这一跳的真实失败原因留到「轮转耗尽」时用：否则客户端只会看到
                        // 通用 503 no_healthy_account（首帧 6004/11128 的语义会全丢）。
                        if (hop.errKind != ErrKind.NONE) {
                            lastKind = hop.errKind
                            lastBody = hop.errBody
                        }
                        LogBus.log("$realm|$model uid=${auth.uid.take(8)} 首帧前失败 -> 换号重试")
                        sessionKey?.let { Gateway.pool.stickyUnbind(it) }
                        attempt++
                        if (attempt < MAX_ROTATE) Thread.sleep(backoff(attempt))
                        continue
                    }
                    if (resp != null) {
                        val text = resp.body?.string().orEmpty()
                        val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull() ?: 0L
                        // 重发预算用尽仍是渠道校验拦截：直接 400 透传上游原文，
                        // **不罚号、不换号、不解绑粘性**（上游 failKeepBinding 同口径）。
                        if (resp.code == 400 && Classify.isAdvisoryBlock(text)) {
                            LogBus.log(
                                "$realm|$model uid=${auth.uid.take(8)} 渠道校验拦截（11-128/11128）同号重发 $ADVISORY_RESEND_MAX 次仍被拒 → 400 透传", 
                            )
                            mapError(res, ErrKind.CHANNEL_BLOCK, text, model, false, realm)
                            return
                        }
                        val kind = Classify.of(resp.code, text)
                        lastKind = kind; lastBody = text
                        // 11153「对话必须以 user 消息结尾」：先在「尾部 tool 结果与末尾 user」之间
                        // 插一条空 assistant，再用同一个号重试一次（不占轮转预算、不罚号）。
                        if (kind == ErrKind.BAD_PARAMS && !afterToolsFixed && Classify.isAfterToolsRefused(text)) {
                            val fixed = Rewrite.insertAssistantAfterTools(prepared)
                            if (fixed != null) {
                                prepared = fixed
                                afterToolsFixed = true
                                forcedUid = auth.uid
                                LogBus.log("$realm|$model uid=${auth.uid.take(8)} 11153 → 插入空 assistant 后同号重试一次")
                                continue
                            }
                        }
                        noteError(live, kind, resp.code, model, text, retryAfter)
                        // 请求级错误（参数非法 / 内容被拦 / 提示词过长 / 图片不合法）与账号无关：
                        // 换号必然同样被拒，而且**绝不能解绑会话粘性** —— 解绑后下一次请求会选到
                        // 另一个账号，上游前缀缓存全量 miss（「报错一次，缓存就再也不生效」，
                        // 上游 2026-11 的修复口径）。这类错误直接按原状态码回给客户端。
                        if (kind in failFastKinds) { mapError(res, kind, lastBody, model, false, realm); return }
                        // 6020 带 data.retry_after（实测 40s，通道级口径：队列按 client_user_type
                        // 全局共享）时**不再换号**：上游已给出「N 秒后重试」，这几毫秒内换号必然撞
                        // 同一堵墙，只是把同一份排队请求多发 MAX_ROTATE 次（上游 issue #125）。
                        // 6021（队列满、无 retry_after）保留轮转：那是间歇空窗，换号有机会碰上。
                        // 只认 6020（queue.waiting）：6021（queue.full）没有 retry_after，
                        // 是间歇空窗、换号有机会碰上，必须继续轮转。仅凭 ErrKind 判定会把
                        // 两者混在一起，6021 一旦也带 data.retry_after 就会丢掉轮转。
                        if (kind == ErrKind.UPSTREAM_BUSY && Classify.isQueueWaiting(text)) {
                            val bodyRetry = Classify.parseQueueRetryAfter(text)
                            if (bodyRetry > 0) {
                                LogBus.log("$realm|$model 6020 排队 retry_after=${bodyRetry}s → 不换号，直接透传 429")
                                mapError(res, kind, lastBody, model, false, realm)
                                return
                            }
                        }
                        // 只有「确实要换号」才解绑：放到这里而不是上面，是为了让「6020 不换号」
                        // 这类分支保住会话粘性 —— 否则客户端 40s 后重试会换号，前缀缓存全量 miss，
                        // 与上一段注释的初衷自相矛盾。
                        sessionKey?.let { Gateway.pool.stickyUnbind(it) }
                        LogBus.log("$realm|$model rotate uid=${auth.uid.take(8)} kind=$kind status=${resp.code} body=${text.safeTake(200).replace('\n', ' ')}")
                    }
                } finally {
                    Gateway.pool.release(auth.uid)
                }
                attempt++
                if (attempt < MAX_ROTATE) Thread.sleep(backoff(attempt))
            }
            httpOk = false
            mapError(res, lastKind, lastBody, model, selectionFailed, realm, noPick)
        } finally {
            val dur = System.currentTimeMillis() - start
            // 第二参 httpOk：HTTP 层面是否把一次成功响应交给了客户端 —— 正常完成（hop.ok）
            // 或已向客户端发出 2xx 流（hop.sent）都算。原实现硬编码 true，使 http_success
            // 恒等于 completed、该指标失去意义。
            Gateway.noteRequestEnd(hop.ok, httpOk, dur)
            if (hop.ok) {
                Gateway.store.appendUsage(UsageRecord(
                    t = System.currentTimeMillis() / 1000,
                    account = servedUid,
                    model = model,
                    realm = realm,
                    prompt_tokens = hop.promptTokens,
                    completion_tokens = hop.completionTokens,
                    total_tokens = hop.totalTokens,
                    latency_ms = dur,
                    error = false,
                ))
                // 余额「请求后冷静期」：成功请求结束后开始倒计时，静默满冷静期才刷新一次
                // 额度（期间继续请求则重新计时）。只记成功请求 —— 失败不改余额。
                // 非关键路径不该有能力打断请求收尾（下面还有归档写盘）：包一层。
                runCatching { BalanceAutoRefresh.noteRequest(servedUid) }
            }
            // 归档时间用**设备本地时区**的 ISO-8601（带 UTC 偏移，例：中国 UTC+8 → 2026-10-06T16:06:14.123+08:00）。
            // 需求：时间随「当前设备时区」表达（中国即 UTC+8），而不是恒为 UTC 的 …Z 形式或 Unix 时间戳。
            //
            // 用 JSON 序列化而不是字符串拼接：`model` / `client_ip` 来自客户端，含引号或换行时
            // 会破坏 .jsonl 的「一行一条」结构（污染后续解析）。
            Gateway.store.appendRequestLog(
                AppJson.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("time", JsonPrimitive(java.time.OffsetDateTime.now().toString()))
                    put("model", JsonPrimitive(model))
                    put("realm", JsonPrimitive(realm))
                    put("request_id", JsonPrimitive(reqId))
                    put("duration_ms", JsonPrimitive(dur))
                    put("ok", JsonPrimitive(hop.ok))
                    put("prompt_tokens", JsonPrimitive(hop.promptTokens))
                    put("completion_tokens", JsonPrimitive(hop.completionTokens))
                    if (cfg.logging.request_client_info) put("client_ip", JsonPrimitive(req.clientIp))
                })
            )
        }
    }

    private fun backoff(n: Int): Long {
        val base = 500L * (1L shl n)
        val capped = base.coerceAtMost(8000)
        val jitter = (Math.random() * 0.5 - 0.25) * capped
        return (capped + jitter).toLong().coerceAtLeast(100)
    }

    private fun resolveModel(raw: String): Pair<String, String> = when {
        raw.startsWith("global:") -> "global" to raw.substringAfter("global:")
        raw.startsWith("cn:") -> "cn" to raw.substringAfter("cn:")
        else -> bareRealmRoute(raw) to raw
    }

    /**
     * 裸模型名的域选择（对齐上游 realmroute.go / `models.bare_realm`）。
     *
     * - `cn`（或未知值）：维持现状始终走 cn；
     * - `global`：global 目录确有该模型且有可接号时走 global，否则回落 cn；
     * - `auto`（默认）：两域目录都已知时按「可接号数」多者胜、平手取 cn —— 解决
     *   「只有 global 账号 / 该模型只在 global 目录」时裸名请求被打到 cn 域必失败。
     *
     * 目录缓存未加载时不做目录过滤（只用可用号数比较），避免首个请求为路由去拉一次 /v3/config。
     */
    private fun bareRealmRoute(bare: String): String {
        val cfg = Gateway.store.config
        val pref = cfg.models.bare_realm.trim().lowercase()
        if (pref != "global" && pref != "auto") return "cn"
        if (!cfg.global.enabled) return "cn"
        if (bare.isBlank() || bare == "auto") return "cn"
        val known = ModelService.hasCache()
        val capCN = if (!known || ModelService.cachedContains("cn", bare)) {
            Gateway.pool.capacityForModel("cn", bare)
        } else 0
        val capGL = if (!known || ModelService.cachedContains("global", bare)) {
            Gateway.pool.capacityForModel("global", bare)
        } else 0
        return if (pref == "global") {
            if (capGL > 0) "global" else "cn"
        } else {
            if (capGL > capCN) "global" else "cn"
        }
    }

    /** 行内帧是否带客户端可见产出（content / reasoning_content / tool_calls 任一非空）。 */
    private fun frameHasClientOutput(el: JsonObject): Boolean {
        val ch = (el["choices"] as? JsonArray)?.firstOrNull()?.objOrNull() ?: return false
        val d = ch["delta"]?.objOrNull() ?: ch["message"]?.objOrNull() ?: return false
        if (d["content"]?.primText()?.isNotEmpty() == true) return true
        if (d["reasoning_content"]?.primText()?.isNotEmpty() == true) return true
        return (d["tool_calls"] as? JsonArray)?.isNotEmpty() == true
    }

    /**
     * 11-128 advisory 重发：仅「HTTP 400 + 渠道校验建议重发」形态，同账号同 body 最多重发 2 次
     * （400ms / 800ms）。200/429/其它 4xx 一律原样返回（上游 PR #358）。
     * 重发期间出现网络异常时返回 null（与首跳传输异常同语义，交给外层换号）。
     */
    private fun resendAdvisoryIfNeeded(
        first: okhttp3.Response,
        auth: AuthEntry,
        outbound: String,
        clientIp: String,
        conv: ConvIds,
    ): okhttp3.Response? {
        var cur = first
        var body = runCatching { cur.peekBody(8192).string() }.getOrDefault("")
        var n = 0
        while (n < ADVISORY_RESEND_MAX && cur.code == 400 && Classify.isAdvisoryBlock(body)) {
            n++
            runCatching { cur.close() }
            Thread.sleep(ADVISORY_RESEND_BASE_MS * n)
            val next = runCatching { runBlocking { Gateway.upstream.chat(auth, outbound, clientIp, conv) } }
                .getOrNull() ?: run {
                LogBus.log("| 11-128 advisory 第 $n 次重发传输异常 -> 换号")
                return null
            }
            cur = next
            body = runCatching { cur.peekBody(8192).string() }.getOrDefault("")
        }
        return cur
    }

    /**
     * 选号：会话粘性号优先，但**必须先过健康校验**（对齐 Go `PickByUIDForModel`）——
     * 粘性号在当前模型被限流/账号冷却/在途占满时，必须解绑并回落普通轮换。
     */
    private fun pickAccount(realm: String, model: String, sessionKey: String?, tried: Set<String>): AuthEntry? {
        // WAF IP 级封锁期内粘性号同样不能用：pick() 会因 wafActive 直接返回 null，但粘性分支
        // 绕过了 pick —— 于是「封锁期」只对没绑会话的请求生效，绑过的请求照旧出站被拦
        // （多打一轮、多记一次失败）。锁定期内**不解绑**：解除后这条会话仍应回到同一个号。
        if (sessionKey != null && !Gateway.pool.wafActive(realm)) {
            val uid = Gateway.pool.stickyGet(sessionKey)
            if (uid != null && uid !in tried) {
                val a = Gateway.store.getAuth(uid)
                if (a != null && a.realm == realm &&
                    !Gateway.pool.credentialDead(a) &&
                    Gateway.pool.healthyForModel(uid, model) &&
                    !Gateway.pool.inFlightFull(uid, realm)) {
                    return a
                }
                LogBus.log("sticky unbind uid=${uid.take(8)}（该模型不可用/占满）-> 普通轮换")
                Gateway.pool.stickyUnbind(sessionKey)
            }
        }
        return Gateway.pool.pick(realm, model, tried)
    }

    /**
     * 上游流内累积的 token 用量（含**缓存命中**与**推理**明细）。
     *
     * 为什么要记这两项：客户端（以及本机的「缓存命中率」口径）需要它们才能判断
     * 前缀缓存是否生效。上游是 OpenAI 兼容形态，取值路径有两种：
     *  - OpenAI：[usage.prompt_tokens_details.cached_tokens] / [usage.completion_tokens_details.reasoning_tokens]
     *  - DeepSeek：[usage.prompt_cache_hit_tokens] / 顶层的 `reasoning_tokens`
     * 两种都读，先到先取（原实现只读 prompt/completion/total，缓存信息在网关侧就丢了）。
     */
    internal class Tokens(
        val prompt: Long = 0,
        val completion: Long = 0,
        val total: Long = 0,
        /** 命中上游前缀缓存的输入 token（读侧叫 cached_tokens）。 */
        val cached: Long = 0,
        /** 推理 token（计入 completion）。 */
        val reasoning: Long = 0,
    ) {
        fun merge(el: JsonObject): Tokens {
            val u = el["usage"]?.let { if (it is JsonNull) null else runCatching { it.jsonObject }.getOrNull() } ?: return this
            fun n(k: String) = u[k]?.primText()?.toLongOrNull() ?: 0L
            fun nested(parent: String, child: String): Long =
                ((u[parent] as? JsonObject)?.get(child))?.primText()?.toLongOrNull() ?: 0L
            val c = n("prompt_cache_hit_tokens").takeIf { it > 0 }
                ?: nested("prompt_tokens_details", "cached_tokens").takeIf { it > 0 }
                ?: cached
            val r = nested("completion_tokens_details", "reasoning_tokens").takeIf { it > 0 }
                ?: n("reasoning_tokens").takeIf { it > 0 }
                ?: reasoning
            return Tokens(
                n("prompt_tokens").takeIf { it > 0 } ?: prompt,
                n("completion_tokens").takeIf { it > 0 } ?: completion,
                n("total_tokens").takeIf { it > 0 } ?: total,
                c,
                r,
            )
        }
    }

    /** 上游 tool_calls 的流式增量（按 index 聚合 arguments 分片）。 */
    internal class ToolAcc {
        var id: String = ""
        var name: String = ""
        val args = StringBuilder()
        fun toJson(): JsonObject = buildJsonObject {
            put("id", JsonPrimitive(id.ifBlank { "call_" + Ids.requestId().replace("-", "").take(20) }))
            put("type", JsonPrimitive("function"))
            put("function", buildJsonObject {
                put("name", JsonPrimitive(name))
                put("arguments", JsonPrimitive(args.toString().ifBlank { "{}" }))
            })
        }
    }

    /**
     * 工具参数是否为「被截断的残缺 JSON」。
     * 空串 / 纯空白 → false（合法无参工具）；非空但 JSON 解析失败 → true（截断）。
     * 与 Go `upstream/truncation.go:isTruncatedArguments` 同语义。
     */
    private fun isTruncatedArgs(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        return runCatching { AppJson.parseToJsonElement(t) }.isFailure
    }

    /**
     * 收敛 tool_call 的 function.name：同一 index 只有首片保留 name，后续分片删除该键
     * （对齐 OpenAI 官方流与 Go `upstream/sse.go:stripToolCallNames`）。
     * 部分客户端对重复出现的 name 会误判为「新开了一个工具调用」，进而中断续传。
     */
    private fun stripToolCallNames(choices: JsonElement, seen: MutableSet<String>): JsonElement {
        val arr = choices as? JsonArray ?: return choices
        return JsonArray(arr.map { cEl ->
            val c = cEl as? JsonObject ?: return@map cEl
            val delta = c["delta"] as? JsonObject ?: return@map cEl
            val tcs = delta["tool_calls"] as? JsonArray ?: return@map cEl
            val newTcs = JsonArray(tcs.map { tcEl ->
                val tc = tcEl as? JsonObject ?: return@map tcEl
                // 键：上游给了 index 就用它；没给 index 的中转改用调用 id —— 否则同帧里
                // 多个无 index 的调用会全挤进同一个键，第二个的 name 被当「重复分片」删掉，
                // 客户端拿到没名字的调用、派发不了（新上游 sse.go:stripToolCallNames 同口径）。
                val key = tc["index"]?.primText()?.toIntOrNull()?.let { "i:$it" }
                    ?: tc["id"]?.primText()?.takeIf { it.isNotBlank() }?.let { "id:$it" }
                    ?: "i:0"
                if (seen.add(key)) return@map tcEl
                val fn = tc["function"] as? JsonObject ?: return@map tcEl
                JsonObject(
                    tc.filterKeys { it != "function" } +
                        ("function" to JsonObject(fn.filterKeys { it != "name" })),
                )
            })
            JsonObject(c + ("delta" to JsonObject(delta + ("tool_calls" to newTcs))))
        })
    }

    internal fun collectToolCalls(delta: JsonObject?, into: LinkedHashMap<Int, ToolAcc>) {
        val arr = delta?.get("tool_calls") as? JsonArray ?: return
        for (el in arr) {
            val o = runCatching { el.jsonObject }.getOrNull() ?: continue
            val idx = o["index"]?.primText()?.toIntOrNull() ?: 0
            val acc = into.getOrPut(idx) { ToolAcc() }
            o["id"]?.primText()?.takeIf { it.isNotBlank() }?.let { acc.id = it }
            (o["function"] as? JsonObject)?.let { f ->
                f["name"]?.primText()?.takeIf { it.isNotBlank() }?.let { acc.name = it }
                f["arguments"]?.primText()?.let { acc.args.append(it) }
            }
        }
    }

    /**
     * 识别「HTTP 200 流里内嵌的失败帧」，返回归一后的标准 error 帧文本（不是失败帧则 null）。
     *
     * 上游把安全策略拦截（11140 request illegal）、模型级限流（6004）等失败塞在 SSE 里，
     * 报文是**顶层** `{code,msg,displayMsg}` —— 既没有 choices 也没有 error。帧白名单会把
     * code/msg 一并剥掉，客户端于是只看到「干净地停止、无任何失败」，网关日志也只剩
     * 「段无 finish 结束」，把策略拦截误记成上游断流（这正是「静默失败」的成因）。
     *
     * 判据必须**窄**：只认「没有 choices 的帧」—— 正文里出现「安全审核」「request illegal」
     * 甚至字面 11140 都是常态（模型讨论这类话题时就会说这几个词），按文本判必误伤。
     */
    private fun embeddedErrorPayload(el: JsonObject): String? {
        if (el.containsKey("choices") || el.containsKey("error")) return null
        val code = el["code"]?.primText()?.toDoubleOrNull() ?: return null
        if (code <= 0) return null
        val msg = el["msg"]?.primText()?.takeIf { it.isNotBlank() }
            ?: el["displayMsg"]?.primText().orEmpty()
        return AppJson.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("error", buildJsonObject {
                put("message", JsonPrimitive(msg))
                put("code", JsonPrimitive(code.toInt()))
                el["requestId"]?.primText()?.takeIf { it.isNotBlank() }?.let { put("requestId", JsonPrimitive(it)) }
            })
        })
    }

    /** 在 delta 上追加 `reasoning_content`（思考标签拆出来的内容），保留既有思考前缀。 */
    private fun injectReasoning(el: JsonObject, thinking: String): JsonObject {
        if (thinking.isEmpty()) return el
        val choices = el["choices"] as? JsonArray ?: return el
        return JsonObject(el.toMutableMap().apply {
            put("choices", JsonArray(choices.map { c ->
                val o = c as? JsonObject ?: return@map c
                val d = o["delta"] as? JsonObject ?: buildJsonObject { }
                val prev = d["reasoning_content"]?.primText().orEmpty()
                JsonObject(o.toMutableMap().apply {
                    put("delta", JsonObject(d.toMutableMap().apply {
                        put("reasoning_content", JsonPrimitive(prev + thinking))
                    }))
                })
            }))
        })
    }

    /** 只携带 reasoning_content 的增量帧（思考尾巴收尾用）。 */
    private fun reasoningFrame(text: String): JsonObject = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", JsonPrimitive(0))
                put("delta", buildJsonObject { put("reasoning_content", JsonPrimitive(text)) })
                put("finish_reason", JsonNull)
            })
        })
    }

    /** 把某个 delta 帧的 `content` 替换成修复后的文本（无 content 键则原样返回）。 */
    private fun rewriteContent(el: JsonObject, text: String): JsonObject {
        val choices = el["choices"] as? JsonArray ?: return el
        return JsonObject(el.toMutableMap().apply {
            put("choices", JsonArray(choices.map { c ->
                val o = c as? JsonObject ?: return@map c
                val d = o["delta"] as? JsonObject ?: return@map o
                if (!d.containsKey("content")) return@map o
                JsonObject(o.toMutableMap().apply {
                    put("delta", JsonObject(d.toMutableMap().apply { put("content", JsonPrimitive(text)) }))
                })
            }))
        })
    }

    /** 把 finish_reason 抹成 null（先扣住，等收尾时再按最终结果下发）。 */
    private fun stripFinishReason(el: JsonObject): JsonObject {
        val choices = el["choices"] as? JsonArray ?: return el
        return JsonObject(el.toMutableMap().apply {
            put("choices", JsonArray(choices.map { c ->
                val o = c as? JsonObject ?: return@map c
                JsonObject(o.toMutableMap().apply { put("finish_reason", JsonNull) })
            }))
        })
    }

    /** 只带正文的一帧（DSML 修复器 flush 出来的尾部文本用）。 */
    private fun contentFrame(text: String): JsonObject = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", JsonPrimitive(0))
                put("delta", buildJsonObject { put("content", JsonPrimitive(text)) })
                put("finish_reason", JsonNull)
            })
        })
    }

    // ---------- /v1/chat/completions 流式转发 ----------

    private fun forwardStream(
        res: Res, resp: okhttp3.Response, auth: AuthEntry, model: String, realm: String,
        req: Req, reqId: String, start: Long, allowedTools: Set<String> = emptySet(),
    ): Hop {
        val reader = BufferedReader(InputStreamReader(bodyStreamOf(resp)))
        var started = false          // 是否已向客户端发送响应头（此后失败无法回退）
        // 首 token 等待（ms）：第一个 data 帧到达时记一次。用于吐字速率的分母
        // （速率 = 输出 tokens / (端到端 − TTFB)，见 Pool.tokensPerSecond 的注释）。
        var ttfbMs = 0L
        var firstId: String? = null
        var errFrame: String? = null
        var usage = Tokens()
        var sawDone = false
        // 收到 error / 内嵌失败帧后必须**终止读流**：上游在 200 流里插一条失败帧后仍可能
        // 继续发正文，继续转发会让客户端同时拿到「错误」和「内容」，且终态帧被跳过。
        var errAbort = false
        // tool_call 的 name 收敛（与官方 OpenAI 流、Go stripToolCallNames 一致）：
        // 同一 index 只有首片保留 function.name，后续分片删除该键。
        val seenToolNames = HashSet<String>()
        // 首段可见正文到达前暂存的帧（见下方「换号窗口延后」注释）。
        val pendingOut = ArrayList<String>()

        fun beginOnce() {
            if (!started) {
                ttfbMs = System.currentTimeMillis() - start
                res.beginStream(200, "text/event-stream", mapOf(
                    "Cache-Control" to "no-cache", "X-Accel-Buffering" to "no", "X-Request-Id" to reqId,
                ))
                started = true
            }
        }

        // ── DSML 修复器 + 收尾状态（新上游 sse.go / dsml.go 口径）──
        // 生产路径恒开启 allowUnknown=true：tools 声明在中转环节丢失是常态，此时只能靠
        // 「块结构完美 + 工具名形如标识符」弱判定兜底。
        val repair = Dsml.Repair(allowedTools, allowUnknown = true)
        // 思考标签拆分器（issue #194）：把混进正文的 <think:SUF> 还原成 reasoning_content。
        val thinkTag = ThinkTag()
        var pendingFinish: String? = null
        var sawFinish = false
        var markupCalls = 0
        // 是否真的转发过 tool_calls（静默回合观测用，见收尾处的 WARN）。
        var sawToolCall = false
        // 上游已用过的最大 tool_call index。合成 index 必须接在它之后（新上游
        // sse.go：`idx := maxToolIdx + 1 + synthIdx`）——按「已合成个数」编号会与真实
        // 调用撞号，客户端按 index 归并时会把两个不同调用合并成一个。
        var maxToolIdx = -1

        fun streamChunk(delta: JsonObject?, finishReason: String?): JsonObject = buildJsonObject {
            put("id", JsonPrimitive(firstId ?: "chatcmpl-wb2api"))
            put("object", JsonPrimitive("chat.completion.chunk"))
            put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
            put("model", JsonPrimitive(model))
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("delta", delta ?: buildJsonObject { })
                    put("finish_reason", if (finishReason == null) JsonNull else JsonPrimitive(finishReason))
                })
            })
            put("usage", JsonNull)
        }

        fun emitCalls(calls: List<Dsml.Call>) {
            if (calls.isEmpty()) return
            beginOnce()
            // 先补发开流前暂存的帧（role 等），保证帧序不乱（DSML 还原发生在正文帧处理途中）。
            for (p in pendingOut) res.chunk(p)
            pendingOut.clear()
            val base = maxToolIdx + 1 + markupCalls
            markupCalls += calls.size
            val delta = buildJsonObject { put("tool_calls", Dsml.streamToolCalls(calls, base)) }
            res.chunk("data: ${AppJson.encodeToString(JsonObject.serializer(), streamChunk(delta, null))}\n\n")
            LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} DSML 还原 ${calls.size} 个调用：${calls.joinToString { it.name }}")
        }

        // 关键：**首个 data 帧到达前不发送响应头**。这样「首帧前上游断流 / 首帧即 error 帧」
        // 对客户端无痕 —— 上层 runPipeline 可换号重试（SSE 一旦发过字节就无法改状态码，
        // 这是「多轮对话 / 多轮工具调用概率性中断」的主要成因之一）。
        try {
            while (true) {
                val line = try {
                    reader.readLine()
                } catch (e: Throwable) {
                    if (!started) {
                        // 首帧前断流：对客户端无痕，但**必须把失败留给轮转语义**。原来这里
                        // errKind 缺省（NONE）→ runPipeline 不记 lastKind、也不罚号：终态报成
                        // 503 no_healthy_account（真实原因是上游断流），而「每次都空流」的坏号
                        // 永远不会被降权，会被反复选中。按传输失败处置（连败降权，不喂熔断）。
                        Gateway.pool.onTransportFailure(auth.uid, model, e.message ?: e.javaClass.simpleName)
                        return Hop(
                            ok = false, sent = false,
                            errKind = ErrKind.SERVER, errStatus = 502,
                            errBody = "upstream stream aborted before first frame: ${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                    LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} 上游流中断（已开流）: ${e.message}")
                    break
                } ?: break
                if (!line.startsWith("data:")) {
                    // SSE 注释 / 心跳行（": ping" 之类）：原样转发，帮助客户端与中间代理保活。
                    //
                    // ⚠️ 必须补**两个**换行（补成独立帧）。本端是「逐行重写」：data 帧自己
                    // 写 "...\n\n"，注释行只写一个 "\n" 的话，下一个 data 帧会与它粘成
                    // ": heartbeat\ndata: {...}" 一整块——客户端按 "\n\n" 切帧后这块不以
                    // "data:" 开头，直接丢弃。上游 11-03 实测（GLM 工具调用首帧带 id+name）
                    // 正是这样被吞掉的：调用消失、output 变 null、客户端对 null 崩。
                    if (line.isNotBlank() && started) res.chunk("$line\n\n")
                    continue
                }
                val payload = line.substring(5).trim()
                if (payload == "[DONE]") {
                    if (!started) {
                        beginOnce()
                        for (p in pendingOut) res.chunk(p)
                        pendingOut.clear()
                    }
                    sawDone = true
                    break
                }
                // 一行多 JSON（上游 issue #197）：先尝试整行解析，解析失败才按「顶层值边界」
                // 拆成多帧，每帧当独立事件处理。拆不出来时返回空列表 —— 与原行为一致：跳过该帧。
                // 不处理它的后果是**整块被客户端丢弃**（按空行切帧后不是以 data: 开头），
                // 表现为「偶发丢字 / 工具调用消失」。
                for ((payloadOne, el) in SseSplit.splitFrames(payload)) {
                    // 内嵌失败帧：上游把 11140 / 6004 这类失败塞在 SSE **顶层** {code,msg}，
                    // 必须先归一成标准 error 帧，否则白名单会剥掉 code/msg、客户端只看到
                    // 「干净地停下、无任何失败」。
                    val embedded = embeddedErrorPayload(el)
                    val effectivePayload = embedded ?: payloadOne
                    val isErr = embedded != null || el.containsKey("error")
                    if (!started) {
                        // 首帧即失败：还没向客户端写任何字节 → 无痕换号重试（head veto）。
                        if (isErr) {
                            val kind = Classify.frame(effectivePayload)
                            noteError(auth, kind, 200, model, effectivePayload)
                            LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} 首帧 error/内嵌失败 kind=$kind -> 换号重试")
                            return Hop(
                                ok = false, sent = false,
                                errKind = kind, errStatus = 200, errBody = effectivePayload,
                            )
                        }
                    }
                    if (isErr) {
                        errFrame = effectivePayload
                        res.chunk("data: $effectivePayload\n\n")
                        errAbort = true
                        break
                    }
                    usage = usage.merge(el)
                    // 先记下上游 id：emitCalls 合成 tool_calls 帧时要立刻用到它，
                    // 否则「首帧即标记」的流会先发一个 chatcmpl-wb2api 的帧、再发真实 id 的帧，
                    // 按 id 归并的客户端会把一条流拆成两段。
                    if (firstId == null) el["id"]?.primText()?.takeIf { it.isNotBlank() }?.let { firstId = it }
                    val ch = (el["choices"] as? JsonArray)?.firstOrNull()?.objOrNull()
                    ch?.get("finish_reason")?.primText()?.takeIf { it.isNotBlank() && it != "null" }?.let {
                        sawFinish = true
                        pendingFinish = it
                    }
                    // 正文过 DSML 修复器：命中标记时暂扣正文、还原成 tool_calls 帧。
                    val piece = (ch?.get("delta") as? JsonObject)?.get("content")?.primText()
                    var frameEl = el
                    if (piece != null) {
                        // 先拆思考标签，再把剩下的正文交给 DSML 修复器：DSML 只认正文标记，
                        // 思考里出现的同名标记不该被当成一次工具调用。
                        val (thinking, bodyText) = thinkTag.feed(piece)
                        if (thinking.isNotEmpty()) frameEl = injectReasoning(frameEl, thinking)
                        val fed = repair.feed(bodyText)
                        emitCalls(fed.second)
                        frameEl = rewriteContent(frameEl, fed.first)
                    }
                    // 记录本帧真实调用的 index（在 emitCalls 之后更新，与上游 writeChunk 的时序一致）。
                    // 只取一次数组：原来同一表达式强转两遍并各遍历一次（每帧多两次 JSON 节点查找）。
                    val frameCalls = (ch?.get("delta") as? JsonObject)?.get("tool_calls") as? JsonArray
                    if (frameCalls != null && frameCalls.isNotEmpty()) {
                        sawToolCall = true
                        frameCalls.forEach { t ->
                            t.objOrNull()?.get("index")?.primText()?.toIntOrNull()
                                ?.let { if (it > maxToolIdx) maxToolIdx = it }
                        }
                    }
                    val norm = normalizeFrame(frameEl, firstId, seenToolNames)
                    firstId = norm.first
                    // finish_reason 先扣住：若后面还还原出调用，要改写成 tool_calls 再下发。
                    val forwarded = if (ch?.get("finish_reason") != null) stripFinishReason(norm.second) else norm.second
                    val outText = "data: " + AppJson.encodeToString(JsonObject.serializer(), forwarded) + "\n\n"
                    // 换号窗口延到「首段可见正文」（PR #366）：role-only / finish-only / usage-only
                    // 帧不触发开流，先攒在 pendingOut 里。这样「role 帧后紧跟 6004 错误帧」也能
                    // 零字节换号重试；遇到首段 content/reasoning/tool_calls 时一次性按原序补发。
                    if (!started) {
                        if (frameHasClientOutput(forwarded)) {
                            beginOnce()
                            for (p in pendingOut) res.chunk(p)
                            pendingOut.clear()
                            res.chunk(outText)
                        } else {
                            pendingOut.add(outText)
                        }
                    } else {
                        res.chunk(outText)
                    }
                }
                if (errAbort) break
            }
            if (!started) {
                // 整个流没有任何 data 帧（上游空流 / 首帧前断开）→ 无痕，换号重试
                LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} 上游空流/首帧前断开 -> 换号重试")
                return Hop(
                    ok = false, sent = false,
                    errKind = ErrKind.SERVER, errStatus = 502, errBody = "upstream empty stream",
                )
            }
            if (errFrame == null) {
                // 收尾：先把思考标签缓冲的尾巴吐出来（未闭合标签按正文处理），
                // 再吐修复器里暂扣的尾部正文。
                val (thinkTail, bodyTail) = thinkTag.flush()
                if (thinkTail.isNotEmpty()) {
                    val tn = normalizeFrame(reasoningFrame(thinkTail), firstId, seenToolNames)
                    firstId = tn.first
                    res.chunk("data: ${AppJson.encodeToString(JsonObject.serializer(), tn.second)}\n\n")
                }
                val tail = if (bodyTail.isEmpty()) {
                    repair.flush()
                } else {
                    val f = repair.feed(bodyTail)
                    emitCalls(f.second)
                    f.first + repair.flush()
                }
                if (tail.isNotEmpty()) {
                    val norm = normalizeFrame(contentFrame(tail), firstId, seenToolNames)
                    firstId = norm.first
                    res.chunk("data: ${AppJson.encodeToString(JsonObject.serializer(), norm.second)}\n\n")
                }
                // 终态 finish_reason：还原出调用 → tool_calls；否则沿用上游给的；
                // 两者都没有（既无 finish_reason 也无 [DONE]）= 断流 → length，
                // 如实告诉客户端「输出残缺」（新上游 TruncationFinishReason 同口径）。
                val finalFinish = when {
                    markupCalls > 0 -> "tool_calls"
                    pendingFinish != null -> pendingFinish!!
                    !sawDone && !sawFinish -> "length"
                    else -> "stop"
                }
                // 静默回合观测（上游 issue #44）：与非流式同口径，只记 WARN 不改流。
                if (allowedTools.isNotEmpty() && !sawToolCall && markupCalls == 0 && finalFinish == "stop") {
                    LogBus.log("INFO| # $realm/$model uid=${auth.uid.take(8)} 静默回合：声明 ${allowedTools.size} 个 tools 但零 tool_calls + stop（模型选择直接回答，属正常收尾）")
                }
                res.chunk("data: ${AppJson.encodeToString(JsonObject.serializer(), streamChunk(null, finalFinish))}\n\n")
            }
            if (!sawDone) {
                LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} 上游未发 [DONE]（EOF 收尾）→ 网关兜底补发")
            }
            // ★ 关键修复：上游**正常收尾**（没发 error 帧）时，无论它是否显式发过 [DONE]，
            //   都**恰好**向客户端补一个 [DONE]。权威依据：Go 参考实现 internal/upstream/sse.go
            //   的 StreamHint ——「保证恰好写一个 [DONE]（上游漏发时兜底补上）」。上游经常在 EOF
            //   处直接收尾而不发 [DONE]，此时 Agent 类客户端会认为流未正常结束，于是**不再发起
            //   下一轮**（表现为「模型回复完就不续传，要手动说"继续"」）。
            //
            //   但**已转发 error 帧**时绝不能补：上面已经把 `data: {\"error\":...}` 写给了客户端，
            //   再补一个 [DONE] 等于告诉客户端「这轮正常结束」——按 [DONE] 判成功的适配器会把
            //   一次失败记成一次成功的空回复（工具调用被吞、账号不被处置）。
            if (errFrame == null) res.chunk("data: [DONE]\n\n")
        } finally {
            runCatching { reader.close() }
        }
        res.endStream()
        val dur = System.currentTimeMillis() - start
        val ef = errFrame
        if (ef != null) {
            val kind = Classify.frame(ef)
            noteError(auth, kind, 200, model, ef)
            LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} 上游 error 帧 kind=$kind payload=${ef.safeTake(200).replace('\n', ' ')}")
            return Hop(ok = false, sent = true, errKind = kind, errBody = ef, answered = true)
        }
        Gateway.pool.onSuccess(auth.uid, usage.completion, dur, 0.0, model, usage.prompt, usage.cached, ttfbMs)
        // 原来这条日志把**端到端耗时**写成 `ttfb=`（名不符实），一并修正：两者都打出来。
        LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} stream dur=${dur}ms ttfb=${ttfbMs}ms tokens=${usage.completion} id=$reqId")
        return Hop(ok = true, usage.prompt, usage.completion, usage.total, sent = true)
    }

    private fun normalizeFrame(
        el: JsonObject,
        cachedId: String?,
        seenToolNames: MutableSet<String>,
    ): Pair<String?, JsonObject> {
        val out = LinkedHashMap<String, JsonElement>()
        for ((k, v) in el) if (k in frameWhitelist) out[k] = v
        out["choices"]?.let { out["choices"] = stripToolCallNames(it, seenToolNames) }
        val id = el["id"]?.primText()?.takeIf { it.isNotBlank() } ?: cachedId ?: "chatcmpl-wb2api"
        out["id"] = JsonPrimitive(id)
        out["object"] = JsonPrimitive("chat.completion.chunk")
        if (out["created"] == null) out["created"] = JsonPrimitive(System.currentTimeMillis() / 1000)
        if (out["model"] == null) out["model"] = JsonPrimitive(el["model"]?.primText() ?: "")
        if (out["usage"] == null) out["usage"] = JsonNull
        return id to JsonObject(out)
    }

    // ---------- /v1/chat/completions 非流式聚合 ----------

    /**
     * 非流式聚合。
     *
     * 修复点：原实现只读 `delta.content` / `delta.reasoning_content`，
     * **`delta.tool_calls` 被直接丢掉**——于是非流式的工具调用永远返回空回复
     * （客户端以为模型没要调工具）。现在按 index 聚合 arguments 分片并回填 `message.tool_calls`。
     */
    private fun aggregate(
        res: Res, resp: okhttp3.Response, auth: AuthEntry, model: String, realm: String,
        req: Req, reqId: String, start: Long, allowedTools: Set<String> = emptySet(),
    ): Hop {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = LinkedHashMap<Int, ToolAcc>()
        var id = "chatcmpl-wb2api"
        val created = System.currentTimeMillis() / 1000
        var finish = "stop"
        var sawDone = false
        var sawFinish = false
        var errFrame: String? = null
        var usage = Tokens()
        val reader = BufferedReader(InputStreamReader(bodyStreamOf(resp)))
        try {
            while (true) {
                    // 读失败不能冒泡：这条路径**尚未**向客户端写过任何字节，但异常逸出会被
                    // runPipeline 当成 responder 异常记到账号头上（连败降权）。这里按「断流」
                    // 处理 —— 下方「既无 finish_reason 也无 [DONE]」会如实标成 length。
                    val line = try {
                        reader.readLine()
                    } catch (e: Throwable) {
                        LogBus.log("| # $realm/$model 上游流中断（chat 非流式）: ${e.message}")
                        null
                    } ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload == "[DONE]") { sawDone = true; break }
                // 一行多 JSON（issue #197）：整行能解析就用整行，否则按顶层值边界拆开逐个并入。
                // 非流式同样要拆 —— 否则半条事件的 usage / tool_calls 会静默丢失。
                val frames = SseSplit.splitFrames(payload)
                var stop = false
                for ((p, el) in frames) {
                    // 内嵌失败帧（顶层 code/msg、无 choices、无 error）：上游把 11140 / 6004 /
                    // 11-128 这类失败塞在 HTTP 200 的流里。不识别它的后果是**静默成功**——本循环
                    // 跳过无 choices 的帧，最后 content 为空、finish 保持 "stop"，客户端拿到一个
                    // 「成功但什么都没有」的响应，账号也不被处置。必须先归一成标准 error 帧。
                    embeddedErrorPayload(el)?.let { errFrame = it; stop = true; break }
                    if (el.containsKey("error")) { errFrame = p; stop = true; break }
                    el["id"]?.primText()?.let { if (it.isNotBlank()) id = it }
                    usage = usage.merge(el)
                    (el["choices"] as? JsonArray)?.firstOrNull()?.objOrNull()?.let { ch ->
                        val delta = ch["delta"]?.objOrNull()
                        delta?.get("content")?.primText()?.let { content.append(it) }
                        delta?.get("reasoning_content")?.primText()?.let { reasoning.append(it) }
                        collectToolCalls(delta, toolCalls)
                        ch["finish_reason"]?.primText()?.takeIf { it.isNotBlank() && it != "null" }?.let {
                            finish = it
                            sawFinish = true
                        }
                    }
                }
                if (stop) break
            }
        } finally { runCatching { reader.close() } }

        if (errFrame != null) {
            val ef = errFrame
            val kind = Classify.frame(ef)
            noteError(auth, kind, 200, model, ef)
            LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} nonstream 上游 error 帧 kind=$kind payload=${ef.safeTake(200).replace('\n', ' ')}")
            // 上游 PR #366：HTTP 200 + 流内错误帧，只有**请求级**错误该直接透传；其余
            // （6004/14003/11134/账号级/会话死）已完成罚号或冷却，返回 sent=false 让
            // runPipeline 正常换号重试（旧实现一律写回客户端，等于一次抖动就报错给用户）。
            if (kind in failFastKinds) {
                mapError(res, kind, ef, model, false, realm)
                return Hop(ok = false, sent = true, errKind = kind, errBody = ef, answered = true)
            }
            return Hop(ok = false, sent = false, errKind = kind, errBody = ef)
        }

        // 正文里的 <think:SUF> 拆回 thinking（issue #194）：这类标签是上游把思考串漏进
        // content 的产物，客户端会把它们当正文渲染出来。
        run {
            val raw = content.toString()
            val (tk, bodyText) = ThinkTag.splitFull(raw)
            // 判据用「正文是否变化」而不是「thinking 是否非空」：`<think:X></think:X>正文`
            // 这种空思考段会让 thinking 为空，但标签仍必须从正文里拿掉。
            if (bodyText != raw) {
                if (tk.isNotEmpty()) reasoning.append(tk)
                content.setLength(0)
                content.append(bodyText)
            }
        }
        // 断流如实上报：既无 finish_reason 也无 [DONE] 就 EOF → 标 length（新上游同口径）。
        if (!sawDone && !sawFinish) finish = "length"
        // DSML 还原（非流式）：本回合没有结构化 tool_calls、正常 stop、正文含标记时，把标记
        // 还原成 tool_calls —— 否则客户端把标记当正文写进历史、回合结束、工具一次都没跑。
        if (toolCalls.isEmpty() && finish == "stop" && content.contains(Dsml.PIPE)) {
            val r = Dsml.Repair(allowedTools)
            val fed = r.feed(content.toString())
            val tail = r.flush()
            if (fed.second.isNotEmpty()) {
                content.setLength(0)
                content.append(fed.first).append(tail)
                fed.second.forEachIndexed { i, c ->
                    // 显式赋值：本作用域存在同名局部变量（id），`apply { id = … }` 里的裸
                    // 标识符会被局部变量遮蔽 —— 实测会改写 chat completion 的 id 而不是
                    // ToolAcc.id（静默错误）。
                    val acc = ToolAcc()
                    acc.id = "call_" + System.nanoTime() + "_" + i
                    acc.name = c.name
                    acc.args.append(c.arguments)
                    toolCalls[i] = acc
                }
                finish = "tool_calls"
                LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} DSML 还原 ${fed.second.size} 个调用（非流式）：${fed.second.joinToString { it.name }}")
            }
        }
        // 静默回合观测（上游 issue #44）：声明了 tools、全流零 tool_calls、finish=stop ——
        // 上游进了工具分支却没产出条目，客户端据此认为回合正常完成、工具一次没跑。
        // 不改流、不改状态码、不改 usage（模型「判断不需要工具」是合法行为，改写成
        // 可重试错误会让这类正常回合反复重试、每次都真实计费），只留一条可检索的 WARN。
        // 零调用按**集合大小**判（上游每帧都带 "tool_calls":[]，按字段存在判会误判）。
        if (allowedTools.isNotEmpty() && toolCalls.isEmpty() && finish == "stop") {
            LogBus.log("INFO| # $realm/$model uid=${auth.uid.take(8)} 静默回合：声明 ${allowedTools.size} 个 tools 但零 tool_calls + stop（模型选择直接回答，属正常收尾）")
        }
        val message = buildJsonObject {
            put("role", JsonPrimitive("assistant"))
            if (toolCalls.isEmpty()) {
                put("content", JsonPrimitive(content.toString()))
            } else {
                put("content", if (content.isEmpty()) JsonNull else JsonPrimitive(content.toString()))
                val calls = toolCalls.toSortedMap().values.toList()
                // 流被截断时（模型因 max_tokens 提前中止 finish_reason==length，或上游 EOF
                // 收尾却没发 data: [DONE]）tool_call 的 arguments 只剩半截 JSON —— 原样下发会让
                // 客户端解析非法 JSON 而卡死会话。对齐 Go upstream/truncation.go：**丢弃**残缺
                // 调用（不伪造成 {}），空参数的合法调用照常保留。
                val kept = if (finish == "length" || !sawDone) {
                    calls.filter { !isTruncatedArgs(it.args.toString()) }
                } else {
                    calls
                }
                if (kept.isNotEmpty()) {
                    put("tool_calls", buildJsonArray { kept.forEach { add(it.toJson()) } })
                }
            }
            if (reasoning.isNotEmpty()) put("reasoning_content", JsonPrimitive(reasoning.toString()))
        }
        val pt = if (usage.prompt > 0) usage.prompt else (String(req.body).length / 4).toLong()
        // 兜底估算必须与 prompt 侧同口径：上游没给 usage 时按「4 字符 ≈ 1 token」估，
        // 原来 completion 直接用字符数，会把口径放大 4 倍（面板的 token 与速率随之失真）。
        val ct = if (usage.completion > 0) usage.completion else (content.length / 4).toLong()
        val tt = if (usage.total > 0) usage.total else pt + ct
        val out = buildJsonObject {
            put("id", JsonPrimitive(id))
            put("object", JsonPrimitive("chat.completion"))
            put("created", JsonPrimitive(created))
            put("model", JsonPrimitive(model))
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("message", message)
                    put("finish_reason", JsonPrimitive(finish))
                })
            })
            put("usage", buildJsonObject {
                put("prompt_tokens", JsonPrimitive(pt))
                put("completion_tokens", JsonPrimitive(ct))
                put("total_tokens", JsonPrimitive(tt))
                // 缓存 / 推理明细必须跟着透传：客户端据此算命中率与推理开销，
                // 原实现只给三个总数，缓存信息在网关侧就被抹平了。
                // OpenAI 记 details.*，DeepSeek 记顶层 prompt_cache_hit_tokens —— 两种都给。
                put("prompt_tokens_details", buildJsonObject {
                    put("cached_tokens", JsonPrimitive(usage.cached))
                })
                put("completion_tokens_details", buildJsonObject {
                    put("reasoning_tokens", JsonPrimitive(usage.reasoning))
                })
                if (usage.cached > 0) {
                    put("prompt_cache_hit_tokens", JsonPrimitive(usage.cached))
                    put("prompt_cache_miss_tokens", JsonPrimitive((pt - usage.cached).coerceAtLeast(0)))
                }
            })
        }
        res.sendJson(200, out, mapOf("X-Request-Id" to reqId))
        val dur = System.currentTimeMillis() - start
        Gateway.pool.onSuccess(auth.uid, ct, dur, 0.0, model, pt, usage.cached)
        LogBus.log("| # $realm/$model uid=${auth.uid.take(8)} nonstream ${dur}ms tokens=$ct tools=${toolCalls.size} id=$reqId")
        return Hop(ok = true, pt, ct, tt)
    }

    /**
     * 出站请求的一行**结构化摘要**（替代原来把整个 JSON body 前 200 字符直接打进日志）。
     *
     * 为什么改：原日志把请求体原文（含 system 提示词与用户消息）截断后打出来，既长到折行
     * 难看、又把对话内容透进日志（隐私）。这里只报**结构信息**（消息/工具条数、是否流式、
     * 输出上限、思考档位），全部脱敏、单行可读；仅当 `logging.request_body_log` 打开时追加
     * 一段**已脱敏的 JSON 骨架**（键名与结构，长字符串折叠），供排查。
     */
    private fun outboundSummary(prepared: JsonObject, realm: String, model: String, uid: String, stream: Boolean): String {
        val sb = StringBuilder("\u2192 \u51fa\u7ad9 ")
        sb.append(realm).append('/').append(model)
        sb.append(" uid=").append(Mask.uid(uid))
        sb.append(if (stream) " stream" else " nonstream")
        (prepared["messages"] as? JsonArray)?.let { sb.append(" \u00b7 ").append(it.size).append(" \u6761\u6d88\u606f") }
        (prepared["tools"] as? JsonArray)?.let { if (it.isNotEmpty()) sb.append(" \u00b7 ").append(it.size).append(" \u4e2a\u5de5\u5177") }
        prepared["max_tokens"]?.primTextOrNull()?.let { sb.append(" \u00b7 max_tokens ").append(it) }
        prepared["reasoning_effort"]?.primTextOrNull()?.let { sb.append(" \u00b7 \u601d\u8003 ").append(it) }
        if (Gateway.store.config.logging.request_body_log) {
            sb.append(" \u00b7 body ").append(redactedSkeleton(prepared))
        }
        return sb.toString()
    }

    /** 脱敏 JSON 骨架：保留键名；数组只报长度；长字符串折叠；总长封顶 240 字符。 */
    private fun redactedSkeleton(obj: JsonObject): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in obj) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(k).append("\":")
            when (v) {
                is JsonObject -> sb.append(redactedSkeleton(v))
                is JsonArray -> sb.append('[').append(v.size).append(']')
                else -> {
                    val s = v.primTextOrNull() ?: "null"
                    if (s.length > 24) sb.append('"').append(s.take(24)).append("\u2026\"") else sb.append('"').append(s).append('"')
                }
            }
            if (sb.length > 240) { sb.append('\u2026').append('}'); return sb.toString() }
        }
        sb.append('}')
        return sb.toString()
    }

    /**
     * 错误处置的**统一入口**：只有 401 需要额外一次求证，其余原样交给账号池。
     *
     * 为什么 401 要特殊处理：网关边缘拦截（APISIX 的 401 页）与 token 真失效的响应体
     * 可能完全一样，只有 refresh 的结果能区分。旧实现「一次 401 就 Disable」的实案是
     * 两个健康号各 3 次 401 被判死、人工 revive 后立刻恢复（上游 issue #66）。
     *
     * 三分支：refresh 成功 → 落盘新凭证 + 软冷却（瞬时拦截）；被明确拒绝 → 禁用（真死）；
     * 无判词（传输错误 / 5xx / 429 / HTML 页）→ 软冷却，**绝不据此禁用**。
     */
    private fun noteError(
        auth: AuthEntry,
        kind: ErrKind,
        status: Int,
        model: String,
        body: String,
        retryAfterSec: Long = 0,
    ) {
        // 触发条件用「SESSION_DEAD **或** HTTP 401」：Classify 只在 body 命中特定文案时才
        // 出 SESSION_DEAD，而边缘拦截的 401（APISIX HTML 页、无业务信封）走的是 CLIENT ——
        // 那正是最需要求证的形态，只按 kind 判会把它漏掉。
        if (kind != ErrKind.SESSION_DEAD && status != 401) {
            Gateway.pool.onError(auth.uid, kind, status, model, body, retryAfterSec)
            return
        }
        val proof = proveSession(auth)
        when (proof.verdict) {
            SessionVerdict.ALIVE -> {
                // 必须落盘：只改内存的话，重启会拿旧 RT 去刷新，反而变成真死。
                proof.renewed?.let { Gateway.store.saveAuth(it) }
                // 只停 30s（不是 soft_rate 的 600s 起）：access token 在本端是 1h 固定到期，
                // 而续期点有两个（请求前 ensureFreshToken + 保活巡检），自然过期只会偶发一次；
                // 按 600s 罚会让每个号每次过期白停 10 分钟。30s 足够
                // 压住「同一时刻多个并发请求都带旧 token」的抖动，又几乎不损容量。
                Gateway.pool.softCooldownForSession(auth.uid, "网关 401 但 refresh 成功（瞬时拦截）", baseSec = 30)
                LogBus.log("| 401 求证：refresh 成功 → 瞬时拦截，不计 session dead（uid=${auth.uid.take(8)}）")
            }

            SessionVerdict.DEAD -> {
                Gateway.pool.markSessionDead(auth.uid)
                LogBus.log("| 401 求证：refresh 被明确拒绝 → session 真死，禁用（uid=${auth.uid.take(8)}）")
            }

            SessionVerdict.UNKNOWN -> {
                Gateway.pool.softCooldownForSession(auth.uid, "网关 401 且 refresh 无判词（软冷却，不计死）")
                LogBus.log("| 401 求证：refresh 未给出判词 → 软冷却，不计死（uid=${auth.uid.take(8)}）")
            }
        }
    }

    /** [noteError] 的 uid 重载（Responses 路径只持有 uid）。 */
    private fun noteError(
        uid: String,
        kind: ErrKind,
        status: Int,
        model: String,
        body: String,
        retryAfterSec: Long = 0,
    ) {
        val auth = Gateway.store.getAuth(uid)
        if (auth == null) {
            // 拿不到凭证就无法求证 —— 此时**不能**退回「未经求证就禁用」的老语义，
            // 只做软冷却（最坏情况是多轮转一次，代价远小于误杀）。
            if (kind == ErrKind.SESSION_DEAD || status == 401) {
                Gateway.pool.softCooldownForSession(uid, "401 但本地无凭证可求证（软冷却）", baseSec = 30)
            } else {
                Gateway.pool.onError(uid, kind, status, model, body, retryAfterSec)
            }
            return
        }
        noteError(auth, kind, status, model, body, retryAfterSec)
    }

    /**
     * 同一账号的 401 求证**串行化**，并且总是用**最新**凭证去刷新。
     *
     * 为什么必须这样：上游会轮换 refresh_token。并发请求同时对同一 uid 发 401 时，若各自
     * 拿同一份旧 RT 去刷新，先到的一次会让旧 RT 失效，后到的那次收到 4xx → 被判 DEAD →
     * 把一个完全健康的号**永久禁用**（正是本轮要消灭的误杀，换了个入口复发）。
     *
     * 二次读取最新 token：如果别的线程已经刷新成功（access_token 变了），本次 401 就是
     * 旧 token 造成的，直接判健康、不再重复打 refresh。
     */
    private fun proveSession(auth: AuthEntry): SessionProof = CredentialService.prove(auth)

    /**
     * 主动续期：access token 在本端是 **1 小时固定到期**（刷新响应不带 expiresIn 时按 3600
     * 记），而网关没有别的续期点 —— 不主动刷的话，每次自然过期都会先撞一次 401。
     *
     * 只在临期 120s 内动作；刷新失败就按原凭证继续（那条 401 路径会兜住）。
     *
     * **必须与 401 求证共用同一把 uid 锁**（见 [com.wb.api.upstream.CredentialService.withUidLock]）：token 到期那一刻，
     * `max_in_flight` 个并发请求会**同时**命中临期分支，各自拿同一份旧 RT 去刷 ——
     * 上游轮换 refresh_token 后，后到的几条必然 4xx，被 `proveSession` 判 DEAD 后
     * 就把一个健康号永久禁用了（与 1.6.7 修掉的是同一个误杀，只是从另一个入口复发）。
     * 锁内二次读最新凭证：别人已经刷过就直接用新的，不再重复打 refresh。
     */
    private fun ensureFreshToken(auth: AuthEntry): AuthEntry {
        if (auth.refresh_token.isBlank() || auth.access_expires_at <= 0) return auth
        if (auth.access_expires_at - System.currentTimeMillis() / 1000 > 120) return auth
        // 续期/落盘/单飞统一在 CredentialService（1.7.4 起：保活巡检、自检、面板批量都会
        // 触发续期，锁必须共用一份，否则并发轮换 refresh_token 会把健康号判死）。
        return CredentialService.renew(auth, minRemainingSec = 120) ?: auth
    }

    private fun mapError(
        res: Res,
        kind: ErrKind,
        body: String,
        model: String,
        selectionFailed: Boolean,
        realm: String = "",
        noPick: com.wb.api.pool.AccountPool.PickBreakdown? = null,
    ) {
        var msg = body.ifBlank {
            when (kind) {
                ErrKind.SOFT_RATE -> "rate limited: all accounts are cooling down, please wait a moment and try again"
                ErrKind.WAF_BLOCK -> "upstream WAF blocked"
                ErrKind.HARD_CREDIT -> "account credit exhausted"
                ErrKind.SESSION_DEAD -> "all accounts session dead, re-login required"
                ErrKind.CHANNEL_BLOCK -> "channel verification failed: upstream rejected the " +
                    "request as non-official-client traffic (HTTP 400 code=11-128/11128 request illegal)"
                ErrKind.UPSTREAM_BUSY -> "upstream queue is full, please retry in a few seconds"
                ErrKind.MODEL_MISSING -> "upstream does not have this model id (400 code 11102); pick another model"
                else -> "all accounts are temporarily unavailable, please retry later"
            }
        }
        val (code, errCode) = when (kind) {
            ErrKind.SOFT_RATE -> 429 to "rate_limit_exceeded"
            ErrKind.WAF_BLOCK -> 503 to "waf_ip_blocked"
            ErrKind.CONTENT_BLOCKED -> 400 to "content_blocked"
            ErrKind.PROMPT_TOO_LONG -> 400 to "prompt_too_long"
            ErrKind.IMAGE_INVALID -> 400 to "image_invalid"
            ErrKind.BAD_PARAMS, ErrKind.CLIENT -> 400 to "invalid_request_error"
            ErrKind.HARD_CREDIT -> 402 to "insufficient_credit"
            ErrKind.SESSION_DEAD -> 503 to "session_dead"
            // 渠道校验：这是**请求指纹**问题（首条 system / 会话头族 / UA），不是账号耗尽。
            // 停在默认的 503 no_healthy_account 会误导用户去查账号池（实测就发生过）。
            ErrKind.CHANNEL_BLOCK -> 400 to "channel_verification_blocked"
            // 11102/11158「这个模型用不了」：用 400 + 明确 code 讲清「不可重试，换个模型」。
            // 停在默认的 no_healthy_account 是「服务端过载」的语义，客户端会一直重试
            // （对齐上游 handler 的 ErrModelBlocked 分支与 issue #81）。
            ErrKind.MODEL_BLOCKED, ErrKind.MODEL_MISSING -> 400 to "model_unavailable"
            // 14003 模型繁忙：503 + Retry-After（上游客户端契约）。与 11102 的区别是
            // 「等一会儿再来」而不是「换模型」—— 语义错了客户端会做错决策。
            ErrKind.MODEL_BUSY -> 503 to "model_busy"
            // 6020/6021 渠道排队：回 **429 + Retry-After**（上游 10-29 修正，见 mapError 的
            // retryAfter 分支）。不能回 503：上游对这两个形态本身回的就是 429，客户端对 429
            // 才会按 Retry-After 自动排队重试；503 在多数 SDK 里是不可重试的服务端故障。
            ErrKind.UPSTREAM_BUSY -> 429 to "upstream_busy"
            else -> 503 to "no_healthy_account"
        }
        var finalCode = code
        var finalErrCode = errCode
        // 配额语义专用：`error.type = insufficient_quota` + `error.code = <上游业务码，数字>`。
        var finalErrType = "api_error"
        var finalNumCode: Int? = null
        // 全池在途占满（上游 issue #316）：号是好的，只是每个号都跑满 max_in_flight。
        // 回 503 等于说「服务挂了」，下游按服务不可用盲目重试反而把槽位压得更满；
        // 429 + Retry-After 是标准「过载，稍后重试」语义，客户端会照着头退避。
        if (selectionFailed && errCode == "no_healthy_account" && noPick?.onlyInFlightFull == true) {
            finalCode = 429
            finalErrCode = "pool_busy"
            msg = "all accounts are busy with in-flight requests; retry after a short wait"
        }
        // WAF realm 闸门（noteWaf）：pick 直接返回 null，lastKind 仍是 NONE —— 不显式识别
        // 就会落回 no_healthy_account（甚至被下面的 modelBlocked 覆盖成 model_unavailable，
        // 把「等 60 秒」误导成「换模型」）。
        if (selectionFailed && noPick?.waf == true && finalErrCode == "no_healthy_account") {
            finalCode = 503
            finalErrCode = "waf_ip_blocked"
            msg = "upstream WAF blocked this egress for ~60s; retry shortly"
        }
        // hint 必须按**覆盖后**的 finalErrCode 分支：pool_busy 是上面才由 no_healthy_account
        // 改写出来的，用未覆盖的 errCode 判会让 pool_busy 分支恒不可达、客户端拿到的是
        // 「check /status」这种指向错误方向的提示。
        var hint = when {
            finalErrCode == "pool_busy" ->
                "pool_busy: ${noPick?.inFlightFull ?: 0} account(s) at max in-flight; the accounts themselves are fine"
            finalErrCode == "no_healthy_account" ->
                "no healthy account available in pool; check /status or retry later" +
                    (noPick?.let { " · pick{${it.compact}}" } ?: "")
            finalErrCode == "channel_verification_blocked" ->
                "upstream's channel check rejected this request (11-128/11128) even after " +
                    "automatic resends; retry the turn — switching accounts will not help"
            else -> ""
        }

        // ★ 模型级阻塞覆盖上面的通用文案（对齐上游 ModelBlocked 覆盖，优先级最高）。
        //   条件与上游一致：**选号失败**（不是别的错误）且全池都被该模型冷却挡住。
        //   为什么要覆盖：Reason 就是台账里存的上游原文（已在上面的 msg 里带出），
        //   所以覆盖不会丢信息，反而补上上游不会告诉客户端的两件事 ——
        //   「有几个号被挡」和「最早什么时候解封」。
        // 只在「非 WAF 型失败」时判定模型级阻塞：WAF 封锁期内 pick 也会返回 null，
        // 那种情况必须保持 waf_ip_blocked 的语义，不能改写成 model_unavailable。
        if (selectionFailed && kind != ErrKind.WAF_BLOCK && noPick?.waf != true && finalErrCode != "pool_busy") {
            val block = Gateway.pool.modelBlocked(model, realm)
            if (block.blocked && modelBlockAllQuota(block)) {
                // ★ 全池该模型的锁**清一色是「用量配额」**（6004/6000：上游明说用量已超出
                //   频率限制、将在某时刻重置）。重置前重试**必然同样失败**，所以按配额语义
                //   回 429 + 上游原文，且**不发 Retry-After**：客户端普遍把它当「睡多久」的
                //   指令（官方 CLI 直接 delayMs = retry-after×1000，不设上限），把几十分钟
                //   的冷却原样报出去就是客户端静默挂起 —— 比报错更难排查（上游 handler.go）。
                //   与下面的「忙」分支互补：那个是瞬时（等就有效），这个是额度窗口（等到重置前都无效）。
                finalCode = 429
                finalErrCode = "insufficient_quota"
                finalErrType = "insufficient_quota"
                finalNumCode = if (block.reason.contains("6000")) 6000 else 6004
                if (block.reason.isNotBlank()) msg = block.reason
                val sb = StringBuilder("model_quota: ${block.count} account(s) hit this model's usage limit")
                if (block.until > 0) {
                    val iso = java.time.OffsetDateTime.ofInstant(
                        java.time.Instant.ofEpochSecond(block.until), java.time.ZoneId.systemDefault(),
                    )
                    sb.append("; resets at ").append(iso)
                }
                hint = sb.toString()
            } else if (block.blocked) {
                // 14003「忙」与 11102「不可用」是两种语义：前者等几秒就好，后者换模型才行。
                // 统一报 400 model_unavailable 会让客户端直接放弃（上游 issue #46 的实测）。
                val busy = block.reason.contains("14003") || block.reason.contains("model_busy") ||
                    block.reason.contains("繁忙") || block.reason.lowercase().contains("busy")
                finalCode = if (busy) 503 else 400
                finalErrCode = if (busy) "model_busy" else "model_unavailable"
                val sb = StringBuilder("model_blocked: ${block.count} account(s) cooling down this model")
                if (block.until > 0) {
                    val iso = java.time.OffsetDateTime.ofInstant(
                        java.time.Instant.ofEpochSecond(block.until), java.time.ZoneId.systemDefault(),
                    )
                    sb.append("; earliest unblock at ").append(iso)
                }
                if (block.reason.isNotBlank()) sb.append("; upstream: ").append(block.reason)
                hint = sb.toString()
            }
        }
        // 模型繁忙/限流给 Retry-After：客户端按头退避远好过盲撞（上游契约）。
        // 只有**真的知道**解封时刻才发 Retry-After：账号级软冷却不写模型台账，
        // 此时 modelBlocked.until = 0 —— 硬给一个 1 秒反而误导客户端立刻重撞。
        val retryAfter = when (finalErrCode) {
            "model_busy", "rate_limit_exceeded" -> {
                val block = Gateway.pool.modelBlocked(model, realm)
                // 只到「解封时刻还没到」才发具体秒数：已过期（until <= now）说明台账陈旧。
                val nowSec = System.currentTimeMillis() / 1000
                if (block.until > nowSec) (block.until - nowSec).coerceIn(1, 60)
                // 模型忙但台账没给时刻：回 5s 兜底。不发头等于「立刻重试」，客户端会连着
                // 撞同一个忙模型；5s 与 pool_busy / upstream_busy 的缺省同档，不会长到挂起。
                // 账号级限流（rate_limit_exceeded）仍不发 —— 客户端有自己的退避策略。
                else if (finalErrCode == "model_busy") 5L else 0L
            }
            // 全池在途占满：名额随请求收尾释放，无法预估，固定 5s（与 upstream_busy 缺省同档）。
            "pool_busy" -> 5L
            // 6020/6021 排队：优先用上游给的口径（body 的 data.retry_after，6020 实测 40s），
            // 拿不到按 5s 兜底；封顶 600s —— 客户端把这个头当「睡多久」的指令且不设上限，
            // 报几十分钟出去就是静默挂起（比报错更难排查）。
            "upstream_busy" -> {
                val fromBody = Classify.parseQueueRetryAfter(body)
                (if (fromBody > 0) fromBody else 5L).coerceIn(1, 600)
            }
            else -> 0L
        }
        if (retryAfter > 0) {
            res.sendError(
                finalCode, msg, finalErrCode, hint,
                mapOf("Retry-After" to retryAfter.toString()),
                errType = finalErrType, numCode = finalNumCode,
            )
        } else {
            res.sendError(finalCode, msg, finalErrCode, hint, errType = finalErrType, numCode = finalNumCode)
        }
    }

    /**
     * 全池该模型被挡是否**清一色是「用量配额」**（6004 / 6000）。
     *
     * 判据复用既有分类：[com.wb.api.upstream.RateLimit.isModelRateLimit] 命中 6004 与
     * 「6000 + 换模型提示」，14003 不在其中；再用 isModelBusy 排除瞬时繁忙。两者合起来
     * 就是「模型级限流、但不是瞬时忙」= 额度窗口。
     *
     * 锁因不是上游原文（本端标记串、11102 混锁等）时不认，保持旧的兜底行为 ——
     * 错把「模型不存在」报成「额度耗尽」会让用户去等一个永远不会恢复的窗口。
     */
    private fun modelBlockAllQuota(block: com.wb.api.pool.ModelBlockStatus): Boolean {
        if (!block.blocked || block.reasons.isEmpty()) return false
        return block.reasons.all { r ->
            com.wb.api.upstream.RateLimit.isModelRateLimit(r) &&
                !com.wb.api.upstream.Classify.isModelBusy(r)
        }
    }

    // ============================================================
    // Responses API 适配器（/v1/responses）
    // ============================================================

    internal object Responses {

        /** 转换结果：chat 请求体 + 客户端要的思考档位（响应里回显）+ 工具存在性 + 请求侧回显 + 拒绝原因。 */
        data class Converted(
            val chat: JsonObject,
            val effort: String,
            /** 要原样回显进响应对象的请求侧字段（透传证据：客户端据此确认参数被接受）。 */
            val echo: JsonObject = JsonObject(emptyMap()),
            /** 非 null ⇒ 该请求本网关无法支持，直接以此文本 400 终止（不要静默丢弃）。 */
            val reject: String? = null,
        )

        /** Responses 与 chat/completions **同名同义**、可直接透传的顶层字段。 */
        private val EXTRA_PASSTHROUGH = listOf(
            "store", "service_tier", "prompt_cache_key", "safety_identifier", "parallel_tool_calls",
        )

        /** Responses 请求里携带、但本网关无法映射到上游的字段（记录一次，便于排查）。 */
        private val UNMAPPED = listOf("background", "truncation", "include", "max_tool_calls", "context_management")

        /** 指纹脱敏丢弃的字段：脱敏开着时不允许回显（回显会与「上游并未收到」自相矛盾）。 */
        val SANITIZED_ECHO = setOf("metadata", "store", "user", "safety_identifier")

        /** 会被回显到响应对象里的请求侧字段（官方 response 对象本身就包含这些）。 */
        private val ECHO_KEYS = listOf(
            "store", "metadata", "service_tier", "prompt_cache_key", "safety_identifier",
            "parallel_tool_calls", "truncation", "include", "text", "instructions",
            "max_output_tokens", "previous_response_id", "conversation", "tool_choice",
            "tools", "temperature", "top_p", "top_logprobs", "user",
        )

        private fun JsonObject.str(k: String): String = this[k]?.primText() ?: ""

        // ---------------- 请求侧 ----------------

        /**
         * Responses 请求 → chat/completions 请求体。
         *
         * 透传策略分三类，明确区分「映射」「直通」「无法支持」：
         *  1. 同名同义 → 直通（temperature/top_p/seed/stop/penalties/logit_bias/user/metadata/
         *     store/service_tier/prompt_cache_key/safety_identifier/parallel_tool_calls）；
         *  2. 不同名但可映射 → `max_output_tokens→max_tokens`、`text.format→response_format`、
         *     `text.verbosity→verbosity`、`top_logprobs→logprobs+top_logprobs`、
         *     `reasoning.effort→reasoning_effort`、`instructions→system`、
         *     `input` items→messages、`previous_response_id/conversation`→conversation_id；
         *  3. 无对应能力 → **明确报错或记日志**，绝不假装成功（background/truncation/include/
         *     max_tool_calls/context_management）。
         */
        fun toChatRequest(raw: JsonObject): Converted {
            val effort = extractEffort(raw)
            val tools = convertTools(raw["tools"])

            // 需要「服务端状态」的形态本网关给不了（无状态网关），必须显式拒绝而不是假装在跑。
            if (raw["background"]?.primText()?.toBoolean() == true) {
                return Converted(
                    buildJsonObject { put("model", JsonPrimitive(raw.str("model"))) }, effort,
                    reject = "this gateway does not support `background: true` (no server-side job store); " +
                        "please use stream=true with a persistent connection.",
                )
            }

            val unmappedUsed = UNMAPPED.filter { raw.containsKey(it) && raw[it] !is JsonNull }
            if (unmappedUsed.isNotEmpty()) {
                LogBus.log("[sys] /v1/responses：请求含无法映射的字段 ${unmappedUsed.joinToString()}，已按「忽略」处理")
            }

            val conversationId = conversationIdOf(raw)

            val chat = buildJsonObject {
                put("model", JsonPrimitive(raw.str("model")))
                for (k in PASSTHROUGH) raw[k]?.let { if (it !is JsonNull) put(k, it) }
                for (k in EXTRA_PASSTHROUGH) raw[k]?.let { if (it !is JsonNull) put(k, it) }

                // structured outputs：text.format → response_format；text.verbosity → verbosity
                (raw["text"] as? JsonObject)?.let { text ->
                    text["format"]?.let { fmt ->
                        val fo = runCatching { fmt.jsonObject }.getOrNull()
                        when (fo?.get("type")?.primText()) {
                            "json_schema" -> put("response_format", buildJsonObject {
                                put("type", JsonPrimitive("json_schema"))
                                put("json_schema", buildJsonObject {
                                    fo["name"]?.let { put("name", it) }
                                    fo["schema"]?.let { put("schema", it) }
                                    fo["strict"]?.let { put("strict", it) }
                                })
                            })
                            "json_object" -> put("response_format", buildJsonObject { put("type", JsonPrimitive("json_object")) })
                        }
                    }
                    text["verbosity"]?.let { put("verbosity", it) }
                }

                if (tools != null) put("tools", tools)
                convertToolChoice(raw["tool_choice"])?.let { put("tool_choice", it) }
                (raw["max_output_tokens"] ?: raw["max_tokens"])?.let { put("max_tokens", it) }
                // top_logprobs 必须与 logprobs=true 同时出现，否则上游会忽略（官方语义）。
                raw["top_logprobs"]?.let {
                    put("logprobs", JsonPrimitive(true))
                    put("top_logprobs", it)
                }
                // 思考档位：**顶层 reasoning_effort** —— 上游（DeepSeek 系）认这个键，
                // 配合 Rewrite.injectThinking 注入的 thinking.type=enabled 一起生效。
                if (effort.isNotBlank()) put("reasoning_effort", JsonPrimitive(effort))

                put("messages", buildMessages(raw))

                // previous_response_id / conversation 仅用于粘性 + 缓存命名空间（本网关无状态存储）
                if (conversationId != null) put("conversation_id", JsonPrimitive(conversationId))
            }
            if (raw.containsKey("tools") && tools == null) {
                LogBus.log("[sys] /v1/responses：请求只包含内置工具（web_search 等），上游不支持，已忽略 tools")
            }
            val echo = buildJsonObject {
                for (k in ECHO_KEYS) raw[k]?.let { if (it !is JsonNull) put(k, it) }
            }
            return Converted(chat, effort, echo = echo)
        }

        /** 会话标识：`previous_response_id` 与 `conversation`（字符串或对象形态）都接。 */
        private fun conversationIdOf(raw: JsonObject): String? {
            raw["previous_response_id"]?.primText()?.takeIf { it.isNotBlank() }?.let { return "resp:" + it }
            return when (val c = raw["conversation"]) {
                is JsonPrimitive -> c.content.takeIf { it.isNotBlank() }?.let { "resp:" + it }
                is JsonObject -> (c["id"]?.primText())?.takeIf { it.isNotBlank() }?.let { "resp:" + it }
                else -> null
            }
        }

        /** 思考档位提取：兼容 reasoning.effort（对象/字符串）、顶层 reasoning_effort。 */
        private fun extractEffort(raw: JsonObject): String {
            val nested = when (val r = raw["reasoning"]) {
                is JsonObject -> r["effort"]?.primText()
                is JsonPrimitive -> r.content
                else -> null
            }
            return (nested ?: raw["reasoning_effort"]?.primText() ?: "").trim()
        }

        /**
         * 扁平 tools → 嵌套 tools。
         *
         * Responses：`{"type":"function","name":..,"description":..,"parameters":{..},"strict":true}`
         * chat/completions：`{"type":"function","function":{name,description,parameters,strict}}`
         * 原实现原样透传扁平结构 → 上游按 chat 协议解析不到 function → 工具调用必然失败。
         */
        private fun convertTools(tools: JsonElement?): JsonArray? {
            val arr = tools as? JsonArray ?: return null
            val out = ArrayList<JsonElement>()
            for (el in arr) {
                val o = runCatching { el.jsonObject }.getOrNull() ?: continue
                val nested = o["function"] as? JsonObject
                val type = o.str("type")
                if (type != "function" && type.isNotBlank()) continue // 内置工具：上游不支持
                val name = nested?.str("name")?.takeIf { it.isNotBlank() } ?: o.str("name")
                if (name.isBlank()) continue
                val desc = nested?.str("description")?.takeIf { it.isNotBlank() } ?: o.str("description")
                val params = nested?.get("parameters") ?: o["parameters"]
                val strict = nested?.get("strict") ?: o["strict"]
                out += buildJsonObject {
                    put("type", JsonPrimitive("function"))
                    put("function", buildJsonObject {
                        put("name", JsonPrimitive(name))
                        if (desc.isNotBlank()) put("description", JsonPrimitive(desc))
                        put("parameters", params ?: buildJsonObject {
                            put("type", JsonPrimitive("object"))
                            put("properties", buildJsonObject { })
                        })
                        // Responses 里 strict 默认为 true；此处**只在客户端显式给出时**透传，
                        // 避免把不满足 strict 约束的 schema 强行标记为 strict 而被上游拒绝。
                        strict?.let { if (it !is JsonNull) put("strict", it) }
                    })
                }
            }
            return if (out.isEmpty()) null else JsonArray(out)
        }

        private fun convertToolChoice(tc: JsonElement?): JsonElement? {
            return when (tc) {
                null, is JsonNull -> null
                is JsonPrimitive -> if (tc.content in setOf("auto", "none", "required")) JsonPrimitive(tc.content) else null
                is JsonObject -> {
                    val type = tc.str("type")
                    val name = tc["name"]?.primText()
                        ?: (tc["function"] as? JsonObject)?.str("name")
                    // 显式标注类型：内层 when 分支的公共超类型会被推断为 Any?，不标注会与返回类型冲突。
                    val res: JsonElement? = when {
                        type == "function" && !name.isNullOrBlank() -> buildJsonObject {
                            put("type", JsonPrimitive("function"))
                            put("function", buildJsonObject { put("name", JsonPrimitive(name)) })
                        }
                        type == "auto" || type == "none" || type == "required" -> JsonPrimitive(type)
                        else -> null
                    }
                    res
                }
                else -> null
            }
        }

        /** input items → chat messages（含工具往返与 reasoning 回填）。 */
        private fun buildMessages(raw: JsonObject): JsonArray {
            val msgs = ArrayList<JsonElement>()
            raw["instructions"]?.primText()?.takeIf { it.isNotBlank() }?.let {
                msgs += buildJsonObject { put("role", JsonPrimitive("system")); put("content", JsonPrimitive(it)) }
            }
            var pendingReasoning = ""
            when (val input = raw["input"]) {
                is JsonPrimitive -> if (input.content.isNotBlank()) {
                    msgs += buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive(input.content)) }
                }
                is JsonArray -> input.forEach { item ->
                    val o = runCatching { item.jsonObject }.getOrNull() ?: return@forEach
                    val type = o.str("type").ifBlank { if (o.containsKey("role")) "message" else "" }
                    when (type) {
                        "message" -> {
                            val role = o.str("role").ifBlank { "user" }.let { if (it == "developer") "system" else it }
                            // 注意：lambda 内不能用 continue，需用 return@forEach
                            val content = convertContent(o["content"]) ?: return@forEach
                            val m = buildJsonObject {
                                put("role", JsonPrimitive(role))
                                put("content", content)
                            }
                            // 回填推理轨迹（DeepSeek 系上游认 reasoning_content）
                            if (pendingReasoning.isNotBlank() && role == "assistant") {
                                msgs += JsonObject(m.toMutableMap().apply { put("reasoning_content", JsonPrimitive(pendingReasoning)) })
                            } else msgs += m
                            pendingReasoning = ""
                        }
                        "function_call" -> {
                            val callId = o.str("call_id").ifBlank { o.str("id") }
                            if (callId.isBlank() || o.str("name").isBlank()) return@forEach
                            val tc = buildJsonObject {
                                put("id", JsonPrimitive(callId))
                                put("type", JsonPrimitive("function"))
                                put("function", buildJsonObject {
                                    put("name", JsonPrimitive(o.str("name")))
                                    put("arguments", JsonPrimitive(argumentsToString(o["arguments"])))
                                })
                            }
                            appendToolCall(msgs, tc, pendingReasoning)
                            pendingReasoning = ""
                        }
                        "function_call_output" -> {
                            val callId = o.str("call_id")
                            if (callId.isBlank()) return@forEach
                            msgs += buildJsonObject {
                                put("role", JsonPrimitive("tool"))
                                put("tool_call_id", JsonPrimitive(callId))
                                put("content", JsonPrimitive(outputToString(o["output"])))
                            }
                        }
                        "reasoning" -> pendingReasoning = summaryText(o)
                        else -> LogBus.log("[sys] /v1/responses 忽略不支持的 input item: $type")
                    }
                }
                else -> {}
            }
            return JsonArray(msgs)
        }

        /** 把 function_call 合并进「上一条只有 tool_calls 的 assistant 消息」（OpenAI 的标准形态）。 */
        private fun appendToolCall(msgs: ArrayList<JsonElement>, tc: JsonObject, reasoning: String) {
            val last = msgs.lastOrNull() as? JsonObject
            val lastIsToolCallAssistant = last != null && last.str("role") == "assistant" &&
                last["tool_calls"] is JsonArray && (last["content"] == null || last["content"] is JsonNull)
            if (lastIsToolCallAssistant) {
                val merged = (last["tool_calls"] as JsonArray).toMutableList()
                merged += tc
                msgs[msgs.size - 1] = JsonObject(last.toMutableMap().apply { put("tool_calls", JsonArray(merged)) })
            } else {
                msgs += buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonNull)
                    put("tool_calls", JsonArray(listOf(tc)))
                    if (reasoning.isNotBlank()) put("reasoning_content", JsonPrimitive(reasoning))
                }
            }
        }

        private fun convertContent(content: JsonElement?): JsonElement? = when (content) {
            null, is JsonNull -> null
            is JsonPrimitive -> content
            is JsonArray -> {
                val parts = ArrayList<JsonElement>()
                for (el in content) {
                    val p = runCatching { el.jsonObject }.getOrNull() ?: continue
                    when (p.str("type")) {
                        "input_text", "output_text", "text", "summary_text" ->
                            parts += buildJsonObject {
                                put("type", JsonPrimitive("text"))
                                put("text", JsonPrimitive(p.str("text")))
                            }
                        "input_image", "image_url" -> {
                            val url = p.str("image_url").ifBlank { p.str("url") }
                                .ifBlank { (p["image_url"] as? JsonObject)?.str("url") ?: "" }
                            if (url.isNotBlank()) {
                                parts += buildJsonObject {
                                    put("type", JsonPrimitive("image_url"))
                                    put("image_url", buildJsonObject { put("url", JsonPrimitive(url)) })
                                }
                            }
                        }
                    }
                }
                when {
                    parts.isEmpty() -> null
                    parts.size == 1 && (parts[0] as? JsonObject)?.str("type") == "text" ->
                        parts[0].jsonObject["text"]
                    else -> JsonArray(parts)
                }
            }
            else -> null
        }

        /** function_call.arguments 可能是字符串（标准）也可能是对象（部分客户端）→ 统一为字符串。 */
        private fun argumentsToString(a: JsonElement?): String = when (a) {
            null, is JsonNull -> "{}"
            is JsonPrimitive -> a.content.ifBlank { "{}" }
            else -> AppJson.encodeToString(JsonElement.serializer(), a)
        }

        private fun outputToString(o: JsonElement?): String = when (o) {
            null, is JsonNull -> ""
            is JsonPrimitive -> o.content
            is JsonArray -> o.joinToString("") { el ->
                runCatching { el.jsonObject }.getOrNull()?.str("text") ?: (el as? JsonPrimitive)?.content ?: ""
            }
            else -> AppJson.encodeToString(JsonElement.serializer(), o)
        }

        /**
         * reasoning item → 纯文本。
         *
         * 两个字段都可能是**数组**（官方定义：`summary: [{type:"summary_text",text}]`、
         * `content: [{type:"reasoning_text",text}]`），旧实现只读了 summary 数组、
         * 且把 content 当字符串追加 —— content 为数组时会直接抛
         * 「is not a JsonPrimitive」（多轮里客户端回传 reasoning item 就命中）。
         * 现在两者都按数组遍历提取 text，最后才退回「content 是字符串」的历史形态。
         */
        private fun summaryText(item: JsonObject): String = buildString {
            fun fromArray(key: String) {
                (item[key] as? JsonArray)?.forEach { s ->
                    runCatching { s.jsonObject }.getOrNull()?.str("text")?.let { append(it) }
                }
            }
            fromArray("summary")
            if (isEmpty()) fromArray("content")
            if (isEmpty()) append(item.str("content"))
        }

        // ---------------- 响应侧 ----------------

        private fun newId(prefix: String) = prefix + Ids.requestId().replace("-", "").take(24)

        private fun usageJson(p: Long, c: Long, t: Long, cached: Long, reasoning: Long) = buildJsonObject {
            put("input_tokens", JsonPrimitive(p))
            put("input_tokens_details", buildJsonObject { put("cached_tokens", JsonPrimitive(cached)) })
            put("output_tokens", JsonPrimitive(c))
            put("output_tokens_details", buildJsonObject { put("reasoning_tokens", JsonPrimitive(reasoning)) })
            put("total_tokens", JsonPrimitive(t))
        }

        /**
         * Responses 响应对象。
         *
         * [echo] 是**请求侧字段的回显**（store / metadata / service_tier / prompt_cache_key /
         * truncation / text / instructions / max_output_tokens / parallel_tool_calls / tools …）。
         * 官方 Responses 响应体本来就带这些字段：不回显，客户端会以为参数被网关吞掉了
         * ——用户反馈的「透传不彻底」有一半指的就是这里。
         */
        private fun envelope(
            id: String, model: String, createdAt: Long, status: String,
            output: JsonElement, p: Long, c: Long, t: Long,
            effort: String = "", err: String? = null,
            cached: Long = 0, reasoning: Long = 0, echo: JsonObject? = null,
            /** 非 null ⇒ 写入 incomplete_details.reason（status=incomplete，见 forwardStream）。 */
            incompleteReason: String? = null,
        ): JsonObject {
            // 在 builder 外先判定：buildJsonObject 的接收者是 builder 而非 Map，
            // 直接调 containsKey 会解析不到（编译期 unresolved）。
            val hasParallel = echo?.containsKey("parallel_tool_calls") ?: false
            val hasToolChoice = echo?.containsKey("tool_choice") ?: false
            return buildJsonObject {
                put("id", JsonPrimitive(id))
                put("object", JsonPrimitive("response"))
                put("created_at", JsonPrimitive(createdAt))
                put("status", JsonPrimitive(status))
                put("model", JsonPrimitive(model))
                put("output", output)
                // 回显思考档位：客户端（及其 UI）据此展示/校验「思考等级是否生效」。
                if (effort.isNotBlank()) put("reasoning", buildJsonObject {
                    put("effort", JsonPrimitive(effort))
                    put("summary", JsonNull)
                })
                put("error", if (err == null) JsonNull else buildJsonObject {
                    put("code", JsonPrimitive("upstream_error"))
                    put("message", JsonPrimitive(err))
                })
                put(
                    "incomplete_details",
                    if (incompleteReason == null) JsonNull
                    else buildJsonObject { put("reason", JsonPrimitive(incompleteReason)) },
                )
                if (echo != null) for ((k, v) in echo) put(k, v)
                if (!hasParallel) put("parallel_tool_calls", JsonPrimitive(true))
                if (!hasToolChoice) put("tool_choice", JsonPrimitive("auto"))
                put("usage", usageJson(p, c, t, cached, reasoning))
            }
        }

        private fun reasoningItem(text: String, itemId: String = newId("rs_")): JsonObject = buildJsonObject {
            put("type", JsonPrimitive("reasoning"))
            put("id", JsonPrimitive(itemId))
            put("status", JsonPrimitive("completed"))
            put("summary", buildJsonArray {
                add(buildJsonObject {
                    put("type", JsonPrimitive("summary_text"))
                    put("text", JsonPrimitive(text))
                })
            })
        }

        private fun messageItem(text: String, itemId: String = newId("msg_")): JsonObject = buildJsonObject {
            put("type", JsonPrimitive("message"))
            put("id", JsonPrimitive(itemId))
            put("status", JsonPrimitive("completed"))
            put("role", JsonPrimitive("assistant"))
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", JsonPrimitive("output_text"))
                    put("text", JsonPrimitive(text))
                    put("annotations", buildJsonArray { })
                })
            })
        }

        /** chat 的 tool_call → Responses 的 function_call item。 */
        private fun functionCallItem(tc: JsonObject, itemId: String = newId("fc_")): JsonObject {
            val fn = tc["function"] as? JsonObject
            return buildJsonObject {
                put("type", JsonPrimitive("function_call"))
                put("id", JsonPrimitive(itemId))
                put("call_id", JsonPrimitive(tc.str("id").ifBlank { newId("call_") }))
                put("name", JsonPrimitive(fn?.str("name") ?: ""))
                put("arguments", JsonPrimitive(fn?.str("arguments")?.ifBlank { "{}" } ?: "{}"))
                put("status", JsonPrimitive("completed"))
            }
        }

        private fun outputItems(text: String, reasoning: String, toolCalls: Collection<ToolAcc>): JsonArray = buildJsonArray {
            if (reasoning.isNotBlank()) add(reasoningItem(reasoning))
            if (text.isNotBlank()) add(messageItem(text))
            toolCalls.forEach { add(functionCallItem(it.toJson())) }
        }

        /** 非流式：聚合上游 chat 流 → Responses 对象（含 function_call 输出与缓存用量）。 */
        fun aggregate(
            res: Res, resp: okhttp3.Response, uid: String, clientModel: String, realm: String,
            model: String, reqId: String, start: Long, req: Req, effort: String,
            echo: JsonObject = JsonObject(emptyMap()), allowedTools: Set<String> = emptySet(),
        ): Hop {
            val content = StringBuilder()
            val reasoning = StringBuilder()
            val toolCalls = LinkedHashMap<Int, ToolAcc>()
            var errFrame: String? = null
            var finish: String? = null
            var sawDone = false
            var usage = Tokens()
            val reader = BufferedReader(InputStreamReader(bodyStreamOf(resp)))
            try {
                while (true) {
                    // 读失败不能冒泡：此时还没有向客户端写过任何字节，但异常逸出会被
                    // runPipeline 当成 responder 异常记到账号头上。按「断流」处理（下方
                    // !sawDone 会标 incomplete），错误分类留给真正的上游失败。
                    val line = try {
                        reader.readLine()
                    } catch (e: Throwable) {
                        LogBus.log("| # $realm/$model responses 上游流中断（非流式）: ${e.message}")
                        null
                    } ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.substring(5).trim()
                    if (payload == "[DONE]") { sawDone = true; break }
                    // 一行多 JSON（issue #197）：整行能解析就用整行，否则按顶层值边界拆开
                    // 逐个并入。非流式同样要拆 —— 否则半条事件的 usage / tool_calls 会静默丢失。
                    val frames = SseSplit.splitFrames(payload)
                    var stop = false
                    for ((p, el) in frames) {
                        // 内嵌失败帧：与 chat 非流式同一口径（见 [embeddedErrorPayload]）。
                        embeddedErrorPayload(el)?.let { errFrame = it; stop = true; break }
                        if (el.containsKey("error")) { errFrame = p; stop = true; break }
                        usage = usage.merge(el)
                        (el["choices"] as? JsonArray)?.firstOrNull()?.objOrNull()?.let { ch ->
                            ch["finish_reason"]?.primText()?.takeIf { it.isNotBlank() && it != "null" }?.let { finish = it }
                            val d = ch["delta"]?.objOrNull()
                            d?.get("content")?.primText()?.let { content.append(it) }
                            d?.get("reasoning_content")?.primText()?.let { reasoning.append(it) }
                            collectToolCalls(d, toolCalls)
                        }
                    }
                    if (stop) break
                }
            } finally { runCatching { reader.close() } }

            if (errFrame != null) {
                val ef = errFrame
                val kind = Classify.frame(ef)
                noteError(uid, kind, 200, model, ef)
                LogBus.log("| # $realm/$model responses 上游 error 帧 kind=$kind payload=${ef.safeTake(200).replace('\n', ' ')}")
                // 走与 chat 完全相同的错误映射：**不能**用简化的 mapCode —— 那会把
                // 6020/6021 排队（该回 429 + Retry-After 让客户端排队）与渠道校验拦截
                // （该回 502 + 说明）都压成不可重试的 503，同一次上游失败在两个端点得到
                // 两种语义，客户端据此做的重试决策就会错一半。
                // 错误体已回写 → sent=true，避免被 runPipeline 当成「未发数据」而重试。
                mapError(res, kind, ef, model, false, realm)
                return Hop(ok = false, sent = true, errKind = kind, errBody = ef, answered = true)
            }

            val pt = if (usage.prompt > 0) usage.prompt else (String(req.body).length / 4).toLong()
            // 兜底估算必须与 prompt 侧同口径：上游没给 usage 时按「4 字符 ≈ 1 token」估，
            // 原来 completion 直接用字符数，会把口径放大 4 倍（面板的 token 与速率随之失真）。
            val ct = if (usage.completion > 0) usage.completion else (content.length / 4).toLong()
            val tt = if (usage.total > 0) usage.total else pt + ct
            // 与 chat 路径同口径（见 [isTruncatedArgs] / Go upstream/truncation.go）：截断时
            // 丢弃 arguments 残缺的 tool_call（原样下发非法 JSON 会让客户端卡死会话），并把
            // 响应标记为 incomplete，告诉客户端「生成未完成、可继续」。
            // DSML 还原（非流式）：没有结构化 tool_calls 时把正文里的标记还原成调用。
            val extraCalls = ArrayList<ToolAcc>()
            if (toolCalls.isEmpty() && content.contains(Dsml.PIPE)) {
                val r = Dsml.Repair(allowedTools)
                val fed = r.feed(content.toString())
                val tail = r.flush()
                if (fed.second.isNotEmpty()) {
                    content.setLength(0)
                    content.append(fed.first).append(tail)
                    fed.second.forEachIndexed { i, c ->
                        val acc = ToolAcc()
                        acc.id = "call_" + System.nanoTime() + "_" + i
                        acc.name = c.name
                        acc.args.append(c.arguments)
                        extraCalls.add(acc)
                    }
                    LogBus.log("| # $realm/$model responses DSML 还原 ${fed.second.size} 个调用（非流式）：${fed.second.joinToString { it.name }}")
                }
            }
            // 与 chat 非流式同一口径：**未见 [DONE] 就是断流**，此时即使上游给了
            // finish_reason=tool_calls，arguments 也可能只剩半截 JSON —— 原样下发会让客户端
            // JSON.parse 失败、会话卡死（chat 路径早就这么判，Responses 这里漂移了）。
            val truncated = finish == "length" || !sawDone
            val calls = toolCalls.toSortedMap().values.toList()
            val kept = if (truncated) calls.filter { !isTruncatedArgs(it.args.toString()) } else calls
            val obj = envelope(
                newId("resp_"), clientModel, System.currentTimeMillis() / 1000,
                if (truncated) "incomplete" else "completed",
                outputItems(content.toString(), reasoning.toString(), kept + extraCalls),
                pt, ct, tt, effort, null, usage.cached, usage.reasoning, echo,
                incompleteReason = if (truncated) "max_output_tokens" else null,
            )
            res.sendJson(200, obj, mapOf("X-Request-Id" to reqId))
            val dur = System.currentTimeMillis() - start
            Gateway.pool.onSuccess(uid, ct, dur, 0.0, model, pt, usage.cached)
            LogBus.log(
                "| # $realm/$model responses nonstream ${dur}ms tokens=$ct cached=${usage.cached} " +
                    "reasoning=${usage.reasoning} tools=${toolCalls.size} effort=${effort.ifBlank { "-" }}" +
                    (if (truncated) " [截断→incomplete]" else "") + " id=$reqId",
            )
            return Hop(ok = true, pt, ct, tt)
        }

        /**
         * 流式：上游 chat chunk → Responses 事件流。
         *
         * 事件序列（官方规格）：response.created / in_progress →
         * [reasoning: output_item.added → reasoning_summary_part.added → reasoning_summary_text.delta×N → done] →
         * [message: output_item.added → content_part.added → output_text.delta×N → text.done → part.done → item.done] →
         * [function_call: output_item.added → function_call_arguments.delta×N → arguments.done → item.done] →
         * response.completed。
         */
        fun forwardStream(
            res: Res, resp: okhttp3.Response, uid: String, clientModel: String, realm: String,
            model: String, reqId: String, start: Long, effort: String,
            echo: JsonObject = JsonObject(emptyMap()), allowedTools: Set<String> = emptySet(),
        ): Hop {
            res.beginStream(200, "text/event-stream", mapOf(
                "Cache-Control" to "no-cache", "X-Accel-Buffering" to "no", "X-Request-Id" to reqId,
            ))
            val id = newId("resp_")
            val createdAt = System.currentTimeMillis() / 1000
            var seq = 0

            fun ev(type: String, data: JsonObject) {
                seq++
                res.chunk("event: $type\ndata: ${AppJson.encodeToString(JsonObject.serializer(), JsonObject(data.toMutableMap().apply { put("sequence_number", JsonPrimitive(seq)) }))}\n\n")
            }

            ev("response.created", buildJsonObject {
                put("type", JsonPrimitive("response.created"))
                put("response", envelope(id, clientModel, createdAt, "in_progress", buildJsonArray { }, 0, 0, 0, effort))
            })
            ev("response.in_progress", buildJsonObject {
                put("type", JsonPrimitive("response.in_progress"))
                put("response", envelope(id, clientModel, createdAt, "in_progress", buildJsonArray { }, 0, 0, 0, effort))
            })

            val content = StringBuilder()
            val reasoning = StringBuilder()
            val toolCalls = LinkedHashMap<Int, ToolAcc>()
            val outIndex = LinkedHashMap<String, Int>()

            var reasoningItemId = ""
            var messageItemId = ""
            val toolItemIds = HashMap<Int, String>()

            // DSML 修复器：正文里的原生工具标记还原成 function_call（见 upstream/Dsml.kt）。
            val repair = Dsml.Repair(allowedTools, allowUnknown = true)
            val markupCalls = ArrayList<Dsml.Call>()
            var sawFinish = false

            fun emitText(piece: String) {
                if (piece.isEmpty()) return
                if (messageItemId.isEmpty()) {
                    messageItemId = newId("msg_")
                    outIndex["message"] = outIndex.size
                    ev("response.output_item.added", buildJsonObject {
                        put("type", JsonPrimitive("response.output_item.added"))
                        put("output_index", JsonPrimitive(outIndex["message"] ?: 0))
                        put("item", buildJsonObject {
                            put("id", JsonPrimitive(messageItemId)); put("type", JsonPrimitive("message"))
                            put("status", JsonPrimitive("in_progress")); put("role", JsonPrimitive("assistant"))
                            put("content", buildJsonArray { })
                        })
                    })
                    ev("response.content_part.added", buildJsonObject {
                        put("type", JsonPrimitive("response.content_part.added"))
                        put("item_id", JsonPrimitive(messageItemId))
                        put("output_index", JsonPrimitive(outIndex["message"] ?: 0))
                        put("content_index", JsonPrimitive(0))
                        put("part", buildJsonObject {
                            put("type", JsonPrimitive("output_text")); put("text", JsonPrimitive(""))
                            put("annotations", buildJsonArray { })
                        })
                    })
                }
                content.append(piece)
                ev("response.output_text.delta", buildJsonObject {
                    put("type", JsonPrimitive("response.output_text.delta"))
                    put("item_id", JsonPrimitive(messageItemId))
                    put("output_index", JsonPrimitive(outIndex["message"] ?: 0))
                    put("content_index", JsonPrimitive(0))
                    put("delta", JsonPrimitive(piece))
                })
            }

            var errFrame: String? = null
            var usage = Tokens()
            // 收尾信号：`finish_reason`（normal stop / length / tool_calls）与是否收到 [DONE]。
            // 两者共同决定「这是正常完成还是被截断」——决定上报 completed 还是 incomplete。
            var finish: String? = null
            var sawDone = false
            val reader = BufferedReader(InputStreamReader(bodyStreamOf(resp)))
            try {
                // 一行多 JSON（issue #197）：整行解析失败时按顶层边界拆开、用队列逐条回放。
                // 这样后续处理代码一行都不用改（break/continue 的语义与原实现完全一致）。
                val pendingParts = ArrayList<String>()
                while (true) {
                    val payload: String
                    if (pendingParts.isNotEmpty()) {
                        payload = pendingParts.removeAt(0)
                    } else {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        payload = line.substring(5).trim()
                    }
                    if (payload == "[DONE]") { sawDone = true; break }
                    val direct = runCatching { AppJson.parseToJsonElement(payload).jsonObject }.getOrNull()
                    if (direct == null) {
                        val parts = SseSplit.scan(payload)
                        if (parts.size > 1) pendingParts.addAll(parts)
                        continue
                    }
                    val el = direct
                    // 内嵌失败帧（顶层 code/msg、无 choices）：先归一成标准 error 帧再判。
                    val embedded = embeddedErrorPayload(el)
                    if (embedded != null) { errFrame = embedded; break }
                    if (el.containsKey("error")) { errFrame = payload; break }
                    usage = usage.merge(el)
                    val ch = (el["choices"] as? JsonArray)?.firstOrNull()?.objOrNull() ?: continue
                    // finish_reason 常出现在「没有 delta 的收尾帧」里，必须在取 delta 之前读。
                    ch["finish_reason"]?.primText()?.takeIf { it.isNotBlank() && it != "null" }?.let {
                        finish = it
                        sawFinish = true
                    }
                    val d = ch["delta"]?.objOrNull() ?: continue

                    // ---- 推理轨迹 ----
                    d["reasoning_content"]?.primText()?.takeIf { it.isNotEmpty() }?.let { piece ->
                        if (reasoningItemId.isEmpty()) {
                            reasoningItemId = newId("rs_")
                            outIndex["reasoning"] = (outIndex.size)
                            ev("response.output_item.added", buildJsonObject {
                                put("type", JsonPrimitive("response.output_item.added"))
                                put("output_index", JsonPrimitive(outIndex["reasoning"] ?: 0))
                                put("item", buildJsonObject {
                                    put("type", JsonPrimitive("reasoning"))
                                    put("id", JsonPrimitive(reasoningItemId))
                                    put("summary", buildJsonArray { })
                                })
                            })
                            ev("response.reasoning_summary_part.added", buildJsonObject {
                                put("type", JsonPrimitive("response.reasoning_summary_part.added"))
                                put("item_id", JsonPrimitive(reasoningItemId))
                                put("output_index", JsonPrimitive(outIndex["reasoning"] ?: 0))
                                put("summary_index", JsonPrimitive(0))
                                put("part", buildJsonObject { put("type", JsonPrimitive("summary_text")); put("text", JsonPrimitive("")) })
                            })
                        }
                        reasoning.append(piece)
                        ev("response.reasoning_summary_text.delta", buildJsonObject {
                            put("type", JsonPrimitive("response.reasoning_summary_text.delta"))
                            put("item_id", JsonPrimitive(reasoningItemId))
                            put("output_index", JsonPrimitive(outIndex["reasoning"] ?: 0))
                            put("summary_index", JsonPrimitive(0))
                            put("delta", JsonPrimitive(piece))
                        })
                    }

                    // ---- 正文（过 DSML 修复器：命中原生工具标记则还原成 function_call）----
                    d["content"]?.primText()?.takeIf { it.isNotEmpty() }?.let { piece ->
                        val fed = repair.feed(piece)
                        if (fed.second.isNotEmpty()) markupCalls.addAll(fed.second)
                        emitText(fed.first)
                    }

                    // ---- 工具调用（关键：原实现完全没处理 delta.tool_calls）----
                    (d["tool_calls"] as? JsonArray)?.forEach { t ->
                        val o = runCatching { t.jsonObject }.getOrNull() ?: return@forEach
                        val idx = o["index"]?.primText()?.toIntOrNull() ?: 0
                        val acc = toolCalls.getOrPut(idx) { ToolAcc() }
                        o["id"]?.primText()?.takeIf { it.isNotBlank() }?.let { acc.id = it }
                        val fn = o["function"] as? JsonObject
                        val name = fn?.get("name")?.primText()
                        if (!name.isNullOrBlank() && acc.name.isEmpty()) acc.name = name
                        if (!toolItemIds.containsKey(idx)) {
                            toolItemIds[idx] = newId("fc_")
                            "fc:$idx".let { outIndex[it] = outIndex.size }
                            ev("response.output_item.added", buildJsonObject {
                                put("type", JsonPrimitive("response.output_item.added"))
                                put("output_index", JsonPrimitive(outIndex["fc:$idx"] ?: 0))
                                put("item", buildJsonObject {
                                    put("type", JsonPrimitive("function_call"))
                                    put("id", JsonPrimitive(toolItemIds[idx] ?: ""))
                                    put("call_id", JsonPrimitive(acc.id.ifBlank { newId("call_") }))
                                    put("name", JsonPrimitive(acc.name))
                                    put("arguments", JsonPrimitive(""))
                                    put("status", JsonPrimitive("in_progress"))
                                })
                            })
                        }
                        val piece = fn?.get("arguments")?.primText()
                        if (!piece.isNullOrEmpty()) {
                            acc.args.append(piece)
                            ev("response.function_call_arguments.delta", buildJsonObject {
                                put("type", JsonPrimitive("response.function_call_arguments.delta"))
                                put("item_id", JsonPrimitive(toolItemIds[idx] ?: ""))
                                put("output_index", JsonPrimitive(outIndex["fc:$idx"] ?: 0))
                                put("delta", JsonPrimitive(piece))
                            })
                        }
                    }
                }
            } finally { runCatching { reader.close() } }

            if (errFrame != null) {
                val ef = errFrame
                val kind = Classify.frame(ef)
                noteError(uid, kind, 200, model, ef)
                LogBus.log("| # $realm/$model responses 上游 error 帧 kind=$kind payload=${ef.safeTake(200).replace('\n', ' ')}")
                ev("response.failed", buildJsonObject {
                    put("type", JsonPrimitive("response.failed"))
                    put(
                        "response",
                        envelope(id, clientModel, createdAt, "failed", buildJsonArray { }, 0, 0, 0, effort, ef.safeTake(400), 0, 0, echo),
                    )
                })
                res.endStream()
                // 与 chat 流式路径同口径：字节已经写回客户端（上面的 response.failed
                // 与 endStream），必须标 sent=true。否则 runPipeline 判成「首帧前失败」
                // 而换号重试 —— 但 Res.sent 已为 true，重试的 chunk 全被丢弃，客户端
                // 只看到一个 failed，网关却白打 2 次上游（真实计费）并记 3 次错误。
                return Hop(ok = false, sent = true, errKind = kind, errBody = ef, answered = true)
            }

            // DSML：吐出暂扣的尾部正文，并把还原出的调用并入 toolCalls，让它们与结构化
            // 调用走完全相同的收尾事件（added → arguments.done → item.done）。
            emitText(repair.flush())
            if (markupCalls.isNotEmpty()) {
                var idx = (toolCalls.keys.maxOrNull() ?: -1) + 1
                for (c in markupCalls) {
                    // 同上：本作用域有 `val id`（response id），必须用显式成员赋值。
                    val acc = ToolAcc()
                    acc.id = "call_" + System.nanoTime() + "_" + idx
                    acc.name = c.name
                    acc.args.append(c.arguments)
                    toolCalls[idx] = acc
                    toolItemIds[idx] = newId("fc_")
                    outIndex["fc:$idx"] = outIndex.size
                    ev("response.output_item.added", buildJsonObject {
                        put("type", JsonPrimitive("response.output_item.added"))
                        put("output_index", JsonPrimitive(outIndex["fc:$idx"] ?: 0))
                        put("item", buildJsonObject {
                            put("type", JsonPrimitive("function_call"))
                            put("id", JsonPrimitive(toolItemIds[idx] ?: ""))
                            put("call_id", JsonPrimitive(acc.id))
                            put("name", JsonPrimitive(acc.name))
                            put("arguments", JsonPrimitive(""))
                            put("status", JsonPrimitive("in_progress"))
                        })
                    })
                    idx++
                }
                LogBus.log("| # $realm/$model responses DSML 还原 ${markupCalls.size} 个调用：${markupCalls.joinToString { it.name }}")
            }

            // 收尾事件（顺序与 output 数组一致）
            val reaText = reasoning.toString()
            if (reasoningItemId.isNotEmpty()) {
                val oi = outIndex["reasoning"] ?: 0
                ev("response.reasoning_summary_text.done", buildJsonObject {
                    put("type", JsonPrimitive("response.reasoning_summary_text.done"))
                    put("item_id", JsonPrimitive(reasoningItemId)); put("output_index", JsonPrimitive(oi))
                    put("summary_index", JsonPrimitive(0)); put("text", JsonPrimitive(reaText))
                })
                ev("response.reasoning_summary_part.done", buildJsonObject {
                    put("type", JsonPrimitive("response.reasoning_summary_part.done"))
                    put("item_id", JsonPrimitive(reasoningItemId)); put("output_index", JsonPrimitive(oi))
                    put("summary_index", JsonPrimitive(0))
                    put("part", buildJsonObject { put("type", JsonPrimitive("summary_text")); put("text", JsonPrimitive(reaText)) })
                })
                ev("response.output_item.done", buildJsonObject {
                    put("type", JsonPrimitive("response.output_item.done"))
                    put("output_index", JsonPrimitive(oi))
                    put("item", reasoningItem(reaText, reasoningItemId))
                })
            }
            val text = content.toString()
            if (messageItemId.isNotEmpty()) {
                val oi = outIndex["message"] ?: 0
                ev("response.output_text.done", buildJsonObject {
                    put("type", JsonPrimitive("response.output_text.done"))
                    put("item_id", JsonPrimitive(messageItemId)); put("output_index", JsonPrimitive(oi))
                    put("content_index", JsonPrimitive(0)); put("text", JsonPrimitive(text))
                })
                ev("response.content_part.done", buildJsonObject {
                    put("type", JsonPrimitive("response.content_part.done"))
                    put("item_id", JsonPrimitive(messageItemId)); put("output_index", JsonPrimitive(oi))
                    put("content_index", JsonPrimitive(0))
                    put("part", buildJsonObject {
                        put("type", JsonPrimitive("output_text")); put("text", JsonPrimitive(text))
                        put("annotations", buildJsonArray { })
                    })
                })
                ev("response.output_item.done", buildJsonObject {
                    put("type", JsonPrimitive("response.output_item.done"))
                    put("output_index", JsonPrimitive(oi))
                    put("item", messageItem(text, messageItemId))
                })
            }
            toolCalls.toSortedMap().forEach { (idx, acc) ->
                val oi = outIndex["fc:$idx"] ?: 0
                val args = acc.args.toString().ifBlank { "{}" }
                ev("response.function_call_arguments.done", buildJsonObject {
                    put("type", JsonPrimitive("response.function_call_arguments.done"))
                    put("item_id", JsonPrimitive(toolItemIds[idx] ?: "")); put("output_index", JsonPrimitive(oi))
                    put("arguments", JsonPrimitive(args))
                })
                ev("response.output_item.done", buildJsonObject {
                    put("type", JsonPrimitive("response.output_item.done"))
                    put("output_index", JsonPrimitive(oi))
                    put("item", functionCallItem(acc.toJson(), toolItemIds[idx] ?: newId("fc_")))
                })
            }

            val ct = if (usage.completion > 0) usage.completion else text.length.toLong()
            val tt = if (usage.total > 0) usage.total else usage.prompt + ct
            // 截断判定：finish_reason==length（撞 max_tokens）或流异常收尾（既没有 [DONE]
            // 也没给出 finish_reason）。此时**必须**用 `response.incomplete` 收尾、status 置
            // incomplete 且带 incomplete_details.reason —— 官方语义是「生成未完成、可继续」，
            // agent 客户端据此自动续传。
            //
            // 这正是本端与 /v1/chat/completions 的行为差异所在：chat 客户端能直接看到
            // finish_reason=length 的截断信号，而过去这里一律谎报 status=completed +
            // incomplete_details=null，于是 agent 判定「任务已结束」而停下、不自动续传。
            val truncated = finish == "length" || (finish == null && !sawDone)
            if (truncated) {
                ev("response.incomplete", buildJsonObject {
                    put("type", JsonPrimitive("response.incomplete"))
                    put("response", envelope(
                        id, clientModel, createdAt, "incomplete",
                        outputItems(text, reaText, toolCalls.toSortedMap().values),
                        usage.prompt, ct, tt, effort, null, usage.cached, usage.reasoning, echo,
                        incompleteReason = "max_output_tokens",
                    ))
                })
            } else {
                ev("response.completed", buildJsonObject {
                    put("type", JsonPrimitive("response.completed"))
                    put("response", envelope(
                        id, clientModel, createdAt, "completed",
                        outputItems(text, reaText, toolCalls.toSortedMap().values),
                        usage.prompt, ct, tt, effort, null, usage.cached, usage.reasoning, echo,
                    ))
                })
            }
            res.endStream()
            val dur = System.currentTimeMillis() - start
            Gateway.pool.onSuccess(uid, ct, dur, 0.0, model, usage.prompt, usage.cached)
            LogBus.log(
                "| # $realm/$model responses stream ${dur}ms tokens=$ct cached=${usage.cached} " +
                    "reasoning=${usage.reasoning} tools=${toolCalls.size} effort=${effort.ifBlank { "-" }}" +
                    (if (truncated) " [截断→incomplete]" else "") + " id=$reqId",
            )
            return Hop(ok = true, usage.prompt, ct, tt)
        }

        /** 顶层可直通的标量/对象字段（Responses 与 chat 同名同义）。 */
        private val PASSTHROUGH = listOf(
            "temperature", "top_p", "stream", "stop", "seed",
            "frequency_penalty", "presence_penalty", "logit_bias", "user", "metadata",
        )
    }
}
