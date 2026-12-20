package com.wb.api.upstream

import com.wb.api.core.LogBus
import com.wb.api.core.primText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * 出站请求体改写管线。
 *
 * 逐字对齐 Go：
 *  - internal/server/handler.go  → outbound `model` 重写为裸名（realm 前缀是网关内路由协议，上游不认）
 *  - internal/upstream/payload.go → stream / max_completion_tokens / stream_options / tool_choice /
 *    tool patterns / roles / image_url
 *  - internal/upstream/tool_pairing.go → 孤儿 tool_call↔tool 配对清理 + 结果块重排
 *  - internal/upstream/thinking.go → DeepSeek thinking 注入 / effort 降级 / reasoning_content 回填
 *  - internal/upstream/client.go → ensureConsoleSystem(global) / prompt_cache_key
 *
 * 内部统一用「可变的 Map/List + 原生标量」表示 JSON（对齐 Go 的 map[string]any 语义），
 * 进出各做一次转换。
 */
object Rewrite {

    private const val DEFAULT_DEEPSEEK_EFFORT = "high"

    /**
     * 渠道校验兜底 system 的正文（同新上游 `prompt.Degraded`）。
     *
     * 刻意极简中性：只承担「让 messages[0] 是 system」这一个结构职责，不注入任何
     * 人格 / 工具约定 / 项目规范 —— 那些属于客户端。改写用户语义会改变模型行为，
     * 而这个兜底的存在理由与内容无关。
     */
    private const val DEGRADED_SYSTEM =
        "You are a helpful assistant. Respond in the user's language, follow the user's instructions, and be direct and concise."

    private val effortRank = mapOf(
        "off" to 0, "minimal" to 1, "low" to 2, "medium" to 3, "high" to 4, "xhigh" to 5, "max" to 6,
    )

    /** 顶层指纹字段（sanitize 开关打开时剔除）。 */
    private val fingerprintKeys = setOf(
        "user", "metadata", "store", "safety_identifier", "system_fingerprint",
        "x_device_token", "device_id",
    )

    /**
     * 完整管线。`bareModel` 必须是剥离 realm 前缀后的裸模型名。
     * `efforts`/`defaultEfforts` 来自 /v3/config 缓存（空表示未知 → 不做档位降级，同 Go）。
     */
    fun prepare(
        input: JsonObject,
        sanitize: Boolean,
        bareModel: String,
        efforts: Map<String, List<String>> = emptyMap(),
        defaultEfforts: Map<String, String> = emptyMap(),
        maxOutput: Long = 0L,
    ): JsonObject {
        val obj = input.toPlainObject()

        // 1) outbound model 重写为裸名 —— 上游只认裸模型名（否则 400 code=11102）。
        obj["model"] = bareModel
        // 2) 强制 stream:true（上游拒绝非流式）。
        obj["stream"] = true
        // 3) max_completion_tokens → max_tokens。
        translateMaxCompletionTokens(obj)
        // 3.0) max_output_tokens 是 Responses 风格的别名（直连 chat 端点的客户端会带）：
        // 同样翻译成 max_tokens 并删掉别名键。否则第 3.1 步会把它当「没给额度」再补一个
        // 目录值，body 里同时出现两个互相矛盾的额度。
        if (!obj.containsKey("max_tokens")) {
            val alt = obj["max_output_tokens"]
            if (alt is Number || (alt is String && alt.trim().toLongOrNull() != null)) obj["max_tokens"] = alt
        }
        obj.remove("max_output_tokens")
        // 3.1) 客户端没给输出上限时，用模型元数据兜底：
        //      不是所有客户端都会带上限，缺省时上游行为不稳定（可能被截断或被拒），
        //      显式补一个「该模型声明的最大输出」更可预期。仅在客户端未指定时补，不覆盖用户值。
        // 只需判 max_tokens：`max_completion_tokens` 在上一步已被翻译或原样搬进 max_tokens
        // （原判定 `!containsKey("max_completion_tokens")` 恒为真，是句废话）。
        if (maxOutput > 0 && !obj.containsKey("max_tokens")) {
            obj["max_tokens"] = maxOutput
        }
        // 4) stream_options 缺省补 include_usage。
        if (!obj.containsKey("stream_options")) {
            obj["stream_options"] = mutableMapOf<String, Any?>("include_usage" to true)
        }
        normalizeToolChoice(obj)
        normalizeToolPatterns(obj)
        normalizeRoles(obj)
        normalizeImageURL(obj)
        // 新上游 payload.go：`stop` 传字符串时上游要求数组形态；content parts 里的
        // 思考片段（reasoning_text / reasoning）上游不认，留着会 400。
        normalizeStop(obj)
        dropReasoningContentParts(obj)

        // 5) 工具配对：先重排再清理（不完整配对会让上游对之后每条消息都返 400）。
        @Suppress("UNCHECKED_CAST")
        val msgs0 = obj["messages"] as? MutableList<Any?>
        if (msgs0 != null) {
            val merged = mergeAdjacentToolCalls(msgs0)
            val repacked = repackToolResultBlocks(merged)
            val cleaned = cleanupOrphanToolCalls(repacked)
            obj["messages"] = cleaned
        }

        // 6) DeepSeek 思维链：注入 enabled + 默认档 → 档位降级 → reasoning_content 回填。
        val modelName = obj["model"] as? String ?: ""
        // off 必须在 normalize 之前记录：normalize 对 off/none 会删键，之后就看不出
        // 「客户端明确要关思考」了。
        val effortOff = effortValueOff(obj)
        // thinkingActive = 本次请求是否**真的会思考**（injectThinking 的返回值）。
        // 预算下限只对「确实要思考」的请求生效：没声明思考、且处于 starved 区间时
        // injectThinking 不注入，此时抬额度等于把「客户端要短回答」放大。
        val thinkingActive = injectThinking(obj, defaultEfforts[modelName] ?: "")
        normalizeReasoningEffort(obj, efforts)
        // 6.1) 输出预算下限：档位确定之后再抬（依赖最终 reasoning_effort）。
        applyOutputFloor(obj, maxOutput, defaultEfforts[modelName] ?: "", thinkingActive, effortOff)
        backfillReasoningContent(obj)
        // 6.2) Kimi / GLM 等按 `reasoning` 字段读历史思考，而 OpenAI 系客户端只发
        //      `reasoning_content`：只镜像、不新建、不覆盖已有值（上游 reasoning_mirror.go）。
        mirrorReasoning(obj, modelName)

        // 7) 指纹脱敏（开关）。
        if (sanitize) {
            for (k in fingerprintKeys) obj.remove(k)
        }

        // 8) 出站补位空 text 段（上游 empty_text_part.go）：上游对 `text` 为 ""/null/缺失的
        //    text 段直接判 400 code=11151（a message has empty content）。补一个空格即可，
        //    且**只补值不删段** —— 删段会改变段序与下标，反而让多图消息错位。
        fillEmptyTextParts(obj)

        return obj.toJsonObject()
    }

