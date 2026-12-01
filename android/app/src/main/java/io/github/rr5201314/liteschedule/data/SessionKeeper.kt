package io.github.rr5201314.liteschedule.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 登录态维护。
 *
 * 正方会话是服务端 Cookie，本地只能存字符串；真正的“持久化”靠两件事：
 * 1. Cookie 存在 SharedPreferences 里，App 重启、手机重启都不丢；
 * 2. 定期用旧 Cookie 发一次轻量请求，把服务端 Set-Cookie 的新值合并回来，让会话不过期。
 */
object SessionKeeper {

    /** 立刻探一次；返回是否仍有效。网络异常时返回 false 但不改状态（避免误判过期） */
    suspend fun checkNow(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        val cookie = Store.getCookie(ctx)
        if (cookie.isNullOrBlank()) {
            Store.setSessionState(ctx, "expired")
            return@withContext false
        }
        val probe = runCatching { ZfClient.probe(cookie) }.getOrNull()
            ?: return@withContext Store.getSessionState(ctx) == "alive"

        if (probe.valid) {
            if (probe.cookie.isNotBlank() && probe.cookie != cookie) {
                Store.setCookie(ctx, probe.cookie)
            }
            Store.setSessionState(ctx, "alive")
            true
        } else {
            Store.setSessionState(ctx, "expired")
            false
        }
    }
}