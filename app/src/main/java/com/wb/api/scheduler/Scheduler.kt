package com.wb.api.scheduler

import com.wb.api.Gateway
import com.wb.api.core.LogBus
import com.wb.api.core.ScheduleCfg
import com.wb.api.model.AuthEntry
import com.wb.api.upstream.UpstreamClient
import com.wb.api.model.CredentialHealth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 定时任务调度：每分钟检查一次。
 *
 * 本轮修正的几处逻辑：
 *  1. **空账号直接返回**——原来会「跑一轮、刷一条『完成 0 个账号』日志」，看起来像执行成功；
 *  2. **定点签到 / 巡检补签两种模式**（`checkin_mode`），补齐用户诉求「检测到未签到就自动签到」；
 *  3. 幂等键为 `任务名-日期-小时`，各定时任务互不干扰（余额刷新 1.7.5 起改为**请求驱动**，
 *     不再走这张表）；
 *  4. 每次 tick 顺手 `pool.flush()`（补写节流的状态）与 `stickyGC()`（清理过期会话粘性）；
 *  5. 未接入上游的扩展任务**如实标记为未实现**，不再假装「已完成」。
 */
object Scheduler {
    private var job: Job? = null
    private val ranToday = ConcurrentHashMap<String, String>() // key -> 幂等标记
    private var lastCheckinScanMs = 0L
    /** 签到失败退避（uid -> 可重试时刻 ms），避免被限流/上游故障时每轮都重撞。 */
    private val checkinBackoff = ConcurrentHashMap<String, Long>()
    /** 今日已确认「签到活动已结束」的账号（uid -> yyyy-MM-dd），避免每轮重复查询。 */
    private val activityClosedDay = ConcurrentHashMap<String, String>()