    /**
     * 保证 `messages[0]` 是 `role=system` —— 上游**渠道校验的硬要求**。
     *
     * 2026-10-20 真机实测（国际版 5.8.4）三条对照：
     * ```
     * 首条 user       → 400 11-128 "first message is not system prompt"
     * 首条 developer  → 400 11-128 "Illegal API invocation from an unapproved channel"
     * 首条 system     → 200（同一 body 其余部分不变）
     * ```
     * 也就是说这不是内容策略、不是账号问题：**首条角色本身就是渠道校验的一部分**。
     * 大量 SDK / 手搓 curl / 探针都不带 system（本项目的模型自检就是
     * `messages:[{role:user,content:"hi"}]`），于是每一次请求都必然被拦。
     *
     * 语义边界（对齐新上游 `prompt.EnsureSystemFirst`）：
     *  - 首条已是 system → 零改动；
     *  - 首条是 developer → **就地改成 system**（内容逐字保留：上游 role 白名单不含
     *    developer，另插一条 developer 只会多制造一次必然归一）；
     *  - 其余（首条 user/assistant/tool）→ 最前补一条中性 system，其它消息逐字不动。
     *
     * 提示词用中性极简（同新上游 `prompt.Degraded`）：只为了让请求通过渠道校验，
     * 不改变用户指令的语义，也不替客户端做人格设定。
     */
    fun ensureSystemFirst(input: JsonObject): JsonObject {
        val obj = input.toPlainObject()
        @Suppress("UNCHECKED_CAST")
        val msgs = obj["messages"] as? MutableList<Any?> ?: return input
        if (msgs.isEmpty()) return input
        @Suppress("UNCHECKED_CAST")
        val first = msgs[0] as? MutableMap<Any?, Any?> ?: return input
        val role = (first["role"] as? String)?.trim()?.lowercase()
        if (role == "system") return input
        if (role == "developer") {
            first["role"] = "system"
            return obj.toJsonObject()
        }
        val injected = mutableListOf<Any?>(
            mutableMapOf<String, Any?>("role" to "system", "content" to DEGRADED_SYSTEM),
        )
        injected.addAll(msgs)
        obj["messages"] = injected
        return obj.toJsonObject()
    }

    /**
     * 11153「对话必须以 user 消息结尾」抢救（对齐上游 aftertools.go）：
     * 在「尾部 tool 结果与末尾若干 user」之间插入一条空 assistant（`{role:assistant, content:""}`）。
     * 只认「结尾是若干 user、其前紧邻一条 tool」的形态；其它形态返回 null（不改动）。
     */
    fun insertAssistantAfterTools(prepared: JsonObject): JsonObject? {
        val obj = prepared.toPlainObject()
        @Suppress("UNCHECKED_CAST")
        val msgs = obj["messages"] as? MutableList<Any?> ?: return null
        fun roleOf(m: Any?): String = ((m as? Map<*, *>)?.get("role") as? String)?.trim()?.lowercase().orEmpty()
        var i = msgs.size - 1
        while (i >= 0 && roleOf(msgs[i]) == "user") i--
        if (i == msgs.size - 1 || i < 0) return null
        if (roleOf(msgs[i]) != "tool") return null
        val out = ArrayList<Any?>(msgs.size + 1)
        out.addAll(msgs.subList(0, i + 1))
        out.add(mapOf("role" to "assistant", "content" to ""))
        out.addAll(msgs.subList(i + 1, msgs.size))
        obj["messages"] = out
        return obj.toJsonObject()
    }

    /**
     * 最终序列化：`messages[0]` 兜底成 system（渠道校验）+ 确定 `prompt_cache_key`
     * （费用与延迟优化）。
     *
     * 缓存键的两条规则（对齐官方 Prompt Caching 语义）：
     *  1. 客户端**自带** `prompt_cache_key` 时原样沿用——多租户 / 多工作流隔离是客户端的职责，
     *     网关擅自改写会把本应分开的流量并到同一个路由桶里，反而降低命中率；
     *  2. 否则派生一个**跨轮稳定**的键（账号 + 稳定前缀）。键必须跨轮稳定，否则第二轮起
     *     就是一条全新的路由，前缀缓存永远打不中——原实现把整段 system+user 历史都算进键里，
     *     每轮都变，这正是「缓存不生效」的直接原因（同时它也让会话粘性每轮失效）。
     */
    fun finalize(prepared: JsonObject, uid: String, conversationId: String?, turnId: String = ""): String {
        val obj = ensureSystemFirst(prepared).toPlainObject()
        val existing = (obj["prompt_cache_key"] as? String)?.trim().orEmpty()
        if (existing.isEmpty() && uid.isNotBlank()) {
            // 与 X-Conversation-ID 同源、同形态（UUID v4）：该键是上游**前缀缓存槽**的来源，
            // 官方两者本来就对应同一个会话。旧实现是 "wb2a-"+12 hex —— 自带项目缩写、
            // 长度也与官方不同，是可直接判别的指纹（上游 issue #51）。
            obj["prompt_cache_key"] = Up.uuidFor(uid, conversationId, "")
        }
        // body 侧会话轮级字段（上游 conv_fields.go / issue #51）：头里写了
        // X-Conversation-Request-ID，体里一条都没有，本身就是「头体不一致」的形态。
        if (turnId.isNotBlank()) injectConversationFields(obj, turnId)
        return com.wb.api.core.AppJson.encodeToString(JsonElement.serializer(), obj.toJsonObject())
    }

