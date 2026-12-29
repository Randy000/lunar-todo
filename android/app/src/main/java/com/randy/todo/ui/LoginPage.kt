package com.randy.todo.ui

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

@Composable fun LoginPage() = Box(Modifier.fillMaxSize().background(C.bg).systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
    Column(Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(24.dp)) {
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(C.accent), contentAlignment = Alignment.Center) { Ico(Ic.check, 40.dp, Color.White) }
        Txt("待办", T.title.copy(fontSize = T.title.fontSize * 1.15f), modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
        LoginForm {}
    }
}

/** 登录过期：在弹层里重新登录，底下的数据和没发的改动都不动 */
@Composable fun LoginSheet() {
    val done = LocalDone.current
    Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp)) { Txt("重新登录", T.head, modifier = Modifier.padding(bottom = 4.dp)); LoginForm { done {} } }
}

/** Chat ID → 本站机器人发 6 位码 → 登录（4 周），跟网页一样 */
@Composable private fun LoginForm(onIn: () -> Unit) {
    val ui = LocalUi.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var account by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(ui.engine.state.value.session.account)) }
    var code by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    // 码发给了谁；空 = 还没发。去 Telegram 抄码的工夫 app 可能被系统杀掉：记 5 分钟（码的有效期），回来接着填
    val prefs = ui.app.prefs
    var sent by rememberSaveable { mutableStateOf(prefs.getString("login.sent", "")!!.takeIf { System.currentTimeMillis() - prefs.getLong("login.at", 0) < 5 * 60_000 } ?: "") }
    // 要码、验码带的随机串（见 Engine.sendCode）。存着：app 被杀过，回来填的码才对得上
    val nonce = remember { prefs.getString("login.nonce", null) ?: UUID.randomUUID().toString().also { prefs.edit { putString("login.nonce", it) } } }
    fun mark(id: String) { sent = id; prefs.edit { putString("login.sent", id); putLong("login.at", System.currentTimeMillis()) } }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    var bot by rememberSaveable { mutableStateOf("") }
    var wait by rememberSaveable { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (bot.isEmpty()) bot = ui.engine.botName() }
    LaunchedEffect(wait > 0) { while (wait > 0) { delay(1000); wait-- } }

    fun send() {
        val id = sent.ifEmpty { account.text.trim() }  // 重新发：发给刚才那个号。app 被杀过的话，上面那个框已经空了
        if (busy || id.isEmpty()) return
        scope.launch {
            busy = true; err = ""
            val e = ui.engine.sendCode(id, nonce)
            busy = false
            if (e == null) { mark(id); code = TextFieldValue(""); wait = 60 } else err = e
        }
    }
    fun enter(c: String) {
        if (busy || c.length != 6) return
        scope.launch {
            busy = true; err = ""
            val e = ui.engine.login(sent, c, nonce)
            busy = false
            if (e == null) { mark(""); onIn() }
            else if ("验证码" in e) { err = "$e，重新发一个"; code = TextFieldValue("") }  // 码只能试一次，错了就作废
            else err = e
        }
    }
    fun type(v: TextFieldValue) {
        val s = v.text.filter(Char::isDigit).take(6)
        code = TextFieldValue(s, TextRange(s.length))
        enter(s)
    }

    if (sent.isEmpty()) {
        Txt("填 Telegram Chat ID，验证码会由本站的机器人发给你。", color = C.muted)
        Spacer(Modifier.height(16.dp))
        Field(account, { account = it }, "Chat ID（一串数字）", Modifier.focusRequester(focus), onAction = ::send, options = KeyboardOptions(keyboardType = KeyboardType.Number))
        Spacer(Modifier.height(12.dp))
        Btn(if (busy) "发送中…" else "发送验证码", Modifier.fillMaxWidth(), primary = true, enabled = !busy && account.text.isNotBlank()) { send() }
    } else {
        Txt("6 位验证码已经发到 $sent 的 Telegram，5 分钟内有效。", color = C.muted)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Field(code, ::type, "验证码", Modifier.weight(1f).focusRequester(focus), options = KeyboardOptions(keyboardType = KeyboardType.Number))
            Btn("粘贴") { ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(ctx)?.let { t ->
                // 可能整条消息都复制了：认里面那 6 位
                Regex("(?<!\\d)\\d{6}(?!\\d)").find(t)?.let { type(TextFieldValue(it.value)) } ?: run { err = "剪贴板里没有 6 位验证码" }
            } }
        }
        Spacer(Modifier.height(12.dp))
        Btn(if (busy) "登录中…" else "登录", Modifier.fillMaxWidth(), primary = true, enabled = !busy && code.text.length == 6) { enter(code.text) }
        Row(Modifier.padding(top = 4.dp)) {
            Link("换个号") { mark(""); err = "" }
            Spacer(Modifier.weight(1f))
            Link(if (wait > 0) "重新发送（$wait）" else "重新发送", wait == 0) { send() }
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
    }
    if (err.isNotEmpty()) Txt(err, T.small.copy(fontSize = T.small.fontSize * 1.08f), C.danger, Modifier.padding(top = 10.dp))
    if (bot.isNotEmpty()) Row(Modifier.padding(top = 10.dp)) {
        Link("打开机器人 @$bot") { if (!ctx.open(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=$bot")))) ctx.open(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/$bot"))) }
    }
    if (sent.isEmpty() && bot.isNotEmpty()) Txt("不知道 Chat ID：在 Telegram 里给它发一句 /start，它会回给你。", T.small, C.muted)
}

@Composable private fun Link(s: String, enabled: Boolean = true, onClick: () -> Unit) =
    Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 4.dp, vertical = 10.dp)) { Txt(s, T.small.copy(fontSize = T.small.fontSize * 1.08f), if (enabled) C.accent else C.faint) }
