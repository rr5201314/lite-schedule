package io.github.rr5201314.liteschedule.login

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Toast
import io.github.rr5201314.liteschedule.data.CredentialStore
import io.github.rr5201314.liteschedule.data.Store
import io.github.rr5201314.liteschedule.data.ZfClient
import org.json.JSONObject

/**
 * 内嵌 WebView 登录：走学校统一认证，登录成功后从 CookieManager 取正方会话。
 *
 * 账号密码（用户 2026-12-01 提出要记住，免得每 2-3 天重输）：
 * 统一认证有验证码，没法全自动登录，所以只做两件事——
 * 1. 打开登录页时，把上次记住的账号密码自动填进表单，用户只输验证码点登录；
 * 2. 用户点登录按钮/提交表单的瞬间，把表单里的账号密码抓回来加密保存
 *    （见 CredentialStore：Keystore 加密、本机存储、排除备份）。
 * 抓取和填充都靠往页面注入一段通用脚本：按 type=password 找密码框，
 * 按 name/id/placeholder 里的 user/yhm/account/账号 等关键词找账号框，
 * 并排除验证码输入框。不依赖某个登录页的具体字段名，认证页改版也不容易失效。
 *
 * 踩过的坑：正方会话 cookie 的 Path 是 /jwglxt，用根路径 URL 去 getCookie 拿不到，
 * 必须按 /jwglxt 下的具体页面 URL 查。这里把几个候选 URL 的 cookie 合并。
 *
 * 2026-12-10 修复「勾选记住却没记住」：统一认证页（webauth，Vue/Element UI 渲染）
 * 静态 HTML 里藏着改密、二步验证等隐藏表单，里面有现成的 password 输入框。
 * 旧脚本注入太早时 querySelector 命中的是隐藏表单的字段，填充填进了看不见的框，
 * 抓取也读不到真表单的值，等于白干。另外 Element UI 按钮文字包在 span 里，
 * 点击事件的 target 是 span，旧脚本按 tagName 过滤会把登录点击漏掉。
 * 修法：只认可见且未禁用的输入框；点击用 closest 往上找按钮；钩子无条件先装，
 * 填充在页面渲染期间多次重试，且只填空框、不覆盖用户已输入的内容。
 */
class LoginActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var rememberCheck: CheckBox
    private var autofillToastShown = false

    private val probeUrls = listOf(
        "${ZfClient.BASE}/jwglxt/xtgl/index_initMenu.html?jsdm=xs",
        "${ZfClient.BASE}/jwglxt/kbcx/xskbcx_cxXskbcxIndex.html?gnmkdm=N2151&layout=default",
        "${ZfClient.BASE}/",
    )

    /** 页面脚本抓到账号密码后回调这里。只在登录页加载，暴露面可控。 */
    private inner class CredBridge {
        @JavascriptInterface
        fun saveCredentials(username: String, password: String) {
            // Keystore 加解密别放主线程
            Thread { CredentialStore.save(this@LoginActivity, username, password) }.start()
        }

        @JavascriptInterface
        fun forgetCredentials() {
            Thread { CredentialStore.clear(this@LoginActivity) }.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
        }
        web.addJavascriptInterface(CredBridge(), "LiteBridge")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        rememberCheck = CheckBox(this).apply {
            text = "记住账号密码（系统密钥加密，只存本机）"
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                web.evaluateJavascript("window.__liteRemember = $checked;", null)
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(rememberCheck)
            addView(
                Button(this@LoginActivity).apply {
                    text = "我已完成登录"
                    setOnClickListener { tryCapture(showFailure = true) }
                }
            )
            addView(
                Button(this@LoginActivity).apply {
                    text = "忘记已记住的账号密码"
                    setOnClickListener {
                        CredentialStore.clear(this@LoginActivity)
                        Toast.makeText(this@LoginActivity, "已清除记住的账号密码", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }
        setContentView(root)

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 登录页：注入记住密码的填充/抓取脚本。认证页是 Vue 单页应用，
                // 表单渲染时机不定，在渲染期间多次重试填充（只填空框，不覆盖用户输入）
                view?.let {
                    injectLoginHelper(it)
                    for (delay in longArrayOf(800, 2000, 4000)) {
                        it.postDelayed({ injectLoginHelper(it) }, delay)
                    }
                }
                // 从认证页跳回教务站内，说明登录链路走通了，直接尝试取会话
                if (url != null && url.contains("jwglxt.gpnu.edu.cn") && !url.contains("/sso/")) {
                    tryCapture(showFailure = false)
                    // 正方是单页应用，页面渲染完再补一次，避免过早取到空 cookie
                    view?.postDelayed({ tryCapture(showFailure = false) }, 1500)
                }
            }
        }
        web.loadUrl(ZfClient.LOGIN_URL)
    }

    /**
     * 注入脚本：
     * - 抓取钩子无条件先装（表单可能还没渲染出来，钩子在点击时再现查字段）；
     *   点登录/提交时把账号密码交给 CredBridge，取消勾选「记住」则改为清除
     * - 只认可见且未禁用的输入框：认证页静态 HTML 里藏着改密等隐藏表单，
     *   里面的 password 框会抢在真表单前面被 querySelector 命中，必须排除
     * - 有已存账号密码且字段为空时填入，验证码留给用户输，不自动提交，
     *   也不覆盖用户已经输入的内容
     * 返回 "filled" 时弹一次提示，让用户知道只需输验证码。
     */
    private fun injectLoginHelper(view: WebView) {
        val saved = runCatching { CredentialStore.load(this) }.getOrNull()
        val userJs = saved?.let { JSONObject.quote(it.first) } ?: "null"
        val passJs = saved?.let { JSONObject.quote(it.second) } ?: "null"
        val rememberJs = if (rememberCheck.isChecked) "true" else "false"
        val script = """
            (function() {
              function visible(el) {
                return !!el && !el.disabled &&
                  (el.offsetParent !== null || el.getClientRects().length > 0);
              }
              function meta(el) {
                return ((el.name || '') + ' ' + (el.id || '') + ' ' +
                        (el.placeholder || '') + ' ' + (el.autocomplete || '')).toLowerCase();
              }
              function isCaptcha(el) {
                var s = meta(el);
                return s.indexOf('captcha') >= 0 || s.indexOf('yzm') >= 0 ||
                       s.indexOf('sms') >= 0 || s.indexOf('验证码') >= 0;
              }
              function findPassword() {
                var list = document.querySelectorAll('input[type="password"]');
                for (var i = 0; i < list.length; i++) {
                  if (visible(list[i])) return list[i];
                }
                return null;
              }
              function findUser() {
                var inputs = Array.prototype.slice.call(document.querySelectorAll('input'));
                var texts = inputs.filter(function(el) {
                  var t = (el.type || 'text').toLowerCase();
                  return visible(el) && (t === 'text' || t === '' || t === 'tel') && !isCaptcha(el);
                });
                var pref = texts.filter(function(el) {
                  var s = meta(el);
                  return s.indexOf('user') >= 0 || s.indexOf('yhm') >= 0 ||
                         s.indexOf('account') >= 0 || s.indexOf('账号') >= 0 || s.indexOf('学号') >= 0;
                });
                return pref.length ? pref[0] : (texts.length ? texts[0] : null);
              }
              window.__liteRemember = $rememberJs;
              if (!window.__liteHooked) {
                window.__liteHooked = true;
                var capture = function() {
                  try {
                    if (!window.LiteBridge) return;
                    if (window.__liteRemember === false) { LiteBridge.forgetCredentials(); return; }
                    var u = findUser();
                    var p = findPassword();
                    var uv = u ? u.value : '';
                    var pv = p ? p.value : '';
                    if (uv && pv) LiteBridge.saveCredentials(uv, pv);
                  } catch (e) {}
                };
                document.addEventListener('click', function(e) {
                  var t = e.target;
                  // Element UI 等框架的按钮文字包在 span 里，target 往往是内层元素，往上找
                  var btn = (t && t.closest) ? t.closest('button,a,input,[role="button"]') : null;
                  if (!btn) return;
                  var txt = (btn.value || btn.textContent || '').replace(/\s+/g, '');
                  var isSubmit = (btn.type || '').toLowerCase() === 'submit' ||
                    txt.indexOf('登录') >= 0 || txt.toLowerCase().indexOf('login') >= 0;
                  if (isSubmit) capture();
                }, true);
                document.addEventListener('submit', capture, true);
              }
              function setVal(el, v) {
                if (!el) return;
                var setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value');
                if (setter && setter.set) setter.set.call(el, v); else el.value = v;
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
              }
              var savedUser = $userJs;
              var savedPass = $passJs;
              var pw = findPassword();
              if (!pw) return 'hooked';
              var filled = false;
              var userEl = findUser();
              if (savedUser && userEl && !userEl.value) { setVal(userEl, savedUser); filled = true; }
              if (savedPass && !pw.value) { setVal(pw, savedPass); filled = true; }
              return filled ? 'filled' : 'hooked';
            })();
        """.trimIndent()
        view.evaluateJavascript(script) { result ->
            if (result == "\"filled\"" && !autofillToastShown) {
                autofillToastShown = true
                Toast.makeText(this, "已自动填入账号密码，输验证码后点登录即可", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 把候选 URL 的 cookie 合并成一个串；不同 Path 的会话 cookie 都能覆盖到 */
    private fun collectCookies(): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        val cm = CookieManager.getInstance()
        for (url in probeUrls) {
            val raw = cm.getCookie(url) ?: continue
            for (pair in raw.split(";")) {
                val p = pair.trim()
                if (p.isEmpty()) continue
                val name = p.substringBefore("=", "")
                if (name.isNotEmpty()) merged[name] = p
            }
        }
        return merged
    }

    private fun tryCapture(showFailure: Boolean) {
        val cookies = collectCookies()
        val header = cookies.values.joinToString("; ")

        if (cookies.isNotEmpty()) {
            CookieManager.getInstance().flush()
            Store.setCookie(this, header)
            Store.setSessionState(this, "alive")
            Log.i("LiteScheduleLogin", "saved cookies: " + cookies.keys.joinToString(","))
            Toast.makeText(this, "登录态已保存（${cookies.size} 个 cookie）", Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK, Intent())
            finish()
            return
        }

        if (showFailure) {
            Toast.makeText(this, "还没拿到教务会话，请确认已进入课表页面", Toast.LENGTH_LONG).show()
            Log.w("LiteScheduleLogin", "no cookies at any probe url")
        }
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
