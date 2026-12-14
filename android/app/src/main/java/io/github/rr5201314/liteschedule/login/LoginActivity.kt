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
import android.widget.TextView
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
 * 2. 用户输入/点登录时，把表单里的账号密码抓回来加密保存
 *    （见 CredentialStore：Keystore 加密、本机存储、排除备份）。
 * 抓取和填充都靠往页面注入一段通用脚本：按 type=password 找密码框，
 * 按 name/id/placeholder 里的 user/yhm/account/账号 等关键词找账号框，
 * 并排除验证码输入框。不依赖某个登录页的具体字段名，认证页改版也不容易失效。
 *
 * 登录链路（2026-12-14 实测）：教务 /sso/lyiotlogin 先跳 webauth 网关页，
 * 点「CAS统一身份认证登录」后才到 cas.gpnu.edu.cn 的 React 单页应用，
 * 真正的账号/密码/算术验证码表单在那里（antd 组件，密码框是原生 input#password）。
 *
 * 踩过的坑：
 * - 正方会话 cookie 的 Path 是 /jwglxt，用根路径 URL 去 getCookie 拿不到，
 *   必须按 /jwglxt 下的具体页面 URL 查。这里把几个候选 URL 的 cookie 合并。
 * - 2026-12-10 修过「隐藏表单抢字段」：webauth 网关页静态 HTML 里藏着改密、
 *   二步验证等隐藏表单，里面的 password 框会抢在真表单前面被命中，
 *   所以只认可见且未禁用的输入框；Element/antd 按钮文字包在 span 里，
 *   点击用 closest 往上找按钮。
 * - 2026-12-14 真正的根因：桥接类写成了 private inner class。Android WebView
 *   用反射调用 @JavascriptInterface 方法，私有类的的方法访问不了，保存那一下
 *   直接抛错，又被注入脚本的 try/catch 吞掉——账号密码从来没存进去过，
 *   填充自然无米下锅。桥接类必须 public，保存结果也要给用户可见反馈，
 *   不能再静默失败。
 * - React 表单渲染时机不定（要等配置接口回来），填充改成页面内轮询重试
 *   最多约 30 秒；被框架重渲染清掉就再填，用户手动改过的字段不再覆盖。
 *   抓取也不只等点登录按钮：输入账号/密码后防抖保存，按钮识别失效也不怕。
 */
class LoginActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var rememberCheck: CheckBox
    private lateinit var credStatus: TextView
    private var autofillToastShown = false
    private var savedToastShown = false

    private val probeUrls = listOf(
        "${ZfClient.BASE}/jwglxt/xtgl/index_initMenu.html?jsdm=xs",
        "${ZfClient.BASE}/jwglxt/kbcx/xskbcx_cxXskbcxIndex.html?gnmkdm=N2151&layout=default",
        "${ZfClient.BASE}/",
    )

    /**
     * 页面脚本抓到账号密码后回调这里。只在登录页加载，暴露面可控。
     * 注意：这个类必须保持 public——WebView 反射调用 @JavascriptInterface
     * 方法时访问不了私有类，保存会静默失败（2026-12-14 踩坑）。
     */
    inner class CredBridge {
        @JavascriptInterface
        fun saveCredentials(username: String, password: String) {
            // Keystore 加解密别放主线程；结果要回界面，不能静默失败
            Thread {
                val ok = CredentialStore.save(this@LoginActivity, username, password)
                runOnUiThread {
                    refreshCredStatus()
                    if (ok && !savedToastShown) {
                        savedToastShown = true
                        Toast.makeText(
                            this@LoginActivity,
                            "已记住账号密码，下次打开只输验证码",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else if (!ok) {
                        Toast.makeText(
                            this@LoginActivity,
                            "账号密码保存失败，请重试或反馈",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun forgetCredentials() {
            Thread {
                CredentialStore.clear(this@LoginActivity)
                runOnUiThread { refreshCredStatus() }
            }.start()
        }

        @JavascriptInterface
        fun onAutofilled() {
            runOnUiThread {
                if (!autofillToastShown) {
                    autofillToastShown = true
                    Toast.makeText(
                        this@LoginActivity,
                        "已自动填入账号密码，输验证码后点登录即可",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun reportError(message: String) {
            Log.w("LiteScheduleLogin", "injected script error: $message")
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
                if (!checked) {
                    // 取消勾选就立刻清掉已存的，并阻止本页再自动填充
                    CredentialStore.clear(this@LoginActivity)
                    web.evaluateJavascript(
                        "window.__liteSavedUser = null; window.__liteSavedPass = null;",
                        null
                    )
                    refreshCredStatus()
                }
            }
        }
        credStatus = TextView(this).apply {
            setPadding(48, 0, 48, 12)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(rememberCheck)
            addView(credStatus)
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
                        web.evaluateJavascript(
                            "window.__liteSavedUser = null; window.__liteSavedPass = null;",
                            null
                        )
                        refreshCredStatus()
                        Toast.makeText(this@LoginActivity, "已清除记住的账号密码", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }
        setContentView(root)
        refreshCredStatus()

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 登录页：注入记住密码的填充/抓取脚本。认证页是 React 单页应用，
                // 表单要等配置接口回来才渲染，填充在页面内轮询重试（见脚本），
                // 这里再补两次注入兜底（比如脚本被页面跳转冲掉）
                view?.let {
                    injectLoginHelper(it)
                    for (delay in longArrayOf(1500, 4000)) {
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

    /** 界面上明示记住状态，用户不用猜到底存没存上 */
    private fun refreshCredStatus() {
        if (!::credStatus.isInitialized) return
        credStatus.text = if (CredentialStore.hasSaved(this)) {
            "状态：已记住账号密码，下次打开登录页自动填，只输验证码"
        } else {
            "状态：还没记住账号密码，这次输完就会记住"
        }
    }

    /**
     * 注入脚本：
     * - 抓取钩子无条件先装（表单可能还没渲染出来，钩子在事件发生时再现查字段）；
     *   输入账号/密码后防抖保存，点登录/按回车/提交表单时也保存；
     *   取消勾选「记住」则改为清除
     * - 只认可见且未禁用的输入框：webauth 网关页静态 HTML 里藏着改密等隐藏表单，
     *   里面的 password 框会抢在真表单前面被 querySelector 命中，必须排除
     * - 有已存账号密码时轮询填充（最多约 30 秒，等 React 表单渲染），
     *   只填空框、不覆盖用户已输入或手动改过的内容；验证码留给用户输，不自动提交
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
                       s.indexOf('sms') >= 0 || s.indexOf('验证码') >= 0 ||
                       s.indexOf('算术') >= 0 || s.indexOf('答案') >= 0;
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
              function setVal(el, v) {
                if (!el) return;
                window.__liteFilling = true;
                try {
                  var setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value');
                  if (setter && setter.set) setter.set.call(el, v); else el.value = v;
                  el.dispatchEvent(new Event('input', { bubbles: true }));
                  el.dispatchEvent(new Event('change', { bubbles: true }));
                } finally {
                  window.__liteFilling = false;
                }
              }
              function capture() {
                try {
                  if (!window.LiteBridge) return;
                  if (window.__liteRemember === false) { LiteBridge.forgetCredentials(); return; }
                  var u = findUser();
                  var p = findPassword();
                  var uv = u ? u.value : '';
                  var pv = p ? p.value : '';
                  if (uv && pv) LiteBridge.saveCredentials(uv, pv);
                } catch (e) {
                  try { LiteBridge.reportError('capture: ' + e); } catch (ignored) {}
                }
              }
              window.__liteRemember = $rememberJs;
              window.__liteSavedUser = $userJs;
              window.__liteSavedPass = $passJs;
              if (!window.__liteHooked) {
                window.__liteHooked = true;
                window.__liteEdited = {};
                var debounce = null;
                // 输入即保存（防抖）：不依赖登录按钮长什么样
                document.addEventListener('input', function(e) {
                  if (window.__liteFilling) return;
                  var t = e.target;
                  if (!t || t.tagName !== 'INPUT') return;
                  var u = findUser();
                  var p = findPassword();
                  if (t === u) window.__liteEdited.user = true;
                  if (t === p) window.__liteEdited.pass = true;
                  if (t === u || t === p) {
                    if (debounce) clearTimeout(debounce);
                    debounce = setTimeout(capture, 800);
                  }
                }, true);
                document.addEventListener('click', function(e) {
                  var t = e.target;
                  // antd/Element UI 等框架的按钮文字包在 span 里，target 往往是内层元素，往上找
                  var btn = (t && t.closest) ? t.closest('button,a,input,[role="button"]') : null;
                  if (!btn) return;
                  var txt = (btn.value || btn.textContent || '').replace(/\s+/g, '');
                  var isSubmit = (btn.type || '').toLowerCase() === 'submit' ||
                    txt.indexOf('登录') >= 0 || txt.toLowerCase().indexOf('login') >= 0;
                  if (isSubmit) capture();
                }, true);
                document.addEventListener('keydown', function(e) {
                  if (e.key === 'Enter' || e.keyCode === 13) capture();
                }, true);
                document.addEventListener('submit', capture, true);
              }
              // 填充轮询：等 React 表单渲染出来；被重渲染清掉就再填，
              // 用户手动改过的字段不再覆盖；两边都填稳了就停
              if (window.__liteFillTimer) clearInterval(window.__liteFillTimer);
              var tries = 0;
              var stable = 0;
              function tryFill() {
                tries++;
                var pw = findPassword();
                var userEl = findUser();
                if (pw && userEl) {
                  var filledNow = false;
                  if (window.__liteSavedUser && !userEl.value &&
                      !(window.__liteEdited && window.__liteEdited.user)) {
                    setVal(userEl, window.__liteSavedUser);
                    filledNow = true;
                  }
                  if (window.__liteSavedPass && !pw.value &&
                      !(window.__liteEdited && window.__liteEdited.pass)) {
                    setVal(pw, window.__liteSavedPass);
                    filledNow = true;
                  }
                  if (filledNow) {
                    try { LiteBridge.onAutofilled(); } catch (e) {}
                  }
                  var done = (!window.__liteSavedUser || !!userEl.value) &&
                             (!window.__liteSavedPass || !!pw.value);
                  if (done) {
                    stable++;
                    if (stable >= 3) clearInterval(window.__liteFillTimer);
                  } else {
                    stable = 0;
                  }
                }
                if (tries >= 75) clearInterval(window.__liteFillTimer);
              }
              tryFill();
              window.__liteFillTimer = setInterval(tryFill, 400);
              return 'hooked';
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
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
