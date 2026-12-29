package com.randy.todo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException

enum class Auth { OUT, OK, EXPIRED }

@Serializable
data class Session(val account: String = "", val cookie: String = "", val auth: Auth = Auth.OUT)

/** 服务端不收的改动：留着给人看，点「知道了」才清掉 */
@Serializable
data class Failure(val at: Long, val what: String, val why: String)

/** version = 底稿是哪一版 app 拉的 */
@Serializable
data class Queue(val seq: Long = 0, val ops: List<Pending> = emptyList(), val failures: List<Failure> = emptyList(), val syncedAt: Long = 0, val version: Int = 0)

data class AppState(
    val loaded: Boolean = false,
    val session: Session = Session(),
    /** 底稿叠上没发出去的改动。null = 没登录 / 头一次还没拉下来 */
    val data: Data? = null,
    /** 用户时区的今天 */
    val today: String = "1901-01-01",
    val pending: Int = 0,
    val failures: List<Failure> = emptyList(),
    val syncedAt: Long = 0,
    val syncing: Boolean = false,
    /** 最近一次没连上的原因，null = 通着 */
    val offline: String? = null,
)

sealed interface Outcome {
    class Ok(val json: JsonElement?) : Outcome
    class Rejected(val why: String) : Outcome
}

class RepeatPreview(val text: String, val dates: List<String>)
class PostponeView(val text: String, val next: List<String>)
class PostponePreview(val keep: PostponeView?, val shift: PostponeView?)

/** 服务端明说不行的（预览接口），message 给人看 */
class Refused(message: String) : Exception(message)
private class AuthLost : Exception()

/**
 * 数据都在这。画面 = base（服务端底稿）+ queue.ops（还没发出去的改动，按先后叠上去）。
 *
 * - 改东西（edit）：排进队、立刻重新叠一遍，不等网络；队列落盘，app 被杀 / 重启手机都还在。
 * - 同步只有一条线（net 锁）：先把队列按先后一条条发完，再整份拉。拉的路上新改的还在队列里，拿到新底稿再叠一遍，
 *   所以不会像网页以前那样「勾掉的又冒回来」（docs/前端.md「同步」）。
 * - 没网 / 网关错：留在队里，下回再发。服务端明说不收（4xx）：扔掉、记进 failures、整份重拉。
 * - 重发不会重复：建东西自己定 id，其余都是「改成什么样」。
 * - 登录过期（401）：停发，数据和队列都留着，重新登录同一个账号接着发。
 */
