package com.wb.api.server

import com.wb.api.Gateway
import com.wb.api.core.AppJson
import com.wb.api.core.objOrNull
import com.wb.api.core.primText
import com.wb.api.core.primTextOrNull
import com.wb.api.core.safeTake
import com.wb.api.upstream.Classify
import com.wb.api.upstream.ConvIds
import com.wb.api.upstream.CredentialService
import com.wb.api.upstream.ErrKind
import com.wb.api.upstream.RateLimit
import com.wb.api.upstream.Rewrite
import com.wb.api.upstream.SseSplit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 单个模型的「最小可用性检测」：发一次最小的流式对话，量**首 token 延迟**，或把上游的
 * 拒绝原因翻成人话。
 *
 * 为什么需要它：模型列表只反映「上游目录里有这一条」，不反映「此刻这个号还能不能跑它」——
 * 常见失败是模型已下架（11102）、账号类型无权限（11158）、模型限流（6004/14003）、
 * 积分耗尽、凭证失效。用户只能靠真发一次对话去试，失败后还得自己从 500 里猜原因。
 *
 * 设计约束（都很重要）：
 *  - **不产生副作用**：不写池冷却/熔断/降权，不记 usage，不改余额。检测用的是合成请求，
 *    它的失败（例如 max_tokens 太小触发 11133）不能算到账号头上 —— 那是「测试把号罚了」。
 *  - **必须有硬超时**：走 `UpstreamClient.chat(timeoutMs=)` 的 per-call `callTimeout`，
 *    否则上游一直不吐首 token 时，检测会占着一个 OkHttp 线程直到 120s 读超时。
 *  - **首 token 口径**：content / reasoning_content / tool_calls 任一到货即算「首 token」。
 *    思考类模型的第一个 token 通常是思考片段，用户感知的等待就是它。
 *  - **只挑一个号**：与真实请求同样的选号（含模型级冷却过滤），但只试一次，不做轮转 ——
 *    检测的意义是「这个模型现在能不能用」，不是「全池能不能用」。
 */
object ModelProbe {

    /** 单次检测的硬上限（毫秒）。25s 覆盖慢模型的首 token，又不至于让用户干等。 */
    const val TIMEOUT_MS = 25_000L

    /** 输出上限：只为首 token 付最小代价（思考档位会把预算抬到各自下限，首 token 后立即断开）。 */
    private const val PROBE_MAX_TOKENS = 32L

    /** 首条必须是 system —— 上游渠道校验的硬要求（首条 user 会被 400 11-128 拒掉）。 */
    private const val PROBE_SYSTEM = "You are a health probe. Reply with a short word."

    /** 检测结果。[detail] 直接给用户看（成功是明细，失败是原因）。 */
    data class Result(
        val ok: Boolean,
        val ttfbMs: Long = 0,
        val totalMs: Long = 0,
        val detail: String = "",
        val account: String = "",
        /** 终局失败（换账号也不会变）：模型不存在 / 请求级错误。 */
        val fatal: Boolean = false,
    )

    /** 换账号也无意义的请求级错误（继续试别的号只会得到同一句）。 */
    private val FATAL_KINDS = setOf(
        ErrKind.MODEL_MISSING, ErrKind.BAD_PARAMS, ErrKind.CONTENT_BLOCKED,
        ErrKind.PROMPT_TOO_LONG, ErrKind.IMAGE_INVALID, ErrKind.CHANNEL_BLOCK,
    )

    suspend fun probe(realm: String, model: String): Result = withContext(Dispatchers.IO) {
        val bare = model.removePrefix("cn:").removePrefix("global:").trim()
        if (bare.isBlank()) return@withContext Result(false, detail = "模型 id 为空")
        // 多号尝试（最多 3 个）：单个号可能对该模型无权限(11158) / 限流 / 冷却，只试一个号
        // 会把「这个号现在不行」误报成「模型不可用」。11102（模型不存在）等请求级错误是终局。
        val tried = HashSet<String>()
        var last: Result? = null
        var attempts = 0
        while (attempts < 3) {
            val picked = Gateway.pool.pick(realm, bare, tried) ?: break
            tried += picked.uid
            attempts++
            val r = probeOnce(realm, bare, picked)
            if (r.ok || r.fatal) return@withContext r
            last = r
        }
        last ?: run {
            val waf = Gateway.pool.wafActive(realm)
            val blocked = Gateway.pool.modelBlocked(bare, realm)
            val detail = when {
                waf -> "上游 WAF 封锁本机出口（约 60 秒后恢复）"
                blocked.blocked -> "该模型当前所有账号都在冷却/限流（${blocked.count} 个）"
                else -> "没有可用账号：该模型可能所有账号都在冷却，或账号已禁用/凭证失效"
            }
            Result(false, detail = detail)
        }
    }

