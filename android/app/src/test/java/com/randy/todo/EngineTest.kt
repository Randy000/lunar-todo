package com.randy.todo

import com.randy.todo.core.*
import com.randy.todo.ui.Custom
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import kotlin.random.Random

/** 同步引擎对着真后端（android/tools/devserver.py 起的 Flask）跑：离线、回音丢了、被杀、两边同时改，最后都要跟服务端一样 */
class EngineTest {
    class Memory : Disk {
        val files = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(name: String) = files[name]
        override fun write(name: String, text: String) { files[name] = text }
        override fun delete(name: String) { files.remove(name) }
    }

    enum class Net { OK, OFFLINE, LOST }  // LOST：服务端收下了，回音丢了

    class Flaky(private val inner: Api) : Api {
        @Volatile var net: () -> Net = { Net.OK }
        /** 回包到了先扣着（测「拉的路上又改了」） */
        @Volatile var hold: (suspend (String, String) -> Unit)? = null
        /** 服务端抖一下：不真发，直接回这个 */
        @Volatile var fake: ((String, String) -> Reply?)? = null
        val calls = java.util.Collections.synchronizedList(ArrayList<String>())
        override suspend fun call(method: String, path: String, body: JsonObject?, cookie: String?): Reply {
            val n = net()
            if (n == Net.OFFLINE) throw java.net.UnknownHostException("没网")
            calls += "$method $path"
            fake?.invoke(method, path)?.let { return it }
            val r = inner.call(method, path, body, cookie)
            hold?.invoke(method, path)
            if (n == Net.LOST) throw IOException("回音丢了")
            return r
        }
    }

    companion object {
        const val ME = "999999999"
        const val NONCE = "engine-test"
        const val OTHER = "111111111"
        lateinit var server: Process
        lateinit var url: String
        val direct by lazy { HttpApi(url, "todo-test") }

        @BeforeClass @JvmStatic fun up() {
            val repo = System.getProperty("repo")!!
            val port = ServerSocket(0).use { it.localPort }
            url = "http://127.0.0.1:$port"
            server = ProcessBuilder("$repo/.venv/bin/python", "$repo/android/tools/devserver.py", "$port").redirectErrorStream(true)
                .redirectOutput(java.io.File("/dev/null")).start()
            runBlocking { withTimeout(20_000) { while (runCatching { direct.call("GET", "/healthz").ok }.getOrDefault(false).not()) delay(100) } }
        }

        @AfterClass @JvmStatic fun down() { server.destroy(); server.waitFor() }

        suspend fun code() = (direct.call("GET", "/__dev/code").json as JsonObject)["code"]!!.jsonPrimitive.content
    }

    private val api = Flaky(direct)
    private var disk = Memory()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now: () -> Long = { System.currentTimeMillis() / 1000 }
    private var cookie = ""
    private var version = 1

    private fun engine() = Engine(api, disk, scope, Dispatchers.IO, { now() }, listOf(30, 60), version = version).also { it.active = true; it.start() }

    private suspend fun signIn(e: Engine, who: String = ME) {
        assertNull(e.sendCode(who, NONCE))
        assertNull(e.login(who, code(), NONCE))
        e.state.first { it.data != null }
        cookie = e.state.value.session.cookie
    }

    /** 等队列发完、底稿也是新的 */
    private suspend fun settle(e: Engine) = withTimeout(60_000) {
        while (!(e.sync(full = true) && e.state.value.pending == 0)) delay(20)
    }

    private suspend fun web(method: String, path: String, body: JsonObject? = null): JsonObject {
        val r = direct.call(method, path, body, cookie)
        check(r.ok) { "$method $path → ${r.code} ${r.message}" }
        return r.json as JsonObject
    }
    private suspend fun truth() = Data(J.decodeFromJsonElement<Snapshot>(web("GET", "/api/bootstrap")))

    private fun flat(d: Data) = listOf(d.me, d.lists.sortedBy { it.id }) + d.tasks.values.sortedBy { it.id }.map { t -> t.copy(steps = t.steps.sortedBy { it.id }) }
    private suspend fun assertSame(e: Engine) = assertEquals(flat(truth()).joinToString("\n"), flat(e.state.value.data!!).joinToString("\n"))

    private val Engine.data get() = state.value.data!!
    private fun Engine.find(title: String) = data.tasks.values.first { it.title == title }
    private fun Engine.add(title: String, vararg f: Pair<String, Any?>): String {
        val id = newId()
        edit(Op.CreateTask(id, obj("title" to title, *f)))
        return id
    }