class Engine(
    private val api: Api,
    private val disk: Disk,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val retryDelays: List<Long> = listOf(4_000, 15_000, 30_000, 60_000),
    private val log: (String) -> Unit = {},
    private val version: Int = 0,
) {
    private val lock = Any()  // 下面这几个变量（都不可变，整个换）
    private var loaded = false
    private var session = Session()
    private var base: Data? = null
    private var queue = Queue()
    private var viewOf: Pair<Data, List<Pending>>? = null  // 画面是拿哪份底稿、哪几条叠出来的：没变就不重叠
    private var view: Data? = null
    private val waiting = HashMap<Long, MutableList<CompletableDeferred<Outcome>>>()

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val net = Mutex()
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var wantFull = false
    @Volatile private var wantAsk = false
    @Volatile private var fetchedAt = 0L  // 这个进程里上次整份拉
    /** 界面开着：没连上就隔一会儿自己再试。在后台不定时试（费电），靠 WorkManager 等有网了再叫 */
    @Volatile var active = false
    private var retries = 0
    private var retryJob: Job? = null

    private val saving = Mutex()
    private var savedBase: Data? = null
    private var savedQueue = Queue()
    private var savedSession = Session()

    private val ready = CompletableDeferred<Unit>()

    // ---------- 读盘 / 落盘 ----------

    fun start() {
        scope.launch(io) {
            load()
            for (k in kicks) sync()
        }
    }

    private fun load() {
        fun <T> read(name: String, f: (String) -> T): T? = try {
            disk.read(name)?.let(f)
        } catch (e: Exception) { log("读 $name 失败：$e"); null }
        val s = read("session.json") { J.decodeFromString<Session>(it) } ?: Session()
        val b = read("base.json") { Data(J.decodeFromString<Snapshot>(it)) }
        val q = read("queue.json") { J.decodeFromString<Queue>(it) } ?: Queue()
        synchronized(lock) {
            session = s; base = b; queue = if (b == null) Queue() else q
            savedSession = s; savedBase = b; savedQueue = q
            loaded = true
            if (q.version != version) wantFull = true  // 刚升级：旧版存的底稿缺新加的字段，只问流水补不回来
            publish()
        }
        ready.complete(Unit)
    }

    suspend fun awaitReady() = ready.await()

    /** 先底稿后队列：中间断电，顶多把发过的再发一遍（重发没副作用），不会丢 */
    suspend fun save() = withContext(io) {
        saving.withLock {
            val (b, q, s) = synchronized(lock) { Triple(base, queue, session) }
            try {
                if (s != savedSession) { disk.write("session.json", J.encodeToString(Session.serializer(), s)); savedSession = s }
                if (b !== savedBase) {
                    if (b == null) disk.delete("base.json") else disk.write("base.json", J.encodeToString(Snapshot.serializer(), b.snapshot()))
                    savedBase = b
                }
                if (q != savedQueue) { disk.write("queue.json", J.encodeToString(Queue.serializer(), q)); savedQueue = q }
            } catch (e: IOException) { log("存盘失败：$e") }
        }
    }

    private fun saveSoon() { scope.launch(io) { save() } }

    // ---------- 画面 ----------

    private fun todayNow(d: Data?) = dateAt(clock(), d?.zone ?: zoneOf(null))

    private fun publish() {
        val b = base
        val key = viewOf
        if (b == null) { view = null; viewOf = null }
        else if (key == null || key.first !== b || key.second !== queue.ops) {
            view = queue.ops.fold(b) { d, p -> d.apply(p) }
            viewOf = b to queue.ops
        }
        _state.value = _state.value.copy(loaded = loaded, session = session, data = view, today = todayNow(b), pending = queue.ops.size,
            failures = queue.failures, syncedAt = queue.syncedAt)
    }

    /** 过了零点：「我的一天」、相对日期跟着变 */
    fun tick() = synchronized(lock) { if (loaded && todayNow(base) != _state.value.today) publish() }

    private fun flags(syncing: Boolean, offline: String?) = synchronized(lock) {
        _state.value = _state.value.copy(syncing = syncing, offline = offline)
    }

    // ---------- 改东西 ----------

    /** 马上生效；回来的 Deferred 等服务端的回音（没网就一直等着，别在界面上干等它） */
    fun edit(op: Op): Deferred<Outcome> {
        val d = CompletableDeferred<Outcome>()
        synchronized(lock) {
            val b = base ?: return d.apply { complete(Outcome.Rejected("还没有数据")) }
            val now = clock()
            val last = queue.ops.lastOrNull()
            val merged = coalesce(last, op)
            val p: Pending
            if (merged != null) {
                p = last!!.copy(op = merged, at = now)
                queue = queue.copy(ops = queue.ops.dropLast(1) + p)
            } else {
                p = Pending(queue.seq + 1, todayNow(b), now, op)
                queue = queue.copy(seq = p.seq, ops = queue.ops + p)
            }
            waiting.getOrPut(p.seq) { ArrayList(1) } += d
            publish()
        }
        saveSoon()
        kick()
        return d
    }

    fun dismissFailures() {
        synchronized(lock) { queue = queue.copy(failures = emptyList()); publish() }
        saveSoon()
    }

    // ---------- 同步 ----------

    private fun kick() { kicks.trySend(Unit) }

    /** 看看有没有新的。上次整份拉还不到 fullAge 秒：只问一句流水（很便宜）；流水里只有任务，清单、设置、顺序变没变得整份拉才知道 */
    fun refresh(fullAge: Long = 0) {
        if (clock() - fetchedAt in 0 until fullAge) wantAsk = true else wantFull = true
        kick()
    }

    /** 网络通了：不等退避，马上试 */
    fun onNetwork() {
        if (_state.value.offline != null || _state.value.pending > 0) { retries = 0; kick() }
    }

    /** 发完队列（要的话再整份拉）。回 true = 都好了 */
    suspend fun sync(full: Boolean = false): Boolean = attempt {
        if (full) wantFull = true
        flush()
        if (wantFull || synchronized(lock) { base } == null) fetch() else if (wantAsk) ask()
    }

    /** 后台定时：先问一句流水里有没有新的，没有就不整份拉 */
    suspend fun poll(): Boolean { wantAsk = true; return sync() }

    private suspend fun ask() {
        val d = synchronized(lock) { base } ?: return
        wantAsk = false
        try {
            val o = get("/api/changes?since=${d.cursor}&limit=1")
            val quiet = (o["events"] as? JsonArray)?.isEmpty() == true && (o["gap"] as? JsonPrimitive)?.booleanOrNull != true
            if (!quiet) fetch() else synchronized(lock) { queue = queue.copy(syncedAt = clock()); publish() }
        } catch (e: Exception) { wantAsk = true; throw e }
    }

    private suspend fun attempt(work: suspend () -> Unit): Boolean {
        ready.await()
        return net.withLock {
            val who = synchronized(lock) { session }
            if (who.auth != Auth.OK) return@withLock false
            flags(true, _state.value.offline)
            retryJob?.cancel()
            try {
                work()
                retries = 0
                flags(false, null)
                true
            } catch (e: AuthLost) {
                expire(who)
                flags(false, null)
                false
            } catch (e: IOException) {
                log("没连上：$e")
                flags(false, reason(e))
                retryLater()
                false
            } catch (e: CancellationException) {
                flags(false, _state.value.offline)
                throw e
            } catch (e: Exception) {  // 想不到的错：记下来，同步这条线不能断
                log("同步出错：${e.stackTraceToString()}")
                flags(false, "同步出错了（$e）")
                retryLater()
                false
            } finally { saveSoon() }
        }
    }

    /** 登录过期。who = 发请求那会儿的会话：回音来晚了，人已经退出 / 重新登录好了，就不算数；退出以后才问出去的（没带凭证）也不算 */
    private fun expire(who: Session) {
        synchronized(lock) { if (who.auth == Auth.OK && session == who) { session = who.copy(auth = Auth.EXPIRED, cookie = ""); publish() } }
        saveSoon()
    }

    private fun retryLater() {
        if (!active) return
        val ms = retryDelays[minOf(retries++, retryDelays.size - 1)]
        retryJob = scope.launch(io) { delay(ms); kick() }
    }

    private fun reason(e: IOException): String = when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException -> "连不上网"
        is java.io.InterruptedIOException -> "网太慢，没等到回音"
        is javax.net.ssl.SSLException -> "安全连接没建起来（${e.message?.take(60)}）"
        else -> e.message?.take(80) ?: "连不上"
    }

    private fun cookie() = synchronized(lock) { session.cookie }

    private suspend fun get(path: String): JsonObject {
        val r = api.call("GET", path, null, cookie())
        if (r.code == 401) throw AuthLost()
        if (!r.ok) throw IOException(r.message)
        return r.json as JsonObject
    }

    private suspend fun fetch() {
        val who = synchronized(lock) { session }
        wantFull = false
        wantAsk = false
        try {
            val d = Data(J.decodeFromJsonElement<Snapshot>(get("/api/bootstrap")))
            synchronized(lock) {
                if (session != who) return  // 拉的路上退出 / 换人了
                base = d
                fetchedAt = clock()
                queue = queue.copy(syncedAt = clock(), version = version)
                publish()
            }
        } catch (e: Exception) {
            wantFull = true
            throw if (e is IllegalArgumentException) IOException("服务端回的数据看不懂：${e.message?.take(60)}") else e
        }
    }

    private suspend fun flush() {
        while (true) {
            var wasTried = false
            // 取第一条、当场记成「发过」：打字合并（coalesce）就不会再改它
            val (p, b) = synchronized(lock) {
                val b = base ?: return
                val first = queue.ops.firstOrNull() ?: return
                wasTried = first.tried
                val p = first.copy(tried = true)
                if (!wasTried) queue = queue.copy(ops = listOf(p) + queue.ops.drop(1))
                p to b
            }
            if (!wasTried) saveSoon()
            val op = restate(p, todayNow(b), b)
            if (op == null) { finish(p, null, Outcome.Ok(null)); continue }
            val req = op.request()
            val r = api.call(req.method, req.path, req.body, cookie())
            if (r.ok) {
                if (wasTried) wantFull = true  // 上次多半已经收下了，这回的回包里就没有「下一次」之类，整份拉一遍补上
                accept(p, op, r.json!!)
            } else if (!hiccup(p, op, r)) refused(p, op, r, wasTried)
        }
    }

    /** 不是「不收」，是没办成（登录过期、网关、服务端出错）：留在队里，抛出去下回再发；连着出错 MAX_ERRORS 次才扔掉。回 false = 不是这一类 */
    private fun hiccup(p: Pending, op: Op, r: Reply): Boolean {
        if (r.code == 401) throw AuthLost()
        if (r.code == 403 || r.code == 408 || r.code == 429 || r.code in 502..504) throw IOException(r.message)
        if (r.code < 500) return false
        if (p.errors + 1 < MAX_ERRORS) {
            synchronized(lock) { queue = queue.copy(ops = queue.ops.map { if (it.seq == p.seq) it.copy(errors = p.errors + 1) else it }) }
            throw IOException("服务端出错（${r.code}）")
        }
        reject(p, op, "服务端出错（${r.code}）")
        return true
    }

    /** 4xx：有的其实是「早就办好了」 */
    private suspend fun refused(p: Pending, op: Op, r: Reply, wasTried: Boolean) {
        val gone = r.code == 404
        val already = when (op) {
            is Op.DeleteTask, is Op.DeleteStep, is Op.DeleteList -> gone
            is Op.AddStep, is Op.CreateList -> r.code == 409                             // 上次其实建成了，回音丢了
            is Op.PatchTask -> wasTried && r.code == 400 && "postpone" in op.fields      // 同上：已经挪走了，再推就「不是今天的任务」
            else -> false
        }
        if (already) { wantFull = true; return finish(p, null, Outcome.Ok(null)) }
        if (op is Op.CreateTask && r.code == 409) {
            val t = api.call("GET", "/api/tasks/${op.id}", null, cookie())
            if (t.ok) return accept(p, op, t.json!!)
            if (hiccup(p, op, t)) return  // 没拿到不等于没建成：当成「不收」，后面给它加的步骤会跟着一起扔掉
        }
        if (op is Op.CreateTask && gone && "list_id" in op.fields) {
            // 那个清单在别处删了：任务别丢，放进默认清单
            val op2 = op.copy(fields = JsonObject(op.fields - "list_id"))
            synchronized(lock) { queue = queue.copy(ops = queue.ops.map { if (it.seq == p.seq) it.copy(op = op2) else it }); publish() }
            wantFull = true
            return
        }
        reject(p, op, r.message)
    }

    private fun accept(p: Pending, op: Op, json: JsonElement) {
        val merge: (Data) -> Data = { d ->
            try { d.merge(op, json) } catch (e: Exception) { log("回包合不进去：$e"); wantFull = true; d.apply(p) }
        }
        finish(p, merge, Outcome.Ok(json))
    }

    private fun finish(p: Pending, merge: ((Data) -> Data)?, out: Outcome) {
        val ds = synchronized(lock) {
            if (queue.ops.none { it.seq == p.seq }) return  // 发的路上退出登录了
            if (merge != null) base = base?.let(merge)
            queue = queue.copy(ops = queue.ops.filter { it.seq != p.seq })
            publish()
            waiting.remove(p.seq)
        }
        ds?.forEach { it.complete(out) }
        saveSoon()
    }

    private fun reject(p: Pending, op: Op, why: String) {
        log("服务端不收 ${op.request().run { "$method $path" }}：$why")  // 路径里只有编号：任务标题别进系统日志
        val ds = synchronized(lock) {
            if (queue.ops.none { it.seq == p.seq }) return
            val text = p.op.describe(view)
            // 任务没建成：后面改它、给它加步骤的也都没用了
            val dead = queue.ops.filter { it.seq == p.seq || (op is Op.CreateTask && it.op.taskId == op.id) }.map { it.seq }.toSet()
            queue = queue.copy(ops = queue.ops.filter { it.seq !in dead },
                failures = (queue.failures + Failure(clock(), text, why)).takeLast(50))
            wantFull = true
            publish()
            dead.flatMap { waiting.remove(it) ?: emptyList() }
        }
        ds.forEach { it.complete(Outcome.Rejected(why)) }
        saveSoon()
    }

    // ---------- 预览（规则只在服务端算，所以要有网） ----------

    private suspend fun ask(path: String, body: JsonObject): JsonObject {
        val who = synchronized(lock) { session }
        val r = api.call("POST", path, body, who.cookie)
        if (r.code == 401) { expire(who); throw IOException("登录过期了") }
        if (r.code in 400..499) throw Refused(r.message)
        if (!r.ok) throw IOException(r.message)
        return r.json as JsonObject
    }

    private fun JsonObject.texts(k: String) = (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull ?: ""

    suspend fun previewRepeat(rule: JsonObject, from: String): RepeatPreview {
        val o = ask("/api/repeat/preview", obj("rule" to rule, "base" to from))
        return RepeatPreview(o.text("text"), o.texts("dates"))
    }

    /** 先把手上的改动发完再问：服务端是按它那边的样子算的 */
    suspend fun previewPostpone(ids: List<String>, to: String): Map<String, PostponePreview> {
        val who = synchronized(lock) { session }
        net.withLock { try { flush() } catch (e: AuthLost) { expire(who); throw IOException("登录过期了") } }
        if (wantFull) kick()
        val o = ask("/api/postpone/preview", obj("ids" to ids, "to" to to))
        fun v(e: JsonElement?) = if (e == null || e is JsonNull) null else (e as JsonObject).let { PostponeView(it.text("repeat_text"), it.texts("next")) }
        return (o["tasks"] as JsonObject).mapValues { (_, x) -> (x as JsonObject).let { PostponePreview(v(it["keep"]), v(it["shift"])) } }
    }

    // ---------- 登录 ----------

    /** 机器人的 @用户名（登录页提示「先给它发 /start」），拿不到回空串 */
    suspend fun botName(): String = try {
        ((api.call("GET", "/api/auth/bot").json as? JsonObject)?.get("username") as? JsonPrimitive)?.contentOrNull ?: ""
    } catch (e: IOException) { "" }

    /** 回 null = 发出去了，否则是给人看的原因。[nonce]：要码、验码带同一个随机串，服务端靠它认是谁要的码，别人猜错作废不了 */
    suspend fun sendCode(account: String, nonce: String): String? = try {
        val r = api.call("POST", "/api/auth/send-code", obj("tg_account" to account.trim(), "nonce" to nonce))
        if (r.ok) null else r.message
    } catch (e: IOException) { reason(e) }

    suspend fun login(account: String, code: String, nonce: String): String? {
        val r = try {
            api.call("POST", "/api/auth/verify-code", obj("tg_account" to account.trim(), "code" to code.trim(), "nonce" to nonce))
        } catch (e: IOException) { return reason(e) }
        if (!r.ok) return r.message
        val cookie = r.setCookie ?: return "登录没成：服务端没给登录凭证"
        synchronized(lock) {
            if (base?.me?.id != norm(account)) reset()  // 换了个人：上一个人的数据和没发的改动不能带过来
            session = Session(account.trim(), cookie, Auth.OK)
            publish()
        }
        retries = 0
        refresh()
        save()
        return null
    }

    fun logout() {
        synchronized(lock) { reset(); session = Session(account = session.account); publish() }
        flags(false, null)
        saveSoon()
    }

    private fun reset() {
        base = null
        queue = Queue(seq = queue.seq)
        waiting.values.flatten().forEach { it.complete(Outcome.Rejected("退出登录了")) }
        waiting.clear()
    }

    companion object {
        const val MAX_ERRORS = 5
        /** 跟服务端 access.norm 一样：数据库里的用户 id */
        fun norm(account: String) = account.trim().removePrefix("@").lowercase()
    }
}