    private suspend fun probeOnce(realm: String, bare: String, picked: com.wb.api.model.AuthEntry): Result =
        withContext(Dispatchers.IO) {
        // 临期先续（与真实请求同口径）；续不动就用手上的凭证直接试，让上游给出判词。
        val auth = CredentialService.renew(picked, 120) ?: picked
        val account = auth.nickname.ifBlank { auth.uid.take(8) }

        val prepared = runCatching {
            Rewrite.prepare(
                buildJsonObject {
                    put("model", bare)
                    put("stream", true)
                    put("max_tokens", PROBE_MAX_TOKENS)
                    put("messages", buildJsonArray {
                        add(buildJsonObject { put("role", "system"); put("content", PROBE_SYSTEM) })
                        add(buildJsonObject { put("role", "user"); put("content", "ping") })
                    })
                },
                sanitize = false,
                bareModel = bare,
                efforts = ModelService.supportedEfforts(realm, bare),
                defaultEfforts = ModelService.defaultEfforts(realm, bare),
                maxOutput = 0L,
            )
        }.getOrElse { return@withContext Result(false, detail = "构造检测请求失败：${it.message}") }

        val conv = ConvIds(sessionKey = "probe-${auth.uid}", turnId = com.wb.api.core.Ids.randomHex(32))
        // 必须和真实请求一样过 finalize（补 prompt_cache_key + body 会话字段）：少了它们探针
        // 与真实请求是两种形态，抗风控口径不一致，可能出现「检测失败但真实能用」的假阴性。
        val bodyText = Rewrite.finalize(prepared, auth.uid, conv.sessionKey, conv.turnId)
        val t0 = System.nanoTime()
        Gateway.pool.acquire(auth.uid)
        try {
            val resp = Gateway.upstream.chat(auth, bodyText, null, conv, timeoutMs = TIMEOUT_MS)
            resp.use { r ->
                if (!r.isSuccessful) {
                    val text = runCatching { r.body?.string().orEmpty() }.getOrDefault("")
                    val kind = Classify.of(r.code, text)
                    val ms = elapsed(t0)
                    return@withContext Result(
                        false, 0, ms,
                        describe(kind, r.code, text) + "（账号 $account）",
                        account,
                        fatal = kind in FATAL_KINDS,
                    )
                }
                val stream = r.body?.byteStream()
                    ?: return@withContext Result(false, detail = "上游返回了空响应（账号 $account）", account = account)
                val reader = BufferedReader(InputStreamReader(stream))
                // 非 SSE 的 200（漂亮打印 JSON / 上游直接回错误信封）：把非 data: 行攒起来，
                // 流结束仍没见到任何 data: 时按普通 JSON 分类 —— 否则「模型已下架」会被
                // 误报成「流为空」，检测就白做了。
                val rawBody = StringBuilder()
                var sawData = false
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) {
                            if (rawBody.length < 8192) rawBody.append(line).append('\n')
                            continue
                        }
                        sawData = true
                        val payload = line.substring(5).trim()
                        if (payload == "[DONE]") break
                        for ((raw, el) in SseSplit.splitFrames(payload)) {
                            // 错误帧（HTTP 200 + 内嵌失败）：上游把 11140/6004 等塞在流里。
                            if (el["error"]?.objOrNull() != null) {
                                // 交给统一的帧分类器：它会把 error.code 拼回最小信封再分类
                                // （11-128/11128 与 11140 共用 "request illegal" 文案，只看 message 会误判）。
                                val kind = Classify.frame(raw)
                                return@withContext Result(
                                    false, 0, elapsed(t0),
                                    describe(kind, 0, raw) + "（账号 $account）",
                                    account,
                                    fatal = kind in FATAL_KINDS,
                                )
                            }
                            val finish = firstToken(el)
                            if (finish) {
                                val ms = elapsed(t0)
                                return@withContext Result(
                                    true, ms, ms,
                                    "首 token ${ms}ms · 账号 $account",
                                    account,
                                )
                            }
                            // 无 choices 的帧：终端用量帧不带 code，带 code 的是内嵌失败。
                            if ((el["choices"] as? JsonArray).isNullOrEmpty()) {
                                val code = el["code"]?.primTextOrNull()
                                if (!code.isNullOrBlank() && code != "0") {
                                    // 6004 是 HTTP 200 + 帧内 code 的**模型级**限流，Classify.of 不认它
                                    // （只有 Classify.frame 判）——不在这里补，就会把「换个模型就好」
                                    // 报成「上游 HTTP 400」。
                                    val kind = if (RateLimit.isModelRateLimit(raw)) ErrKind.SOFT_RATE
                                    else Classify.of(400, raw)
                                    return@withContext Result(
                                        false, 0, elapsed(t0),
                                        describe(kind, 0, raw) + "（账号 $account）",
                                        account,
                                        fatal = kind in FATAL_KINDS,
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    runCatching { reader.close() }
                }
                if (!sawData && rawBody.isNotBlank()) {
                    val text = rawBody.toString()
                    val kind = Classify.of(200, text)
                    return@withContext Result(
                        false, 0, elapsed(t0),
                        describe(kind, 200, text) + "（账号 $account）",
                        account,
                        fatal = kind in FATAL_KINDS,
                    )
                }
                Result(false, 0, elapsed(t0), "上游没有返回任何内容（流为空）（账号 $account）", account)
            }
        } catch (e: java.io.InterruptedIOException) {
            // callTimeout / readTimeout 都落在这里：对用户统一说「超时」，不要暴露线程细节。
            Result(false, 0, elapsed(t0), "超时：${TIMEOUT_MS / 1000}s 内没有返回首 token（账号 $account）", account)
        } catch (e: Throwable) {
            Result(false, 0, elapsed(t0), "网络异常：${e.message ?: e.javaClass.simpleName}（账号 $account）", account)
        } finally {
            Gateway.pool.release(auth.uid)
        }
    }

    private fun elapsed(t0: Long): Long = (System.nanoTime() - t0) / 1_000_000

    /** 该帧是否带来第一个 token（正文 / 思考 / 工具调用任一）。 */
    private fun firstToken(el: JsonObject): Boolean {
        val ch = (el["choices"] as? JsonArray)?.firstOrNull()?.objOrNull() ?: return false
        val d = ch["delta"]?.objOrNull() ?: return false
        if (d["content"]?.primText()?.isNotEmpty() == true) return true
        if (d["reasoning_content"]?.primText()?.isNotEmpty() == true) return true
        return (d["tool_calls"] as? JsonArray)?.isNotEmpty() == true
    }

    /** 把上游错误翻成一句可执行的话（与 ChatHandler 的错误码语义同源，但更面向用户）。 */
    private fun describe(kind: ErrKind, status: Int, body: String): String {
        val head = when (kind) {
            ErrKind.MODEL_MISSING -> "模型不存在或已下架（11102）"
            ErrKind.MODEL_BLOCKED -> "该账号类型没有此模型的权限（11158）"
            ErrKind.MODEL_BUSY -> "模型繁忙，稍后重试（14003）"
            ErrKind.UPSTREAM_BUSY -> "上游排队/队列已满，稍后重试"
            ErrKind.SOFT_RATE ->
                if (RateLimit.isModelRateLimit(body)) "该模型此刻限流（6004），可换模型或稍后重试"
                else "账号被限流（429）"
            ErrKind.HARD_CREDIT -> "账号积分不足"
            ErrKind.SESSION_DEAD -> "凭证已失效，需重新登录"
            ErrKind.CHANNEL_BLOCK -> "请求被上游渠道校验拦截"
            ErrKind.CONTENT_BLOCKED -> "内容被上游拦截"
            ErrKind.PROMPT_TOO_LONG -> "上下文超限"
            ErrKind.SERVER -> "上游服务异常"
            ErrKind.NOT_FOUND -> "上游接口 404（可能是域名/路径问题）"
            ErrKind.WAF_BLOCK -> "上游 WAF 拦截"
            else -> if (status > 0) "上游 HTTP $status" else "上游拒绝了这次检测"
        }
        val msg = upstreamMsg(body)
        return if (msg.isBlank() || msg == head) head else "$head：$msg"
    }

    /** 从上游错误体里取可读的 msg（顶层 msg/message 或 error.message）。 */
    private fun upstreamMsg(body: String): String {
        if (body.isBlank()) return ""
        val o = runCatching { AppJson.parseToJsonElement(body).objOrNull() }.getOrNull()
            ?: return body.safeTake(120).replace('\n', ' ')
        val msg = (o["msg"] ?: o["message"])?.primTextOrNull()
            ?: o["error"]?.objOrNull()?.let { (it["message"] ?: it["msg"])?.primTextOrNull() }
        return (msg ?: o["displayTips"]?.primTextOrNull()).orEmpty().safeTake(160).replace('\n', ' ')
    }
}