    /** 杀进程：同一块盘上起一个新的 */
    private suspend fun restart(e: Engine): Engine {
        e.save()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return engine().also { it.awaitReady() }
    }

    /** 登录在服务端那边已经过期了、手机还不知道：重开 app */
    private suspend fun restartExpired(e: Engine): Engine {
        e.save()
        val s = J.decodeFromString<Session>(disk.files["session.json"]!!)
        disk.files["session.json"] = J.encodeToString(Session.serializer(), s.copy(cookie = "expired"))
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return engine().also { it.awaitReady() }
    }

    @Before fun clean() = runBlocking {
        val e = engine()
        signIn(e)
        val d = truth()
        d.userLists.forEach { web("DELETE", "/api/lists/${it.id}") }
        d.tasks.values.filter { it.listId == d.defaultList!!.id }.forEach { web("DELETE", "/api/tasks/${it.id}") }
        web("PATCH", "/api/settings", obj("lunar" to true))
        e.logout()
        e.save()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        disk = Memory()
        api.calls.clear()
    }

    @After fun stop() { scope.cancel() }

    @Test fun login() = runBlocking<Unit> {
        val e = engine()
        e.awaitReady()
        assertEquals(Auth.OUT, e.state.value.session.auth)
        assertEquals("todo_dev_bot", e.botName())
        assertEquals("无法发送", e.sendCode("222222222", NONCE))
        suspend fun wrong() = "000000".takeIf { it != code() } ?: "111111"
        assertNull(e.sendCode(ME, NONCE))
        assertEquals("验证码错误或已过期", e.login(ME, wrong(), NONCE))
        assertEquals("验证码错误或已过期", e.login(ME, code(), NONCE))  // 自己猜错，这个码就作废
        assertNull(e.sendCode(ME, NONCE))
        assertEquals(401, direct.call("POST", "/api/auth/verify-code", obj("tg_account" to ME, "code" to wrong())).code)
        assertNull(e.login(ME, code(), NONCE))  // 别人拿着我的号猜错，作废不了我的
        signIn(e)
        assertEquals("任务", e.data.listName(e.data.defaultList!!.id))
        e.add("一条")
        settle(e)
        assertSame(e)
        val e2 = restart(e)   // 重开：不联网也看得到
        api.net = { Net.OFFLINE }
        assertEquals("一条", e2.data.tasks.values.single().title)
        assertEquals(Auth.OK, e2.state.value.session.auth)
    }

    @Test fun offlineEditsSurviveRestartAndReachServer() = runBlocking<Unit> {
        var e = engine()
        signIn(e)
        val today = e.state.value.today
        val rep = web("POST", "/api/tasks", obj("title" to "每天跑步", "due" to today, "repeat" to obj("freq" to "day"), "remind_at" to "${today}T07:00"))["id"]!!.jsonPrimitive.content
        settle(e)
        api.net = { Net.OFFLINE }
        val lid = newId()
        e.edit(Op.CreateList(lid, "旅行", "teal"))
        val id = e.add("订酒店", "list_id" to lid, "my_day" to true, "importance" to 2)
        val (s1, s2) = newId() to newId()
        e.edit(Op.AddStep(id, s1, "比价"))
        e.edit(Op.AddStep(id, s2, "付款"))
        e.edit(Op.PatchStep(id, s1, obj("done" to true)))
        e.edit(Op.Reorder("steps", listOf(s2, s1), id))
        e.edit(Op.PatchTask(id, obj("note" to "靠")))
        e.edit(Op.PatchTask(id, obj("note" to "靠近车站")))
        e.edit(Op.PatchTask(rep, obj("completed" to true)))
        e.edit(Op.Settings(obj("lunar" to false)))
        assertEquals("连着打的备注并成一次", 9, e.state.value.pending)
        e.sync()
        assertEquals("连不上网", e.state.value.offline)
        e = restart(e)
        assertEquals("没发出去的都还在", 9, e.state.value.pending)
        val t = e.find("订酒店")
        assertEquals(listOf("付款", "比价"), t.sortedSteps().map { it.title })
        assertEquals(today, t.myDay)
        assertFalse(e.data.lunarOn)
        assertTrue(Lens(e.data, today, WebParityTest.alpha).tasks(View.MyDay).done.any { it.id == rep })
        api.net = { Net.OK }
        settle(e)
        assertSame(e)
        assertEquals("完成重复任务，服务端排了下一次", addDays(today, 1), e.data.tasks.values.single { it.title == "每天跑步" && it.isOpen }.due)
        assertEquals("旅行", e.data.listName(e.find("订酒店").listId))
        assertNull(e.state.value.offline)
    }