    /**
     * body 侧会话轮级字段（对齐新上游 `conv_fields.go` / issue #51）。
     *
     * 官方桌面端把「这一轮属于哪个 request-id」同时写在**头**和**体**里：
     * ```
     * messages[i] = { role:"user", content:[...], agent:"cli",
     *                 conversationRequestId:"<该轮 X-Conversation-Request-ID>",
     *                 startsNewUserRequest:true }
     * ```
     *
     * 边界（不伪造）：
     *  - 只给**当前轮**（最后一条 user 消息）写；历史消息的轮级 ID 客户端没给，
     *    OpenAI 协议里也没有这个字段，网关无从得知 —— 对不上的 ID 比缺失更容易被
     *    关联分析抓出来，所以不编造；
     *  - 客户端已自带 `conversationRequestId` → 原值优先，不覆盖。
     */
    private fun injectConversationFields(obj: MutableMap<String, Any?>, turnId: String) {
        @Suppress("UNCHECKED_CAST")
        val msgs = obj["messages"] as? MutableList<Any?> ?: return
        for (i in msgs.indices.reversed()) {
            @Suppress("UNCHECKED_CAST")
            val m = msgs[i] as? MutableMap<Any?, Any?> ?: continue
            if (!(m["role"] as? String).equals("user", ignoreCase = true)) continue
            if ((m["conversationRequestId"] as? String)?.isNotBlank() == true) return
            m["conversationRequestId"] = turnId
            m["startsNewUserRequest"] = true
            if ((m["agent"] as? String).isNullOrBlank()) m["agent"] = "cli"
            return
        }
    }

    // ======================= 内部实现 =======================

