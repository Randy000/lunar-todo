package com.randy.todo.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Reply(val code: Int, val json: JsonElement?, val setCookie: String? = null) {
    val ok get() = code in 200..299
    /** 服务端回的中文说明（数据接口是 error，登录接口是 message） */
    val message: String
        get() {
            val o = json as? JsonObject
            return (o?.get("error") as? JsonPrimitive)?.contentOrNull ?: (o?.get("message") as? JsonPrimitive)?.contentOrNull ?: "出错了（$code）"
        }
}

interface Api {
    /** 连不上、超时、回的不是本站的 JSON → 抛 IOException（当没网处理，以后再试） */
    suspend fun call(method: String, path: String, body: JsonObject? = null, cookie: String? = null): Reply
}

/** 登录照搬网页：Chat ID → 机器人发 6 位码 → Cookie td_auth（4 周）。app 自己存着 Cookie，每个请求带上；
 *  改动在服务端的流水里记成 web（本人改的），不用 API 令牌 —— 那个在流水里算「智能体」。 */
class HttpApi(private val base: String, private val agent: String) : Api {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    /** 换了网络（Wi-Fi ↔ 流量）：旧连接多半死了，别等它超时 */
    fun dropConnections() = client.connectionPool.evictAll()

    override suspend fun call(method: String, path: String, body: JsonObject?, cookie: String?): Reply = withContext(Dispatchers.IO) {
        val payload = body?.toString()?.toRequestBody(JSON)
        val req = Request.Builder().url(base + path).method(method, payload ?: if (method == "POST" || method == "PATCH") EMPTY else null)
            .header("User-Agent", agent)
            .apply { if (cookie != null) header("Cookie", "$COOKIE=$cookie") }
            .build()
        client.newCall(req).await().use { res ->
            val text = res.body?.string().orEmpty()
            val json = runCatching { J.parseToJsonElement(text) }.getOrNull()?.takeIf { it is JsonObject }
            // 网关 502、登录 Wi-Fi 的网页、代理的报错页：不是本站回的，当没连上。500 是本站自己出错（Flask 回的是网页），要分开
            if (json == null && res.code != 500) throw IOException("连上了，但回的不是待办站的数据（${res.code}）")
            val set = res.headers("Set-Cookie").firstOrNull { it.startsWith("$COOKIE=") }?.substringAfter('=')?.substringBefore(';')
            Reply(res.code, json, set?.ifEmpty { null })
        }
    }

    companion object {
        const val COOKIE = "td_auth"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val EMPTY = "{}".toRequestBody(JSON)
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { c ->
    c.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (c.isActive) c.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) { if (c.isActive) c.resume(response) else response.close() }
    })
}