    @Test fun editReturnsServerReply() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val today = e.state.value.today
        val id = e.add("周会", "due" to today, "repeat" to obj("freq" to "day"))
        val out = e.edit(Op.PatchTask(id, obj("completed" to true))).await() as Outcome.Ok
        assertEquals(addDays(today, 1), out.json!!.jsonObject["created"]!!.jsonObject["due"]!!.jsonPrimitive.content)
        assertEquals("下一次当场就在本地了", 2, e.data.tasks.size)
        e.edit(Op.PatchTask(id, obj("completed" to false))).await()
        assertEquals("取消完成：下一次收回", 1, e.data.tasks.size)
        settle(e)
        assertSame(e)
    }

    @Test fun everyOpSurvivesLostReply() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val today = e.state.value.today
        var lose = true
        api.net = { if (lose) Net.LOST.also { lose = false } else Net.OK }  // 每次改动头一回发都丢回音，第二回才通
        suspend fun go(op: Op) { lose = true; e.edit(op); withTimeout(20_000) { e.state.first { it.pending == 0 } } }
        val (a, b, l, s) = List(4) { newId() }
        go(Op.CreateList(l, "清单"))
        go(Op.CreateTask(a, obj("title" to "甲", "due" to today, "repeat" to obj("freq" to "day"))))
        go(Op.CreateTask(b, obj("title" to "乙", "list_id" to l, "due" to today)))
        go(Op.AddStep(a, s, "步骤"))
        go(Op.PatchStep(a, s, obj("title" to "步骤一", "done" to true)))
        go(Op.PatchTask(b, obj("postpone" to "keep")))
        go(Op.PatchTask(a, obj("completed" to true)))
        go(Op.Reorder("lists", listOf(l)))
        go(Op.Settings(obj("sound" to false)))
        go(Op.PatchList(l, obj("name" to "改名")))
        lose = false
        settle(e)
        assertEquals(emptyList<Failure>(), e.state.value.failures)
        assertEquals(addDays(today, 1), e.find("乙").due)
        assertEquals("没有建重", 1, e.data.tasks.values.count { it.title == "甲" && !it.isOpen })
        assertEquals("下一次只有一条", 1, e.data.tasks.values.count { it.title == "甲" && it.isOpen })
        assertEquals(1, e.data.tasks.getValue(a).steps.size)
        assertSame(e)
        go(Op.DeleteStep(a, s)); go(Op.DeleteTask(a)); go(Op.DeleteList(l))
        lose = false
        settle(e)
        assertEquals(emptyList<Failure>(), e.state.value.failures)
        assertSame(e)
    }

    /** 网页 2026-11-30 那个坑：拉的路上勾掉一条，拉回来的是勾之前的样子，勾掉的不能冒回来 */
    @Test fun editWhileFetching() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val id = e.add("马上勾")
        settle(e)
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.hold = { _, path -> if (path == "/api/bootstrap" && !arrived.isCompleted) { arrived.complete(Unit); release.await() } }
        e.refresh()
        arrived.await()
        e.edit(Op.PatchTask(id, obj("completed" to true)))
        val seen = ArrayList<Boolean>()
        val watch = launch(Dispatchers.Default) { e.state.collect { s -> s.data?.tasks?.get(id)?.let { seen += it.isOpen } } }
        delay(50)
        release.complete(Unit)
        settle(e)
        watch.cancel()
        assertTrue(seen.isNotEmpty())
        assertTrue("勾掉的又冒回来了", seen.none { it })
        assertSame(e)
    }

    @Test fun rejectedEditIsReportedAndRolledBack() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val id = e.add("好好的")
        settle(e)
        val out = e.edit(Op.PatchTask(id, obj("title" to "长".repeat(300)))).await()
        assertTrue((out as Outcome.Rejected).why.contains("255"))
        settle(e)
        assertEquals("好好的", e.data.tasks.getValue(id).title)
        assertEquals(1, e.state.value.failures.size)
        // 任务没建成：后面跟着它的改动也一起扔，不再各报一条
        api.net = { Net.OFFLINE }
        val bad = newId()
        e.edit(Op.CreateTask(bad, obj("title" to "坏", "due" to "1800-01-01")))
        e.edit(Op.AddStep(bad, newId(), "没用"))
        e.edit(Op.PatchTask(bad, obj("importance" to 1)))
        api.net = { Net.OK }
        settle(e)
        assertEquals(2, e.state.value.failures.size)
        assertEquals("新建「坏」", e.state.value.failures.last().what)
        assertNull(e.data.tasks[bad])
        assertSame(e)
        val e2 = restart(e)
        assertEquals("重开还看得到没存上的", 2, e2.state.value.failures.size)
        e2.dismissFailures()
        assertEquals(0, e2.state.value.failures.size)
    }

    @Test fun listDeletedElsewhereKeepsTheTask() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val lid = newId()
        e.edit(Op.CreateList(lid, "要没了"))
        settle(e)
        api.net = { Net.OFFLINE }
        e.add("别丢", "list_id" to lid)
        web("DELETE", "/api/lists/$lid")
        api.net = { Net.OK }
        settle(e)
        assertEquals(e.data.defaultList!!.id, e.find("别丢").listId)
        assertSame(e)
    }

    @Test fun expiredLoginKeepsEverything() = runBlocking<Unit> {
        var e = engine()
        signIn(e)
        e.add("过期前")
        settle(e)
        e = restartExpired(e)
        e.add("过期后")
        withTimeout(5000) { e.state.first { it.session.auth == Auth.EXPIRED } }
        assertEquals(1, e.state.value.pending)
        assertEquals(2, e.data.tasks.size)
        signIn(e)
        settle(e)
        assertEquals(setOf("过期前", "过期后"), truth().tasks.values.map { it.title }.toSet())
        // 换一个人登录：上一个人的东西不能带过来，也不能发到新账号里
        api.net = { Net.OFFLINE }
        e.add("只属于前一个人")
        api.net = { Net.OK }
        signIn(e, OTHER)
        settle(e)
        assertEquals(OTHER, e.data.me.id)
        assertTrue(truth().tasks.values.none { it.title == "只属于前一个人" })
        assertSame(e)
    }

    /** 预览碰到登录过期：当场就得知道，不能只当没连上网 */
    @Test fun previewFindsExpiredLogin() = runBlocking<Unit> {
        var e = engine()
        signIn(e)
        settle(e)
        e = restartExpired(e)
        assertEquals(Auth.OK, e.state.value.session.auth)
        val err = runCatching { e.previewRepeat(obj("freq" to "day"), e.state.value.today) }.exceptionOrNull()
        assertTrue("$err", err is IOException)
        assertEquals(Auth.EXPIRED, e.state.value.session.auth)
    }

    /** 旧请求的「登录过期」回来晚了，人已经退出 / 重新登录好了：不能把现在的打回过期 */
    @Test fun lateExpiryIsIgnored() = runBlocking<Unit> {
        var e = engine()
        for (again in listOf(false, true)) {
            signIn(e)
            settle(e)
            e = restartExpired(e)
            val arrived = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            api.hold = { _, path -> if (path == "/api/bootstrap" && !arrived.isCompleted) { arrived.complete(Unit); release.await() } }
            e.refresh()
            withTimeout(10_000) { arrived.await() }
            e.logout()
            if (again) { assertNull(e.sendCode(ME, NONCE)); assertNull(e.login(ME, code(), NONCE)) }
            release.complete(Unit)
            if (again) withTimeout(10_000) { e.state.first { it.data != null } } else delay(300)
            assertEquals(if (again) Auth.OK else Auth.OUT, e.state.value.session.auth)
        }
    }

    /** 点了「推迟」、前面的改动还在发，这时退出登录：没带凭证问回来的 401 不是「登录过期」 */
    @Test fun logoutWhilePreviewing() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val id = e.add("每天", "due" to e.state.value.today, "repeat" to obj("freq" to "day"))
        settle(e)
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.hold = { m, _ -> if (m == "PATCH" && !arrived.isCompleted) { arrived.complete(Unit); release.await() } }
        e.edit(Op.PatchTask(id, obj("note" to "还在路上")))
        withTimeout(10_000) { arrived.await() }
        val asking = async(Dispatchers.Default) { runCatching { e.previewPostpone(listOf(id), "tomorrow") } }
        delay(200)  // 等它排到那条改动后面
        e.logout()
        release.complete(Unit)
        val err = asking.await().exceptionOrNull()
        assertTrue("$err", err is IOException)
        assertTrue("没走到要测的地方", "POST /api/postpone/preview" in api.calls)
        assertEquals(Auth.OUT, e.state.value.session.auth)
    }

    /** 升级后头一次同步整份拉：旧版存的底稿缺新加的字段（1.0 没有跟进的 next，剩下的跟进就一次都不响），只问流水补不回来 */
    @Test fun upgradeFetchesInFullOnce() = runBlocking<Unit> {
        var e = engine()
        signIn(e)
        val t0 = System.currentTimeMillis() / 1000
        web("POST", "/api/tasks", obj("title" to "设的时候就过了点", "remind_at" to minuteAt(t0 - 75 * 60, truth().zone), "follow_up" to obj("every" to 30, "times" to 6)))
        settle(e)
        assertEquals(4, e.data.ringTimes(t0, 99).size)
        e.save()
        disk.files["base.json"] = disk.files["base.json"]!!.replace(Regex(",\"next\":\"[^\"]*\""), "")
        version++
        e = restart(e)
        assertEquals("没走到要测的地方", 0, e.data.ringTimes(t0, 99).size)
        assertTrue(e.poll())
        assertEquals(4, e.data.ringTimes(t0, 99).size)
        assertSame(e)
        e = restart(e)
        api.calls.clear()
        assertTrue(e.poll())
        assertEquals("只有头一次整份拉", listOf("GET /api/changes?since=${e.data.cursor}&limit=1"), api.calls.toList())
    }

    /** 任务建成了、回音丢了；重发回 409，去拿那条时服务端又抖了一下：留着再来，后面给它加的步骤不能跟着扔 */
    @Test fun createRecoverySurvivesHiccup() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        settle(e)
        api.net = { Net.OFFLINE }
        val id = e.add("离线建的")
        e.edit(Op.AddStep(id, newId(), "后面加的步骤"))
        var lose = true
        var hiccups = 2
        api.net = { if (lose) Net.LOST.also { lose = false } else Net.OK }
        api.fake = { m, path -> if (m == "GET" && path == "/api/tasks/$id" && hiccups-- > 0) Reply(500, null) else null }
        settle(e)
        assertTrue("没走到要测的地方", hiccups < 2)
        assertEquals(emptyList<Failure>(), e.state.value.failures)
        assertEquals(listOf("后面加的步骤"), truth().tasks.getValue(id).steps.map { it.title })
        assertSame(e)
    }

    @Test fun pollFetchesOnlyWhenSomethingChanged() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        settle(e)
        api.calls.clear()
        assertTrue(e.poll())
        assertEquals(listOf("GET /api/changes?since=${e.data.cursor}&limit=1"), api.calls.toList())
        web("POST", "/api/tasks", obj("title" to "网页加的"))
        assertTrue(e.poll())
        assertEquals("网页加的", e.data.tasks.values.single().title)
    }

    /** 切回 app：刚整份拉过也要问一句（几秒前在网页上加的提醒不能漏），过了时限整份拉（清单、设置不进流水） */
    @Test fun refreshAsksEvenWhenFresh() = runBlocking<Unit> {
        var ahead = 0L
        now = { System.currentTimeMillis() / 1000 + ahead }
        val e = engine()
        signIn(e)
        settle(e)
        web("POST", "/api/tasks", obj("title" to "几秒前加的"))
        e.refresh(fullAge = 300)
        withTimeout(10_000) { e.state.first { it.data!!.tasks.size == 1 } }
        web("PATCH", "/api/settings", obj("lunar" to false))
        api.calls.clear()
        e.refresh(fullAge = 300)
        withTimeout(10_000) { while (api.calls.isEmpty() || e.state.value.syncing) delay(10) }
        assertEquals(listOf("GET /api/changes?since=${e.data.cursor}&limit=1"), api.calls.toList())
        ahead = 301
        e.refresh(fullAge = 300)
        withTimeout(10_000) { e.state.first { !it.data!!.lunarOn } }
        // 问的时候没网：网一通要补问，不能当问过了
        api.net = { Net.OFFLINE }
        web("POST", "/api/tasks", obj("title" to "断网时加的"))
        e.refresh(fullAge = 300)
        withTimeout(10_000) { e.state.first { it.offline != null } }
        api.net = { Net.OK }
        withTimeout(10_000) { e.state.first { it.data!!.tasks.size == 2 } }
    }

    @Test fun midnightRestates() {
        val me = Me("1")
        val l = TodoList("list-default", "任务", isDefault = true)
        fun base(vararg t: Task) = Data(me, listOf(l), t.associateBy { it.id }, 0)
        fun p(op: Op, day: String = "2026-12-15") = Pending(1, day, 0, op)
        val due = Task("a", l.id, "甲", due = "2026-12-14")
        val pinned = Task("b", l.id, "乙", myDay = "2026-12-15")
        val post = Op.PatchTask("a", obj("postpone" to "shift"))
        assertEquals("当天发：原样", post, restate(p(post), "2026-12-15", base(due)))
        assertEquals("过了零点：昨天说的明天就是今天", Op.PatchTask("a", obj("postpone" to "shift", "postpone_to" to "today")), restate(p(post), "2026-12-16", base(due)))
        assertEquals(Op.PatchTask("b", obj("my_day" to true)), restate(p(Op.PatchTask("b", obj("postpone" to "keep"))), "2026-12-16", base(pinned)))
        val rings = { at: String -> restate(p(Op.PatchTask("b", obj("postpone" to "keep"))), "2026-12-16", base(pinned.copy(remindAt = at))) }
        assertEquals("提醒跟着挪", Op.PatchTask("b", obj("my_day" to true, "remind_at" to "2026-12-16T20:00")), rings("2026-12-15T20:00"))
        assertEquals("以后的提醒不动", Op.PatchTask("b", obj("my_day" to true)), rings("2026-12-18T20:00"))
        assertNull("隔了两天：那个「明天」也过了", restate(p(Op.PatchTask("b", obj("postpone" to "keep"))), "2026-12-17", base(pinned)))
        assertNull(restate(p(Op.PatchTask("b", obj("my_day" to true))), "2026-12-16", base(pinned)))
        assertEquals(Op.CreateTask("c", obj("title" to "丙")), restate(p(Op.CreateTask("c", obj("title" to "丙", "my_day" to true))), "2026-12-16", base()))
        val off = Op.PatchTask("b", obj("my_day" to false))
        assertEquals(off, restate(p(off), "2026-12-16", base(pinned)))
    }

    /** 夜里没网点的「推迟到明天」，过了零点才发出去：服务端那份跟手机上当时看到的一样，提醒也挪了 */
    @Test fun postponeAcrossMidnight() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val z = truth().zone
        val today = dateAt(System.currentTimeMillis() / 1000, z)
        val yesterday = addDays(today, -1)
        val id = web("POST", "/api/tasks", obj("title" to "乙", "my_day" to true, "remind_at" to "${yesterday}T20:00"))["id"]!!.jsonPrimitive.content
        settle(e)
        val want = today to "${today}T20:00"
        api.net = { Net.OFFLINE }
        now = { epochOf("${yesterday}T23:30", z) }
        e.edit(Op.PatchTask(id, obj("postpone" to "keep")))
        assertEquals(want, e.data.tasks.getValue(id).run { myDay to remindAt })
        now = { System.currentTimeMillis() / 1000 }
        api.net = { Net.OK }
        settle(e)
        assertEquals(want, truth().tasks.getValue(id).run { myDay to remindAt })
        assertSame(e)
    }

    /** 昨天的每日任务今天才勾：服务端排出今天这条，提醒和头几次跟进已经过了点 → 不能一勾完就响 */
    @Test fun nextOneDoesNotRingForThePast() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val z = truth().zone
        val t0 = System.currentTimeMillis() / 1000
        val at = minuteAt(t0 - 75 * 60, z)
        assumeTrue("零点刚过，凑不出来", at.substring(0, 10) == dateAt(t0, z))
        val y = addDays(dateAt(t0, z), -1)
        val id = web("POST", "/api/tasks", obj("title" to "吃药", "due" to y, "repeat" to obj("freq" to "day"), "remind_at" to y + at.substring(10),
            "follow_up" to obj("every" to 30, "times" to 4)))["id"]!!.jsonPrimitive.content
        settle(e)
        e.edit(Op.PatchTask(id, obj("completed" to true))).await()
        val next = e.data.tasks.values.single { it.isOpen }
        assertEquals(at, next.remindAt)
        val log = RingLog(since = t0 - 48 * 3600)
        assertEquals(emptyList<Ring>(), e.data.ringsDue(log, t0))
        assertEquals("没过点的照响", next.followUp!!.at[2], e.data.ringsDue(log, t0 + 16 * 60).single().time)
    }

    /** 「自定义重复」手上就说不行的，跟服务端说的一字不差；手上放过去的，服务端都收 */
    @Test fun repeatCheckMatchesServer() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val s = Custom.of("2026-12-16", null)
        val all = listOf(s, s.copy(weekdays = emptySet()), s.copy(unit = "day"), s.copy(unit = "day", every = 99), s.copy(unit = "month", day = 31), s.copy(tab = "workday"),
            s.copy(tab = "lunar"), s.copy(tab = "lunar", ldays = emptySet()), s.copy(tab = "lunar", ldays = setOf(1, 30)), s.copy(tab = "term", weekdays = emptySet(), ldays = emptySet())) +
            (1..12).flatMap { m -> (28..31).map { s.copy(unit = "year", month = m, day = it) } + s.copy(tab = "lunar", lunit = "year", lmonth = m, lday = 30, leap = true) }
        for (c in all) {
            val server = try { e.previewRepeat(c.rule(), "2026-12-16"); null } catch (x: Refused) { x.message }
            assertEquals("${c.rule()}", server, c.bad())
        }
        assertEquals(setOf("星期至少选一个", "农历日至少选一个", "2 月没有 30 日"), all.mapNotNull { it.bad() }.toSet().intersect(setOf("星期至少选一个", "农历日至少选一个", "2 月没有 30 日")))
    }

    // ---------- 随机混战 ----------

    private val words = listOf("买菜", "洗车", "Backup", "报税", "浇花", "看牙")

    /** 照现在画面上有的东西，随手改一下（界面上点得出来的那些） */
    private fun randomOp(r: Random, d: Data, today: String): Op? {
        val t = d.tasks.values.randomOrNull(r)
        val lists = d.lists
        val lens = Lens(d, today, WebParityTest.alpha)
        val day = addDays(today, r.nextInt(-4, 8))
        fun patch(vararg kv: Pair<String, Any?>) = t?.let { Op.PatchTask(it.id, obj(*kv)) }
        return when (r.nextInt(23)) {
            0, 1, 2 -> Op.CreateTask(newId(), obj(*listOfNotNull("title" to words.random(r) + r.nextInt(100), ("list_id" to lists.random(r).id).takeIf { r.nextBoolean() },
                ("my_day" to true).takeIf { r.nextInt(4) == 0 }, ("due" to day).takeIf { r.nextBoolean() }, ("importance" to r.nextInt(3)).takeIf { r.nextBoolean() },
                ("repeat" to obj("freq" to "week", "weekdays" to listOf(1, 3))).takeIf { r.nextInt(5) == 0 }).toTypedArray()))
            3 -> patch("title" to words.random(r))
            4 -> patch("note" to "备注 ${r.nextInt(9)}")
            5 -> patch("importance" to r.nextInt(3))
            6 -> patch("my_day" to r.nextBoolean())
            7 -> patch("due" to day)
            8 -> patch("due" to null)
            9 -> patch("remind_at" to "${day}T${pad2(r.nextInt(24))}:30")
            10 -> patch("remind_at" to null)
            11 -> patch("repeat" to listOf(obj("freq" to "day", "every" to 2), obj("freq" to "lunar_month", "ldays" to listOf(1, 15)), null).random(r))
            12, 13 -> patch("completed" to (t?.isOpen ?: true))
            14 -> patch("list_id" to lists.random(r).id)
            15 -> t?.takeIf { lens.canPostpone(it) }?.let { patch("postpone" to listOf("keep", "shift").random(r)) }
            16 -> t?.takeIf { lens.isOverdue(it) }?.let { patch("postpone" to "keep", "postpone_to" to "today") }
            17 -> t?.let { Op.AddStep(it.id, newId(), "步骤 ${r.nextInt(9)}") }
            18 -> t?.steps?.randomOrNull(r)?.let { s -> if (r.nextInt(3) == 0) Op.DeleteStep(t.id, s.id) else Op.PatchStep(t.id, s.id, obj("done" to !s.done)) }
            19 -> if (r.nextInt(3) == 0) t?.let { Op.DeleteTask(it.id) } else if (r.nextInt(4) == 0 && d.userLists.isNotEmpty()) Op.DeleteList(d.userLists.random(r).id) else null
            20 -> if (lists.size < 5) Op.CreateList(newId(), "清单 ${r.nextInt(9)}") else Op.PatchList(d.userLists.random(r).id, obj("sort" to listOf("", "due", "alpha").random(r)))
            21 -> patch("day_part" to listOf("morning", "noon", "afternoon", "evening", "none", null).random(r))
            else -> when (r.nextInt(3)) {
                0 -> lens.tasks(View.MyDay).open.map { it.id }.takeIf { it.size > 1 }?.let { Op.Reorder("myday", it.shuffled(r)) }
                1 -> lists.random(r).let { l -> d.tasks.values.filter { it.listId == l.id && it.isOpen }.map { it.id }.takeIf { it.size > 1 }?.let { Op.Reorder("tasks", it.shuffled(r), l.id) } }
                else -> t?.steps?.map { it.id }?.takeIf { it.size > 1 }?.let { Op.Reorder("steps", it.shuffled(r), t.id) }
            }
        }
    }

    @Test fun chaosConverges() = runBlocking<Unit> {
        for (seed in 1..6) {
            val r = Random(seed)
            disk = Memory()
            scope.cancel(); scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            api.net = { Net.OK }
            var e = engine()
            signIn(e)
            val bad = Random(seed * 31)
            api.net = { synchronized(bad) { when (bad.nextInt(10)) { 0, 1 -> Net.OFFLINE; 2, 3 -> Net.LOST; else -> Net.OK } } }
            repeat(150) { i ->
                randomOp(r, e.data, e.state.value.today)?.let { e.edit(it) }
                if (r.nextInt(6) == 0) randomOp(r, truth(), e.state.value.today)?.request()?.let { q -> direct.call(q.method, q.path, q.body, cookie) }  // 网页那边同时也在改
                if (r.nextInt(12) == 0) e.refresh()
                if (r.nextInt(40) == 0) e = restart(e)
                if (r.nextInt(5) == 0) delay(r.nextLong(30))
            }
            api.net = { Net.OK }
            settle(e)
            assertSame(e)
            // 两边同时改，有些改动注定落空（那条在网页上删了 / 已经推迟过）；不该有别的
            val odd = e.state.value.failures.filterNot { f -> listOf("找不到", "不在这", "不用推迟", "已经完成了").any { it in f.why } }
            assertEquals("seed $seed", emptyList<Failure>(), odd)
        }
    }

    /** 先改本地的那份样子，跟服务端改完的一样（规则、下一次这些只有服务端会算的除外）：不然联网那一下画面会跳 */
    @Test fun localGuessMatchesServer() = runBlocking<Unit> {
        val e = engine()
        signIn(e)
        val today = e.state.value.today
        for ((i, d) in listOf(-1, 0, 0, 1).withIndex())  // 带跟进的（app 里设不了，智能体会设）
            web("POST", "/api/tasks", obj("title" to "跟进$i", "my_day" to true, "remind_at" to "${addDays(today, d)}T${pad2(6 * i)}:30", "follow_up" to obj("every" to 240, "times" to 5)))
        settle(e)
        val r = Random(7)
        var compared = 0
        repeat(260) {
            val op = randomOp(r, e.data, e.state.value.today) ?: return@repeat
            api.net = { Net.OFFLINE }
            e.edit(op)
            val guess = e.data
            api.net = { Net.OK }
            withTimeout(20_000) { while (e.state.value.pending > 0) { e.sync(); delay(2) } }
            val real = e.data
            val byServer = op is Op.PatchTask && ("repeat" in op.fields || "due" in op.fields) || op is Op.CreateTask && "repeat" in op.fields  // 截止日期由规则定
            fun look(t: Task?) = t?.run { listOf(title, note, importance, myDay, dayPart, if (byServer) "" else due, if (byServer) "" else remindAt, if (byServer) "" else reminded, if (byServer) "" else followUp,
                isOpen, listId, position, if (op is Op.Reorder && op.kind == "myday") "" else mydayPos, sortedSteps().map { it.id to it.done }) }
            val undo = op is Op.PatchTask && op.fields["completed"]?.jsonPrimitive?.boolean == false  // 取消完成：服务端会把排好的下一次收回去
            for (id in guess.tasks.keys) if (!(undo && id != op.taskId && id !in real.tasks)) assertEquals("$op", look(real.tasks[id]), look(guess.tasks[id]))
            assertEquals("$op", real.lists.map { it.copy(createdAt = 0) }, guess.lists.map { it.copy(createdAt = 0) })
            compared++
        }
        assertEquals(emptyList<Failure>(), e.state.value.failures)
        assertTrue(compared > 150)
    }

    @Test fun fileDiskReplacesAtomically() {
        val dir = java.nio.file.Files.createTempDirectory("todo-disk").toFile()
        val d = FileDisk(dir)
        assertNull(d.read("a.json"))
        d.write("a.json", "一"); d.write("a.json", "二")
        assertEquals("二", d.read("a.json"))
        assertEquals(listOf("a.json"), dir.list()!!.toList())
        d.delete("a.json")
        assertNull(d.read("a.json"))
        dir.deleteRecursively()
    }
}