    fun start(scope: CoroutineScope) {
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            LogBus.log("scheduler started")
            // ⚠️ 这里**必须**接住异常并记日志：tick() 内部要跑签到 / 成长任务 / 余额刷新等
            // 多段上游调用，任何一处抛出未被捕获的异常，都会让这个 while(true) 协程**永久退出**
            // —— 症状是「所有定时任务静默停摆，且日志里什么都没有」，极难排查。
            runCatching { tick(first = true) }
                .onFailure { LogBus.log("[sys] scheduler tick 异常（首轮）：${it.message}") }
            while (true) {
                delay(60_000)
                runCatching { tick(first = false) }
                    .onFailure { LogBus.log("[sys] scheduler tick 异常：${it.message}") }
            }
        }
    }

    fun stop() { job?.cancel(); job = null }

    /** 幂等键用的日期：固定按 CST（GMT+8）计算，与上游签到日界同源。 */
    private fun dayFmt(): String {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("GMT+8")
        return f.format(Date())
    }

    /**
     * 签到日界：CST 04:00（与 `Pool.nextHardReset` 同源）。
     *
     * 上游的「新的一天」从 CST 04:00 起算；原本地 00:00 口径在 CST 00:00~04:00 会把
     * 「昨天已签到」误判为今日未签到（每轮都空发一次 POST），非 CST 时区更是整体偏移。
     * UI（账号详情「今日已签到」）与调度共用这一份口径。
     */
    fun checkinDayStartSec(): Long {
        val cal = Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+8"))
        if (cal.get(Calendar.HOUR_OF_DAY) < 4) cal.add(Calendar.DAY_OF_MONTH, -1)
        cal.set(Calendar.HOUR_OF_DAY, 4); cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis / 1000
    }

    private fun tick(first: Boolean) {
        val cfg = Gateway.store.config
        // 顺手做两件低成本的维护：状态补写 + 粘性 GC。
        runCatching { Gateway.pool.flush() }
        runCatching { Gateway.pool.stickyGC() }

        val accounts = Gateway.store.auths()
        if (accounts.isEmpty()) return // 没有账号：任何定时任务都无意义

        val now = Calendar.getInstance()
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val s = cfg.schedule

        if (s.checkin_enabled) {
            if (s.checkin_mode == "missed") {
                missedCheckin(s, first)
            } else {
                if (hour in s.checkin_hours) once("checkin", hour) { runBulk("签到") { checkinOne(it) } }
                // 定点模式也要「错过整点后补签」：手机被 Doze / 进程被杀 / 当时没运行导致
                // 9 点或 21 点没跑到时，当天首次在排程时刻之后醒来就补签一次（每日一次）。
                val hours = s.checkin_hours.sorted()
                if (hours.isNotEmpty() && hour >= hours.first() && hour !in s.checkin_hours) {
                    once("checkin-missed", 0) { catchUpCheckin() }
                }
            }
        }

        // 余额刷新（1.7.5）：**不在这里定时跑**。改为「请求后冷静期」事件驱动
        // （见 BalanceAutoRefresh）：没有请求就没有余额变化，定时刷新纯属空转；
        // 而用户刚聊完正是最想知道余额的时刻，固定周期反而要等。

        // 余额兜底刷新（1.7.5）：请求驱动的「冷静期刷新」覆盖不到「长时间没有对话」的时段，
        // 而上游每日发放 / 批次到期与请求无关 —— 完全靠请求驱动会让 credits / earliest_at
        // 长期陈旧（prefer_expiring 静默失效）。这里保留一条**低频率**兜底：距上次刷新超过
        // 一小时、且确实有账号余额陈旧时才全量刷一次（远低于原「每 N 分钟一次」）。
        runCatching { balanceFallback(accounts) }
            .onFailure { LogBus.log("[balance] 兜底刷新异常：${it.message}") }

        // 凭证保活巡检：AT 剩余不足 30 分钟就提前续一次。这是「闲置一天后第一个请求先撞 401」
        // 的正解 —— 1.7.3 之前只在请求路径上临期续期，账号不请求就永远不会续，UI 上看到的
        // 「可用」其实是「本地记录早已过期」。
        runCatching { keepaliveSweep(s.keepalive_enabled) }
            .onFailure { LogBus.log("[token] 保活巡检异常：${it.message}") }

        // 定时任务区。**成长任务 / 活跃上报 / 连登管家 / token 保活均已接入真实上游接口**；
        // 仍未接入的是猫猫旅行（上游接口未公开）—— 如实记为「未实现」，绝不伪装成功。
        if (s.growth_enabled && hour in s.growth_hours) once("growth", hour) {
            // `once` 的 block 不是挂起上下文 —— 与「补签巡检」同样处理：就地 runBlocking。
            // 该分支跑在 Scheduler 的 IO 调度协程里，阻塞的是调度线程而不是主线程。
            runCatching { runBlocking { com.wb.api.server.GrowthService.scanAll() } }
                .onFailure { LogBus.log("[成长] 定时扫描失败：${it.message}") }
        }
        // 活跃上报（已接入，对齐 report.go:145-147）：每号每天一条 chat_request_send，
        // 点亮 growth 连登 + 解锁 first_buddy。按天幂等。
        if (s.activity_enabled && hour in s.activity_hours) once("activity", hour) {
            runCatching { runBlocking { com.wb.api.server.GrowthService.activeReportAll() } }
                .onFailure { LogBus.log("[活跃] 上报失败：${it.message}") }
        }
        // 连登管家：跟随签到排程末尾（对齐 Go internal/scheduler/streak.go，挂在 RunCheckinNow 之后）。
        // 幂等：未解锁档位静默跳过、无抽奖次数不动。
        if (s.checkin_enabled && hour in s.checkin_hours) once("streak", hour) {
            runCatching { runBlocking { StreakService.runAll() } }
                .onFailure { LogBus.log("[连登] 管家失败：${it.message}") }
        }
        if (s.travel_enabled && hour in s.travel_hours) once("travel", hour) { LogBus.log("猫猫旅行：上游接口未接入，跳过") }
        // 整点全量保活：把「还没到巡检窗口但用户已配置」的号也刷一遍（幂等：不需要续期的直接跳过）。
        if (s.keepalive_enabled && hour in s.keepalive_hours) once("keepalive", hour) {
            runCatching { keepaliveAll(force = true) }
                .onFailure { LogBus.log("[token] 整点保活失败：${it.message}") }
        }

        // 键的形态是 "<name>-<yyyy-MM-dd>-<hour>"，所以判「今天的键」必须用 **contains**：
        // 原实现用 endsWith(日期)，对任何键恒为 false → 触发阈值时把**当天所有**幂等标记
        // 一起删掉，同一小时的 checkin/growth/streak 会在下一分钟再跑一遍（重复请求上游）。
        if (ranToday.size > 500) {
            val today = dayFmt()
            ranToday.keys.removeIf { !it.contains("-$today-") }
        }
    }

    /**
     * 巡检补签：每 checkin_scan_minutes 分钟查一次「今天还没签到的账号」并自动补签。
     * 首次启动（first=true）且配置允许时立即执行一次，无需等满一个巡检周期。
     */
    private fun missedCheckin(s: ScheduleCfg, first: Boolean) {
        val intervalMs = s.checkin_scan_minutes.coerceAtLeast(5) * 60_000L
        val nowMs = System.currentTimeMillis()
        if (first) {
            if (!s.checkin_on_start) { lastCheckinScanMs = nowMs; return }
        } else if (nowMs - lastCheckinScanMs < intervalMs) {
            return
        }
        lastCheckinScanMs = nowMs

        val pending = accountsDueCheckin()
        if (pending.isEmpty()) {
            LogBus.log("补签巡检：全部账号今日已签到")
            return
        }
        LogBus.log("补签巡检：${pending.size} 个账号今日未签到，开始自动补签")
        pending.forEach { a -> doCheckin(a) }
    }

    /** 定点模式错过排程后的补签（每日一次，由 once 保证）。 */
    private fun catchUpCheckin() {
        val pending = accountsDueCheckin()
        if (pending.isEmpty()) return
        LogBus.log("定点补签：${pending.size} 个账号今日未签到（错过排程整点），开始自动补签")
        pending.forEach { a -> doCheckin(a) }
    }

    /**
     * 「今天还没签到」的账号集合（巡检补签 / 定点补漏共用）：
     *  - 跳过企业号（上游不支持）、禁用/暂停号、凭证死号（发了也 401）；
     *  - 跳过今日已判定「活动结束」的号；
     *  - 失败退避 3 小时（同一限制窗口内不每 30 分钟重撞一次）。
     */
    private fun accountsDueCheckin(): List<AuthEntry> {
        val start = checkinDayStartSec()
        val nowMs = System.currentTimeMillis()
        val today = dayFmt()
        return Gateway.store.auths().filter { a ->
            if (a.isEnterprise) return@filter false
            if (Gateway.pool.credentialDead(a)) return@filter false
            if (activityClosedDay[a.uid] == today) return@filter false
            if ((checkinBackoff[a.uid] ?: 0L) > nowMs) return@filter false
            val st = Gateway.store.stateOf(a.uid)
            !st.disabled && !st.paused && st.last_checkin_at < start
        }
    }

    private fun doCheckin(a: AuthEntry) {
        val label = a.nickname.ifBlank { a.uid.take(8) }
        runCatching { runBlocking { checkinOne(a) } }
            .onSuccess { r ->
                if (r == "活动已结束") {
                    activityClosedDay[a.uid] = dayFmt()
                    LogBus.log("补签 $label: 上游签到活动已结束，跳过（不发写请求）")
                } else {
                    LogBus.log("补签 $label: $r")
                }
            }
            .onFailure {
                checkinBackoff[a.uid] = System.currentTimeMillis() + 3 * 3600_000L
                LogBus.log("补签 $label 失败: ${it.message}")
            }
    }

    private fun once(name: String, hour: Int, block: () -> Unit) {
        val key = "$name-${dayFmt()}-$hour"
        if (ranToday.containsKey(key)) return
        // 先登记再执行：block 抛异常时也不该在同一小时内反复重试（上游动作多为幂等，
        // 但重试会把日志刷满、并发窗口内还可能重复上报）。
        ranToday[key] = "1"
        LogBus.log("$name triggered at $hour:00")
        // 必须记失败：否则日志里只剩「triggered」，看起来「跑了但没结果」。
        runCatching { block() }.onFailure { LogBus.log("[sys] $name 执行失败：${it.message}") }
    }

    /** 签到单个账号，并**记下签到时刻**（供「未签到自动补签」判定）。 */
    suspend fun checkinOne(a: AuthEntry): String {
        // 企业版门控（对齐上游 scheduler 的 IsEnterprise 门控）：企业号没有个人成长体系，
        // `daily-checkin` 会被上游以 400 code 10001「企业账号不支持该操作」拒绝，
        // 因此不再对注定失败的端点空发请求，也不记账为失败。
        if (a.isEnterprise) return "企业版无签到（上游不支持）"
        val r = Gateway.upstream.checkin(a)
        // 「处理中」不是终态：不记签到时刻，否则今天不会再补签、这一天的积分就丢了。
        if (r == "ok" || r == "已签到") Gateway.pool.markCheckin(a.uid)
        return r
    }

    // ---------- 凭证保活 ----------

    /** 巡检节流：15 分钟一轮（AT 有效期 1 小时，15 分钟粒度足够早，又不会把上游打成刷子）。 */
    private val keepaliveSweepMs = 15 * 60_000L

    /** 单轮最多续多少个号：避免多账号时一次性把 refresh 打成尖峰。 */
    private val maxKeepalivePerSweep = 8

    private var lastKeepaliveMs = 0L

    /** 续期失败的短期退避（uid → 可重试时刻 ms）：坏号不要每轮都撞一次上游。 */
    private val keepaliveBackoff = ConcurrentHashMap<String, Long>()

    /**
     * 保活巡检（每 tick 调用，内部按 [keepaliveSweepMs] 节流）。
     *
     * 只挑「AT 剩余 < 30 分钟且还有 RT、RT 未过期」的号；跳过禁用/暂停。
     * 续期成功 → 落盘 + 池重载（UI 的「凭证过期」会立刻回到「可用」）；
     * 明确被拒 → 标记 session dead（UI 显示「凭证失效」，并提示重新登录）；
     * 无结论 → 30 分钟内不重试（网络抖动不该变成每 15 分钟一次的上游请求）。
     */
    private fun keepaliveSweep(enabled: Boolean) {
        if (!enabled) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastKeepaliveMs < keepaliveSweepMs) return
        lastKeepaliveMs = nowMs
        // 清掉已到期的退避项，避免 map 无限增长。
        keepaliveBackoff.entries.removeIf { it.value <= nowMs }
        val now = nowMs / 1000
        val targets = Gateway.store.auths().asSequence()
            .filter { a ->
                val st = Gateway.store.stateOf(a.uid)
                !st.disabled && (keepaliveBackoff[a.uid] ?: 0L) <= nowMs
            }
            .filter { a ->
                CredentialHealth.needsRenew(
                    a.access_token, a.access_expires_at,
                    a.refresh_token, a.refresh_expires_at, now, 1800,
                )
            }
            .take(maxKeepalivePerSweep)
            .toList()
        if (targets.isEmpty()) return
        LogBus.log("[token] 保活巡检：${targets.size} 个账号 AT 即将到期，开始续期")
        var ok = 0
        targets.forEach { a ->
            val r = runCatching { runBlocking { Gateway.upstream.keepalive(a, 1800) } }
                .getOrElse { UpstreamClient.KeepaliveResult("unknown", it.message ?: "续期异常") }
            when (r.state) {
                "renewed" -> {
                    r.renewed?.let { Gateway.store.saveAuth(it) }
                    // reload 放到循环外：它要读磁盘 + 重建状态缓存，逐号调用在 8 号池上是
                    // 8 次全量重载，还会用磁盘旧快照覆盖刚写入的冷却/粘性。
                    ok++
                }
                "dead" -> Gateway.pool.markSessionDead(a.uid)
                "unknown" -> keepaliveBackoff[a.uid] = nowMs + 30 * 60_000L
                // ok / skipped：无需动作（ok = 会话仍有效但本次续期没成，等下一轮自然重试）
            }
            LogBus.log("[token] uid=${a.uid.take(8)} ${r.state}：${r.message}")
        }
        if (ok > 0) Gateway.pool.reload()
        LogBus.log("[token] 保活完成 $ok/${targets.size}")
    }

    /**
     * 全量保活（整点任务 / 面板 `keepalive_all`）。
     *
     * @param force 忽略「剩余 30 分钟」窗口：用于用户主动点击「全部保活」时把每个能续的号都续一次。
     *              仍然跳过「不需要续期」的号（RT 缺失 / RT 已过期 / AT 仍够久），所以幂等。
     */
    fun keepaliveAll(force: Boolean = false): Int {
        val now = System.currentTimeMillis() / 1000
        val window = if (force) 3600L else 1800L
        var ok = 0
        Gateway.store.auths().forEach { a ->
            val st = Gateway.store.stateOf(a.uid)
            if (st.disabled) return@forEach
            val r = runCatching { runBlocking { Gateway.upstream.keepalive(a, window) } }.getOrNull() ?: return@forEach
            if (r.state == "renewed") {
                r.renewed?.let { Gateway.store.saveAuth(it) }
                ok++
            } else if (r.state == "dead") {
                Gateway.pool.markSessionDead(a.uid)
            }
        }
        if (ok > 0) Gateway.pool.reload()
        LogBus.log("[token] 全量保活：$ok 个账号已续期")
        return ok
    }

    /** 余额兜底刷新节流：60 分钟（请求后冷静期刷新是主路径，这里只兜长空窗）。 */
    private val balanceFallbackMs = 60 * 60_000L
    private var lastBalanceSweepMs = 0L

    /**
     * 余额兜底刷新（见 tick 里的调用点）。
     *
     * 判据是「有账号的 last_balance_at 超过 1 小时」而不是「到点就刷」：冷启动刷新 /
     * 请求后冷静期刷新刚写过的号不会再被白刷一次。
     */
    private fun balanceFallback(accounts: List<AuthEntry>) {
        if (!Gateway.store.config.schedule.balance_refresh_enabled) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastBalanceSweepMs < balanceFallbackMs) return
        val now = nowMs / 1000
        val stale = accounts.filter { a ->
            val st = Gateway.store.stateOf(a.uid)
            !st.disabled && now - st.last_balance_at >= 3600
        }
        // 全部新鲜（或全禁用）：不刷，但也要把节流打上，避免每分钟重复扫描。
        lastBalanceSweepMs = nowMs
        if (stale.isEmpty()) return
        val r = runBlocking { com.wb.api.server.CreditsService.refresh(stale) }
        LogBus.log("[balance] 兜底刷新 ${stale.size} 个账号：${com.wb.api.server.CreditsService.summary(r)}")
    }

    private fun runBulk(label: String, op: suspend (AuthEntry) -> Any?) {
        // 禁用/暂停号不参与批量任务（企业号由 checkinOne 自行门控并返回说明文案）。
        val accounts = Gateway.store.auths().filter { a ->
            val st = Gateway.store.stateOf(a.uid)
            !st.disabled && !st.paused
        }
        if (accounts.isEmpty()) return
        var ok = 0
        var pending = 0
        var closed = 0
        accounts.forEach { a ->
            runCatching { runBlocking { op(a) } }
                .onSuccess { r ->
                    // 返回值必须区分「真成功 / 上游处理中 / 失败」：签到类的回执有
                    // ok / 已签到 / 请求处理中 / 签到失败 四种非异常形态，只要没抛异常就记
                    // 成功会让日志与面板显示「完成 12/12」而实际一个积分都没到账。
                    val text = (r as? String)?.trim().orEmpty()
                    when {
                        text.isEmpty() || text == "ok" || text == "success" || text == "已签到" -> ok++
                        text.contains("处理中") -> pending++
                        text == "活动已结束" -> closed++
                        else -> LogBus.log("$label ${a.nickname.take(6)}: $text")
                    }
                }
                .onFailure { LogBus.log("$label ${a.nickname.take(6)}: ${it.message}") }
        }
        val parts = ArrayList<String>()
        if (pending > 0) parts.add("另有 $pending 个上游处理中，稍后自动重试")
        if (closed > 0) parts.add("$closed 个签到活动已结束，跳过")
        val extra = if (parts.isEmpty()) "" else "（" + parts.joinToString("；") + "）"
        LogBus.log("panel: $label 完成 $ok/${accounts.size} 个账号$extra")
    }
}