    private fun JsonObject.toPlainObject(): MutableMap<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        for ((k, v) in this) m[k] = v.toPlain()
        return m
    }

    private fun JsonElement.toPlain(): Any? = when (this) {
        is JsonObject -> LinkedHashMap<String, Any?>().also { m -> for ((k, v) in this) m[k] = v.toPlain() }
        is JsonArray -> ArrayList<Any?>(size).also { l -> for (e in this) l.add(e.toPlain()) }
        is JsonNull -> null
        is JsonPrimitive -> if (isString) content
        else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
    }

    private fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is JsonElement -> this
        is Map<*, *> -> JsonObject(entries.associate { (k, v) -> k.toString() to v.toJsonElement() })
        is List<*> -> JsonArray(map { it.toJsonElement() })
        is Boolean -> JsonPrimitive(this)
        is Int -> JsonPrimitive(this)
        is Long -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Float -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this)
        is String -> JsonPrimitive(this)
        else -> JsonPrimitive(this.toString())
    }

    private fun MutableMap<String, Any?>.toJsonObject(): JsonObject =
        JsonObject(entries.associate { (k, v) -> k to v.toJsonElement() })

    @Suppress("UNCHECKED_CAST")
    private fun asStringMap(v: Any?): MutableMap<String, Any?>? = v as? MutableMap<String, Any?>

    // ---- max_completion_tokens 翻译 ----

    /**
     * `max_completion_tokens` → `max_tokens`。
     *
     * 关键点：**翻译失败也不能丢**。原实现只认 `Number`，于是 `"1000"`（字符串）、`0`、
     * 小数、负数都被 remove 掉且不生成 `max_tokens`，随后 [prepare] 的「客户端没给上限」
     * 兜底会补上**模型声明的最大输出** —— 用户想限制 1000 token，实际拿到数万 token 的
     * 额度：费用与延迟都被放大，而日志里看不出（只记最终值）。
     * 现在：数字（含字符串数字）正常翻译；认不出的原样放进 `max_tokens` 交给上游判
     * （400 也比静默放大额度诚实）。
     */
    private fun translateMaxCompletionTokens(obj: MutableMap<String, Any?>) {
        val hasAlias = obj.containsKey("max_completion_tokens")
        val alias = obj.remove("max_completion_tokens")
        if (!hasAlias) return
        if (obj.containsKey("max_tokens")) return
        val v: Double? = when (alias) {
            is Number -> alias.toDouble()
            is String -> alias.trim().toDoubleOrNull()
            else -> null
        }
        if (v != null && v > 0 && v == Math.floor(v)) {
            obj["max_tokens"] = v.toLong()
        } else if (alias != null && alias.toString().isNotBlank()) {
            obj["max_tokens"] = alias
        }
    }

    // ---- tool_choice 归一 ----

    private fun normalizeToolChoice(obj: MutableMap<String, Any?>) {
        if (!obj.containsKey("tool_choice")) return
        val tc = obj["tool_choice"]
        fun suppress() { obj.remove("tools"); obj.remove("functions") }
        when (tc) {
            is String -> if (tc.trim().equals("none", ignoreCase = true)) {
                obj.remove("tool_choice"); suppress()
            }
            is Map<*, *> -> {
                val typ = (tc["type"] as? String)?.trim()?.lowercase() ?: ""
                when (typ) {
                    "none" -> { obj.remove("tool_choice"); suppress() }
                    "auto", "required" -> obj["tool_choice"] = typ
                    "function" -> {
                        val fn = tc["function"] as? Map<*, *>
                        var name = (fn?.get("name") as? String)?.trim() ?: ""
                        if (name.isEmpty()) name = (tc["name"] as? String)?.trim() ?: ""
                        obj["tool_choice"] = if (name.isNotEmpty()) name else "auto"
                    }
                    else -> obj.remove("tool_choice")
                }
            }
            else -> obj.remove("tool_choice")
        }
    }

    // ---- tools pattern 归一（\_ → _） ----

    private fun normalizeToolPatterns(obj: MutableMap<String, Any?>) {
        val tools = obj["tools"] as? List<*> ?: return
        for (raw in tools) {
            val tool = raw as? MutableMap<*, *> ?: continue
            @Suppress("UNCHECKED_CAST")
            (tool as? MutableMap<String, Any?>)?.let { t ->
                unescapePatternLiteralEscapes(t["function"]?.let { (it as? MutableMap<String, Any?>)?.get("parameters") })
                unescapePatternLiteralEscapes(t["parameters"])
            }
        }
    }

    /**
     * JS 正则里的 `\uXXXX` / `\u{XXXX}` 转义（RE2 只有 `\x{...}`，没有 `\u`）。
     * 对齐上游 `payload.go:re2Pattern`。
     */
    private val reUEscape = Regex("""\\u\{([0-9a-fA-F]{1,6})\}|\\u([0-9a-fA-F]{4})""")

    /**
     * 把 JS 正则里 RE2 不认的 `\u` 转义译成 `\x{...}`，并本地验证能编译（Java Pattern
     * 从 7 起支持 `\x{h...h}`，已实测 `^[^\x{D800}-\x{DFFF}]*$` 可编译）。
     *
     * 不含 `\u` 时原样返回（正常 pattern 零额外开销）；译后仍编不过返回 null，由调用方
     * **丢掉这个 pattern**：丢它只是放宽一条本地正则，留着等于让整包 tools 被上游否掉（11129）。
     */
    /**
     * pattern 里对 NUL 码位的引用（RE2 的 `\x{0}` / `\x00`、JS 的 `\u0000` / `\u{0}`）。
     *
     * 上游 issue #333：这类 pattern 会被上游整包 11133 拒收（删掉 pattern 即 200）。
     * 丢掉一条本地入参正则只是放宽校验，留着则可能让整包 tools 作废 —— 与上面 `\u` 同口径。
     */
    private val nulRef = Regex("""\\x\{0+\}|\\x00|\\u0{4}|\\u\{0+\}""")

    private fun hasNulRef(p: String): Boolean = p.indexOf('\u0000') >= 0 || nulRef.containsMatchIn(p)

    private fun re2Pattern(p: String): String? {
        if (!p.contains("\\u")) return p
        val q = reUEscape.replace(p) { m ->
            val hex = m.groupValues[1].ifBlank { m.groupValues[2] }
            "\\x{$hex}"
        }
        return runCatching { java.util.regex.Pattern.compile(q); q }.getOrNull()
    }

    private fun unescapePatternLiteralEscapes(node: Any?) {
        when (node) {
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val m = node as MutableMap<String, Any?>
                val p = m["pattern"]
                if (p is String) {
                    val fixed = re2Pattern(if (p.contains("\\_")) p.replace("\\_", "_") else p)
                    // 译后仍含 NUL 引用（含译出来的 `\x{0}`）→ 与「编不过」同待遇：丢掉 pattern。
                    if (fixed == null || hasNulRef(fixed)) m.remove("pattern")
                    else if (fixed != p) m["pattern"] = fixed
                }
                val props = m["patternProperties"]
                if (props is MutableMap<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    val pm = props as MutableMap<String, Any?>
                    if (pm.keys.any { it.contains("\\_") }) {
                        val fixed = LinkedHashMap<String, Any?>()
                        for ((k, v) in pm) fixed[k.replace("\\_", "_")] = v
                        m["patternProperties"] = fixed
                    }
                }
                for (v in m.values.toList()) unescapePatternLiteralEscapes(v)
            }
            is List<*> -> for (v in node) unescapePatternLiteralEscapes(v)
            else -> {}
        }
    }

    // ---- role 归一 ----

    private fun normalizeRoles(obj: MutableMap<String, Any?>) {
        val msgs = obj["messages"] as? List<*> ?: return
        for (m in msgs) {
            val msg = m as? MutableMap<*, *> ?: continue
            @Suppress("UNCHECKED_CAST")
            val mm = msg as MutableMap<String, Any?>
            val role = (mm["role"] as? String) ?: continue
            if (role.trim().equals("developer", ignoreCase = true)) mm["role"] = "system"
        }
    }

    // ---- image_url 归一（字符串 → 对象） ----

    private fun normalizeImageURL(obj: MutableMap<String, Any?>) {
        val msgs = obj["messages"] as? List<*> ?: return
        for (rawMsg in msgs) {
            @Suppress("UNCHECKED_CAST")
            val msg = rawMsg as? MutableMap<String, Any?> ?: continue
            val parts = msg["content"] as? List<*> ?: continue
            for (rawPart in parts) {
                @Suppress("UNCHECKED_CAST")
                val part = rawPart as? MutableMap<String, Any?> ?: continue
                if (part["type"] != "image_url") continue
                val url = part["image_url"]
                if (url is String && url.isNotEmpty()) {
                    part["image_url"] = mutableMapOf<String, Any?>("url" to url)
                }
            }
        }
    }

    // ---- 工具配对：结果块重排 ----

    /**
     * `stop` 由字符串归一成数组（同一语义，规避上游只接受数组的校验）。
     * 对齐新上游 `payload.go:normalizeStop`。
     */
    private fun normalizeStop(obj: MutableMap<String, Any?>) {
        val s = obj["stop"] as? String ?: return
        obj["stop"] = listOf(s)
    }

    /**
     * 删除 content 数组里的思考片段（`reasoning_text` / `reasoning`）。
     *
     * 部分客户端把思维链塞进 content parts，上游不认这类 part → 400；整条只剩思考片段、
     * 又没有 tool_calls 的消息一并删除（否则上游会为空 content 报错）。
     * 对齐新上游 `payload.go:dropReasoningContentParts`。
     */
    private fun dropReasoningContentParts(obj: MutableMap<String, Any?>) {
        val msgs = obj["messages"] as? MutableList<Any?> ?: return
        val out = ArrayList<Any?>(msgs.size)
        for (raw in msgs) {
            val msg = raw as? MutableMap<String, Any?>
            val parts = msg?.get("content") as? List<*>
            if (msg == null || parts == null) {
                out.add(raw) // 字符串 content（或字段缺失）不受影响
                continue
            }
            val kept = parts.filterNot { p ->
                val t = ((p as? Map<*, *>)?.get("type") as? String)?.trim()
                t == "reasoning_text" || t == "reasoning"
            }
            if (kept.isEmpty() && !msg.containsKey("tool_calls")) continue
            msg["content"] = kept
            out.add(msg)
        }
        obj["messages"] = out
    }

    /**
     * 合并「相邻两批 tool_calls」：前一条 assistant 带 tool_calls、紧随其后的 assistant 也带
     * tool_calls（中间没有 tool 结果）—— 在 wire 上它们是**同一轮**，拆开会让前一批调用变成
     * 「无结果调用」，上游判 11148。
     *
     * 真实成因（上游 hub #26）：Responses 回放里 call / output 交错出现时，正文消息会把前一批
     * 调用提前 flush 成独立一条，后续调用落进正文那条，出站就是相邻两批。
     *
     * 只合并「字符串或缺省」正文：content 是结构化 parts 时形状未知，宁可漏修也不改形状；
     * 前一条没有 tool_calls 的相邻 assistant 是两轮真实对话，不合并。
     */
    private fun mergeAdjacentToolCalls(messages: MutableList<Any?>): MutableList<Any?> {
        if (messages.size < 2) return messages
        val out = ArrayList<Any?>(messages.size)
        var changed = false
        for (raw in messages) {
            @Suppress("UNCHECKED_CAST")
            val m = raw as? MutableMap<String, Any?>
            if (m == null || m["role"] != "assistant" || out.isEmpty()) {
                out.add(raw); continue
            }
            @Suppress("UNCHECKED_CAST")
            val prev = out[out.size - 1] as? MutableMap<String, Any?>
            val ptc = prev?.get("tool_calls") as? List<*>
            val tc = m["tool_calls"] as? List<*>
            if (prev == null || ptc.isNullOrEmpty()) {
                out.add(raw); continue
            }
            val pContent = prev["content"]
            val cContent = m["content"]
            if ((pContent != null && pContent !is String) || (cContent != null && cContent !is String)) {
                out.add(raw); continue
            }
            val pc = pContent as? String ?: ""
            val cc = cContent as? String ?: ""
            val merged = LinkedHashMap<String, Any?>(prev)
            if (pc.isNotEmpty() || cc.isNotEmpty()) merged["content"] = pc + cc else merged.remove("content")
            merged["tool_calls"] = ArrayList<Any?>(ptc) + (tc ?: emptyList<Any?>())
            val rcs = ArrayList<String>()
            (prev["reasoning_content"] as? String)?.takeIf { it.isNotEmpty() }?.let { rcs += it }
            (m["reasoning_content"] as? String)?.takeIf { it.isNotEmpty() }?.let { rcs += it }
            if (rcs.isNotEmpty()) merged["reasoning_content"] = rcs.joinToString("\n")
            else merged.remove("reasoning_content")
            out[out.size - 1] = merged
            changed = true
        }
        return if (!changed) messages else out
    }

    private fun repackToolResultBlocks(messages: MutableList<Any?>): MutableList<Any?> {
        if (messages.size < 3) return messages
        val out = ArrayList<Any?>(messages.size)
        var changed = false
        var i = 0
        while (i < messages.size) {
            @Suppress("UNCHECKED_CAST")
            val m = messages[i] as? MutableMap<String, Any?>
            val tcs = m?.get("tool_calls") as? List<*>
            if (m == null || m["role"] != "assistant" || tcs == null || tcs.isEmpty()) {
                out.add(messages[i]); i++; continue
            }
            val want = HashSet<String>()
            for (tci in tcs) {
                val id = (tci as? Map<*, *>)?.get("id") as? String
                if (!id.isNullOrEmpty()) want.add(id)
            }
            out.add(messages[i]); i++
            val results = ArrayList<Any?>()
            val between = ArrayList<Any?>()
            var sawNonTool = false
            while (i < messages.size) {
                val mm = messages[i] as? Map<*, *> ?: break
                val role = mm["role"] as? String
                if (role == "tool") {
                    val id = mm["tool_call_id"] as? String
                    if (id == null || !want.contains(id)) {
                        // 孤儿结果（对不上本批任何调用）：暂存待后移，**不能 break** —— 它后面
                        // 可能还有本批的合法结果，break 会让那些结果永久停在原位、中间夹着插入物，
                        // 照样 11148。孤儿本身由 cleanupOrphanToolCalls 整条删掉。
                        between.add(messages[i]); sawNonTool = true; i++
                        continue
                    }
                    results.add(messages[i])
                    if (sawNonTool) changed = true
                    i++
                    continue
                }
                if (results.isEmpty()) break
                if (role == "assistant") {
                    val next = mm["tool_calls"] as? List<*>
                    if (next != null && next.isNotEmpty()) break
                }
                between.add(messages[i]); sawNonTool = true; i++
            }
            out.addAll(results)
            out.addAll(between)
        }
        return if (!changed) messages else out
    }

    // ---- 工具配对：孤儿清理 ----

    private fun cleanupOrphanToolCalls(messages: MutableList<Any?>): MutableList<Any?> {
        if (messages.isEmpty()) return messages
        val callIDs = HashSet<String>()
        val resultIDs = HashSet<String>()
        // 缺功能名的调用要**连同结果成对剔除**（见 toolCallNameMissing）。
        val nameBadIDs = HashSet<String>()
        var hasTraffic = false
        for (m in messages) {
            val msg = m as? Map<*, *> ?: continue
            when (msg["role"]) {
                "tool" -> {
                    val id = msg["tool_call_id"] as? String
                    if (!id.isNullOrEmpty()) { resultIDs.add(id); hasTraffic = true }
                }
                "assistant" -> {
                    val tcs = msg["tool_calls"] as? List<*> ?: continue
                    for (tci in tcs) {
                        val tc = tci as? Map<*, *>
                        val id = tc?.get("id") as? String
                        if (!id.isNullOrEmpty()) {
                            if (toolCallNameMissing(tc)) nameBadIDs.add(id)
                            callIDs.add(id); hasTraffic = true
                        }
                    }
                }
            }
        }
        if (!hasTraffic) return messages
        val keepCalls = callIDs.filter { resultIDs.contains(it) && !nameBadIDs.contains(it) }.toHashSet()
        var changed = false
        // 1) assistant.tool_calls 按 keepCalls 对称裁剪
        for (m in messages) {
            @Suppress("UNCHECKED_CAST")
            val msg = m as? MutableMap<String, Any?> ?: continue
            if (msg["role"] != "assistant") continue
            val tcs = msg["tool_calls"] as? List<*> ?: continue
            if (tcs.isEmpty()) continue
            val kept = tcs.filter { tc -> ((tc as? Map<*, *>)?.get("id") as? String)?.let { keepCalls.contains(it) } == true }
            if (kept.size == tcs.size) continue
            changed = true
            if (kept.isEmpty()) msg.remove("tool_calls") else msg["tool_calls"] = kept
        }
        // 2) role:tool 结果：孤儿整条删除；同一 call_id 的**重复结果只留第一条**
        //    （上游一个调用只认一条结果，多出来的判 11148 —— 上游 tool_pairing 三修之一）。
        val keptMsgs = ArrayList<Any?>(messages.size)
        val seenResult = HashSet<String>()
        for (m in messages) {
            val msg = m as? Map<*, *>
            if (msg != null && msg["role"] == "tool") {
                val id = msg["tool_call_id"] as? String
                if (id == null || !keepCalls.contains(id) || !seenResult.add(id)) { changed = true; continue }
            }
            keptMsgs.add(m)
        }
        return if (!changed) messages else keptMsgs
    }

    /**
     * tool_calls 单项是否缺少可用功能名（function 缺失 / name 缺失 / name 空白）。
     *
     * 这类条目上游直接判 **11133**（`tool_calls[i].function.name must be a non-empty string`），
     * **带不带配对结果都拒** —— 是线上「整条会话每轮 400、只能手动清空历史」的成因。
     * 对齐新上游 `tool_pairing.go:toolCallNameMissing`。
     */
    private fun toolCallNameMissing(tc: Map<*, *>?): Boolean {
        val fn = tc?.get("function") as? Map<*, *> ?: return true
        val name = fn["name"] as? String ?: return true
        return name.isBlank()
    }

    // ---- DeepSeek thinking ----

    private fun isDeepSeekModel(model: String): Boolean =
        model.trim().lowercase().startsWith("deepseek")

    /**
     * 「预算被思考吃光」的预防阈值（对齐新上游 `starved.go` 的实测数据）。
     *
     * 上游把 reasoning 与正文字节算在**同一份** max_tokens 里，思考没有独立上限：
     * ```
     * max_tokens=60/100/150/200/300 → thinking 恰等于预算，正文 0 字节
     * max_tokens=400                → 思考 166~272，正文开始出现（时好时坏）
     * thinking:{type:disabled} 同预算 → 正文正常、finish=stop
     * ```
     * 客户端给这种额度时，思考会独吞整份预算 → 空回复（finish_reason=length）。
     * Agent 循环尤其致命：客户端认为回合正常结束，任务静默停住。
     *
     * 上游的做法是「事后同额度关思考重发一次」；本端改为**事前不注入思考** ——
     * 结果等价（思考本来也拿不到），但覆盖流式与非流式、且不额外消耗一次上游请求。
     * 客户端**显式**声明 thinking / reasoning_effort 时不干预（尊重其语义）。
     */
    private const val STARVED_BUDGET_LOW = 16L
    private const val STARVED_BUDGET_HIGH = 400L

    /** 读输出限额的三个别名（max_completion_tokens 已在前面翻译成 max_tokens）。未携带 → 0。 */
    private fun outputBudget(obj: MutableMap<String, Any?>): Long {
        for (k in listOf("max_tokens", "max_completion_tokens", "max_output_tokens")) {
            val v = when (val raw = obj[k]) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            } ?: continue
            if (v > 0) return v
        }
        return 0L
    }

    /**
     * 客户端是否把思考**显式关掉**（off / none / disabled）。
     *
     * 上游静态档位表里没有任何模型声明 `off` 档，`effortRank` 里的 0 只是排序占位。
     * 不特判的话 off 会被降级管线「就近抬成最弱正档」——客户端要的是关，拿到的是
     * 「思考开着但最弱」（上游实测：effort=off 返回 157 字 reasoning，与 high 无异）。
     * 唯一能落地的关闭形态是 `thinking.type=disabled`。
     */
    private fun effortValueOff(obj: MutableMap<String, Any?>): Boolean {
        val raw = (obj["reasoning_effort"] as? String)
            ?: (obj["reasoningEffort"] as? String)
            ?: return false
        return raw.trim().lowercase() in setOf("off", "none", "disabled")
    }

    /**
     * 输出预算下限（对齐上游 `output_budget.go`，2026-11-08）。
     *
     * 上游把 reasoning 与正文算在**同一份** max_tokens 里。客户端指定高档位思考、又把
     * max_tokens 给得比「这档思考起码要花掉的量」还小时，额度先被思考吃光，正文写到
     * 一半就断（生产实测 cn:deepseek-v4.1-flash、同一「写 3000+ 字文档」提示词）：
     *
     * ```
     * effort=high + max_tokens=2048 → total=4096 think=2048 正文=2048 finish=length
     * effort=high + 不给额度         → total=16720 think=2998 正文=13722 finish=stop
     * ```
     *
     * 客户端不可能知道思考要花多少，只能拍一个数——这个组合错误只能由网关修。
     *
     * 抬的是**上限**不是目标长度：模型写完自然停（high 大额度下正文 13722 就收尾，
     * 不会因为上限变大而多写一个字），所以不改变答案长度、不额外计费。
     *
     * 不干预：没给显式额度（目录已补）、探活级额度（<16）、关闭思考、档位未知；
     * 目录声明的 maxOutputTokens 更小时以目录封顶。
     */
    private fun applyOutputFloor(
        obj: MutableMap<String, Any?>,
        catalogMax: Long,
        defaultEffort: String,
        thinkingActive: Boolean,
        effortOff: Boolean,
    ) {
        // 只有「这次真会思考」才需要给思考留额度：客户端没声明思考、又落在 starved 区间时
        // injectThinking 根本不注入，此时抬额度等于无视「要短回答」的意图。
        if (!thinkingActive || effortOff) return
        // 目录没声明输出上限（冷启动缓存为空也会走到这里）时不抬：抬到超过模型真实能力的
        // 值会被上游回 400（BAD_PARAMS 属 failFastKinds，直接终止轮转），从「能用」变「硬失败」。
        if (catalogMax <= 0) return
        val cur = outputBudget(obj)
        if (cur < 16) return // 没给 / 探活（官方用 max_tokens=1 做 key 探活）
        val th = asStringMap(obj["thinking"])
        if ((th?.get("type") as? String)?.trim().equals("disabled", ignoreCase = true)) return
        val effort = ((obj["reasoning_effort"] as? String) ?: (obj["reasoningEffort"] as? String))
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: defaultEffort.trim().lowercase().takeIf { it.isNotEmpty() }
            ?: return
        val floor = when (effort) {
            "minimal", "low" -> 4096L
            "medium" -> 6144L
            "high" -> 8192L
            "xhigh" -> 12288L
            "max" -> 16384L
            else -> return
        }
        var target = maxOf(cur, floor)
        if (target > catalogMax) target = catalogMax // 已保证 catalogMax > 0
        if (target > cur) {
            obj["max_tokens"] = target
            LogBus.log("[rewrite] 输出预算 $cur → $target（档位 $effort，抬高上限不改变答案长度）")
        }
    }

    /**
     * @return 本次请求是否**真的会思考**（供 [applyOutputFloor] 决定要不要抬预算）。
     *   false 的四种情形：非 DeepSeek（本端不改它的思考语义）、客户端显式关闭、
     *   starved 区间（不注入思考）、无法识别。
     */
    private fun injectThinking(obj: MutableMap<String, Any?>, defaultEffort: String): Boolean {
        val model = obj["model"] as? String ?: return false
        if (!isDeepSeekModel(model)) return false
        val th = asStringMap(obj["thinking"])
        val typ = (th?.get("type") as? String)?.trim() ?: ""
        // 显式 off/none **优先于一切 enabled 形态**（客户端要的是「关」）：写官方唯一的
        // 关闭形态 thinking.type=disabled，并清掉档位字段（disabled + effort 的组合上游
        // 语义未取证，思考管线的 disabled 分支本来就要求两者不共存）。
        if (effortValueOff(obj)) {
            if (th == null) obj["thinking"] = mutableMapOf<String, Any?>("type" to "disabled")
            else th["type"] = "disabled"
            obj.remove("reasoning_effort"); obj.remove("reasoningEffort")
            return false
        }
        if (typ.isEmpty()) {
            // 客户端没声明思考：小额预算下思考必然吃光正文 → 不注入（见上面的实测表）。
            // 16 以下不拦：官方客户端用 max_tokens=1 做 key 探活，那种请求按原样即可。
            val budget = outputBudget(obj)
            if (budget in STARVED_BUDGET_LOW until STARVED_BUDGET_HIGH) return false
        }
        if (typ.isNotEmpty()) {
            if (typ.equals("disabled", ignoreCase = true)) {
                obj.remove("reasoning_effort"); obj.remove("reasoningEffort"); return false
            }
            ensureDeepSeekEffort(obj, defaultEffort); return true
        }
        if (th == null) obj["thinking"] = mutableMapOf<String, Any?>("type" to "enabled")
        else th["type"] = "enabled"
        ensureDeepSeekEffort(obj, defaultEffort)
        return true
    }

    private fun ensureDeepSeekEffort(obj: MutableMap<String, Any?>, defaultEffort: String) {
        if (obj.containsKey("reasoning_effort") || obj.containsKey("reasoningEffort")) return
        obj["reasoning_effort"] = defaultEffort.ifEmpty { DEFAULT_DEEPSEEK_EFFORT }
    }

    private fun normalizeReasoningEffort(obj: MutableMap<String, Any?>, efforts: Map<String, List<String>>) {
        if (efforts.isEmpty()) return
        val model = obj["model"] as? String ?: return
        if (model.isEmpty()) return
        val supported = efforts[model] ?: return
        if (supported.isEmpty()) return
        val key = when {
            obj.containsKey("reasoning_effort") -> "reasoning_effort"
            obj.containsKey("reasoningEffort") -> "reasoningEffort"
            else -> return
        }
        val reqStr = (obj[key] as? String)?.trim()?.lowercase() ?: return
        // off/none/disabled 是「关闭」而不是档位：不参与降级，直接删字段（上游只认自己的
        // 档位表，把 off 降成 low 等于偷偷打开思考）。关闭形态由 injectThinking 落地。
        if (reqStr == "off" || reqStr == "none" || reqStr == "disabled") { obj.remove(key); return }
        val reqIdx = effortRank[reqStr] ?: return
        var best = ""; var bestIdx = -1
        for (s in supported) {
            val idx = effortRank[s.trim().lowercase()] ?: continue
            if (idx <= reqIdx && idx > bestIdx) { best = s; bestIdx = idx }
        }
        if (best.isEmpty()) {
            var lowIdx = Int.MAX_VALUE; var low = ""
            for (s in supported) {
                val idx = effortRank[s.trim().lowercase()] ?: continue
                if (idx < lowIdx) { lowIdx = idx; low = s }
            }
            best = low
        }
        if (best.isNotEmpty() && best != obj[key]) obj[key] = best
    }

    /** 上游按 `reasoning` 读历史思考的模型前缀（与 upstream/reasoning_mirror.go 同表）。 */
    private val reasoningMirrorPrefixes = listOf("kimi", "glm", "minimax", "mimo", "step", "space-bunny")

    /**
     * 把 assistant 消息的 `reasoning_content` 镜像到 `reasoning`（仅上述模型家族）。
     *
     * 为什么需要：这些上游读 `reasoning` 字段续接思考，客户端却只发 `reasoning_content`，
     * 于是多轮对话里模型看不到自己上一轮想过什么，表现为「重复推理、上下文断层」。
     * 只在目标字段为空时写，已有非空值绝不覆盖（客户端可能两个都发了）。
     */
    @Suppress("UNCHECKED_CAST")
    private fun mirrorReasoning(obj: MutableMap<String, Any?>, model: String) {
        val m = model.lowercase()
        if (reasoningMirrorPrefixes.none { m.startsWith(it) }) return
        val msgs = obj["messages"] as? List<*> ?: return
        for (raw in msgs) {
            val msg = raw as? MutableMap<String, Any?> ?: continue
            if (msg["role"] != "assistant") continue
            val rc = msg["reasoning_content"] as? String
            if (rc.isNullOrEmpty()) continue
            val cur = msg["reasoning"]
            if (cur is String && cur.isNotEmpty()) continue
            msg["reasoning"] = rc
        }
    }

    /**
     * 补位空 text 段（上游对空内容判 11151，直接 400）。
     *
     * 实测口径（upstream/empty_text_part.go）：`text:""` / `text:null` / 缺 `text` → 400；
     * `text:"   "` → 200。因此只把「非非空字符串」补成一个空格；`type` 不是 text 的段
     * （image_url / input_image 等）与字符串形态的 content 一律不动。
     */
    @Suppress("UNCHECKED_CAST")
    private fun fillEmptyTextParts(obj: MutableMap<String, Any?>) {
        val msgs = obj["messages"] as? List<*> ?: return
        for (raw in msgs) {
            val msg = raw as? MutableMap<String, Any?> ?: continue
            val content = msg["content"] as? MutableList<Any?> ?: continue
            for (p in content) {
                val part = p as? MutableMap<String, Any?> ?: continue
                val type = part["type"] as? String
                if (type != null && type != "text") continue
                val t = part["text"]
                if (t is String && t.isNotEmpty()) continue
                part["text"] = " "
            }
        }
    }

    private fun backfillReasoningContent(obj: MutableMap<String, Any?>) {
        val model = obj["model"] as? String ?: return
        if (!isDeepSeekModel(model)) return
        val msgs = obj["messages"] as? List<*> ?: return
        if (msgs.isEmpty()) return
        val thinkingEnabled = (asStringMap(obj["thinking"])?.get("type") as? String)
            ?.trim()?.equals("enabled", ignoreCase = true) == true
        var hasTrace = false
        for (mm in msgs) {
            val msg = mm as? Map<*, *> ?: continue
            val r = msg["reasoning"] as? String
            if (r != null && r.isNotEmpty()) { hasTrace = true; break }
            if (msg.containsKey("reasoning_content")) { hasTrace = true; break }
        }
        if (!thinkingEnabled && !hasTrace) return
        for (mm in msgs) {
            @Suppress("UNCHECKED_CAST")
            val msg = mm as? MutableMap<String, Any?> ?: continue
            if (msg["role"] != "assistant") continue
            var rc = msg["reasoning_content"] as? String
            if (rc == null) {
                rc = msg["reasoning"] as? String ?: ""
                msg["reasoning_content"] = rc
            }
            val r = msg["reasoning"]
            if (r !is String || r.isEmpty()) {
                msg["reasoning"] = if (rc.isNotEmpty()) rc else " "
            }
        }
    }

    // ---- 会话键派生 ----

    /**
     * 派生「稳定会话前缀」：**只取 system 消息 + 第一条 user 消息**。
     *
     * 这个键同时用于两件必须跨轮稳定的东西：
     *  1. 会话粘性（同一会话固定同一账号）——原实现把每一轮的 user 消息都拼进去，
     *     于是第二轮开始键就变了，粘性实际从未生效，账号每轮都在换；
     *  2. 前缀缓存路由（prompt_cache_key）——键变了就是新路由，缓存永远打不中。
     *
     * 只取「前缀」是刻意的：缓存命中本来就依赖**公共前缀**（system + 首个用户提问），
     * 后续轮次追加的内容越多，键越不稳定，命中率越低。
     */
    fun deriveSessionKey(body: JsonObject): String? {
        val msgs = body["messages"] as? JsonArray ?: return null
        val sb = StringBuilder()
        // 把调用方标识掺进哈希（上游 session.go 的 callerID 同口径）：只按内容派生时，
        // 两个用户发出**完全相同**的第一条消息会算出同一个键、互相粘到同一个账号上。
        val caller = body["user_id"]?.primText() ?: body["user"]?.primText() ?: ""
        if (caller.isNotEmpty()) sb.append("caller:").append(caller).append('|')
        var firstUserTaken = false
        for (m in msgs) {
            val obj = runCatching { m.jsonObject }.getOrNull() ?: continue
            val role = obj["role"]?.primText() ?: continue
            when (role) {
                "system" -> sb.append("system:").append(textOf(obj["content"])).append('|')
                "user" -> if (!firstUserTaken) {
                    firstUserTaken = true
                    sb.append("user:").append(textOf(obj["content"])).append('|')
                }
            }
            if (sb.length > 4000) break
        }
        if (sb.isEmpty()) return null
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray())
        return "d-" + d.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun textOf(el: JsonElement?): String = when (el) {
        null -> ""
        is JsonPrimitive -> el.content
        is JsonArray -> el.joinToString("") { textOf(it) }
        is JsonObject -> el["text"]?.primText() ?: ""
    }
}
