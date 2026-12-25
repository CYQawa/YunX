/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.yunx.app.data.network

import com.yunx.app.R
import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.FileThumbnail
import com.yunx.app.data.network.model.QuotaInfo
import com.yunx.app.data.network.model.ShareExpire
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareInfo
import com.yunx.app.util.AppStrings
import com.yunx.app.util.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import com.yunx.app.data.upload.UploadIo
import com.yunx.app.data.upload.UploadPhase
import com.yunx.app.data.upload.UploadSigning
import com.yunx.app.data.upload.UploadSource
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.random.Random

/** 迅雷分享解析结果 */
data class XunleiShareResult(
    val title: String,
    val files: List<ShareFile>,
    val passCodeToken: String,
    val shareId: String,
    val nextPageToken: String = ""
)

data class XunleiFilePage(val files: List<ShareFile>, val nextPageToken: String)

/** 迅雷登录中间结果 */
data class XunleiLoginStep(
    val needSms: Boolean = false,     // 是否需要短信验证
    val smsCreditKey: String = "",    // sendsms 返回的 creditkey
    val smsToken: String = "",        // sendsms 返回的 token
    val sessionKey: String = "",      // 登录成功的会话（loginKey）
    val sessionId: String = "",       // 登录成功的 sessionID（换 token 用 signin_token）
    val nickname: String = "",
    val userID: String = "",
    val reviewUrl: String = "",       // review_panel 返回的验证页 URL（可浏览器兜底）
    val message: String = ""
)

/**
 * 一次 captcha/init 的结果：token + 过期时间。
 *
 * ★ 必须带过期时间：网页 token 只有 300s，缓存里拿死 token 去请求会先吃一次 `captcha_invalid`，
 * 等于每次解析都先失败一次再重试。
 */
data class PanCaptcha(val token: String, val expiresAtMs: Long) {
    fun isValid(now: Long = System.currentTimeMillis()): Boolean = token.isNotBlank() && expiresAtMs > now
}

/**
 * 网页签名换 captcha 的结果。
 *
 * ★ 必须区分「签名被拒（盐/版本轮换）」与「client_id 配错」：后者回退隐藏 WebView 也救不回来
 * （网页会话同样只认网页 client_id），只会白等十几秒再失败。
 */
sealed interface WebCaptchaInit {
    data class Ok(val captcha: PanCaptcha) : WebCaptchaInit
    data object ClientIdMismatch : WebCaptchaInit
    data object Failed : WebCaptchaInit
}

/**
 * 迅雷 API 封装（OkHttp）：
 * - 登录：captcha/init → v3/login（密码，可能触发短信）→ sendsms → smslogin → v1/auth/token
 * - Pan：文件列表 / 分享解析 / 转存 / 直链（Bearer 认证，无需 x-signature，抓包确认）
 */
class XunleiApi(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() }
) {
    /** 每次请求动态获取全局客户端（忽略 SSL 开关切换即时生效） */
    private val client get() = clientProvider()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val formMediaType = "application/x-www-form-urlencoded".toMediaType()

    /** 刷新出的 captcha（按设备号缓存：不同账号的 captcha 不能串用，App 通道与网页通道的
     *  client_id 也不同，串用会直接得到 client_id not match）。带过期时间，过期的不会被再用 */
    private val refreshedCaptchas = java.util.concurrent.ConcurrentHashMap<String, PanCaptcha>()

    /** 当前有效 access_token（401 自动刷新后更新；pan 请求优先使用，避免刷新后闭包仍用旧值） */
    @Volatile
    private var currentAccessToken: String = ""

    /** 401/unauthenticated 时自动刷新：提供 refresh_token 换新 token（由调用方注入并持久化） */
    var refreshTokenProvider: suspend (deviceId: String) -> Pair<String, String>? = { null }

    /**
     * 网页登录（webToken）captcha 的刷新入口（非网页账号返回 null，调用方走 App 通道重签）。
     *
     * 由 `XunleiAccountRepository.refreshWebCaptcha` 实现：本地 9 盐签名优先，被拒才回退网页会话。
     * 返回值必须带 `expiresAtMs`，调用方据此判断能否复用。
     */
    var webCaptchaRefresher: suspend (deviceId: String, action: String) -> PanCaptcha? = { _, _ -> null }

    /** 当前用户 ID（从 access_token JWT 解析，captcha init 的 meta 需要） */
    @Volatile
    private var currentUserId: String = ""

    // ---------- 登录 ----------

    /**
     * 1. 验证码盾初始化，返回 captcha_token（换 token 与 pan 请求需带 X-Captcha-Token）。
     * 官方抓包：client_id 用 app 凭据 Xp6vsxz_7IYVw2BB。
     * 按文档 §9.5：meta 必须带 captcha_sign（10-salt 算法），否则拿到降级 token（POST 类接口可能拒绝）。
     *
     * @param userId 本次登录的迅雷用户 ID（v3/login、v3/smslogin 响应里的 userID）。
     *   ★ 必须由调用方显式传：升级/首次登录时 [currentUserId] 还是空的，meta.user_id 空着
     *   会拿到降级 captcha_token，`signin/token` 换 token 时被拒（表现为「短信验证通过但拿不到登录态」）。
     *   [currentUserId] 只作为「同一进程里已经登录过、调用方没传」时的兜底。
     */
    suspend fun initCaptcha(
        deviceId: String,
        username: String,
        action: String = "POST:/auth/signin/token",
        userId: String = ""
    ): String? = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis().toString()
        val sign = buildCaptchaSign(deviceId, ts)
        val body = JSONObject()
            .put("action", action)
            .put("captcha_token", "")
            .put("client_id", XunleiConstants.APP_CLIENT_ID)
            .put("device_id", deviceId)
            .put("meta", JSONObject()
                .put("username", username)
                .put("client_version", XunleiConstants.APP_CLIENT_VERSION)
                .put("package_name", XunleiConstants.APP_PACKAGE_NAME)
                .put("timestamp", ts)
                .put("captcha_sign", sign)
                .put("user_id", userId.ifBlank { currentUserId })) // 真实 user_id，空会得到降级 token
            .put("redirect_uri", "xlaccsdk01://xunlei.com/callback?state=harbor")
            .toString()
        val request = Request.Builder()
            .url(XunleiConstants.CAPTCHA_INIT_URL)
            .header("User-Agent", XunleiConstants.APP_UA)
            .header("Accept", "application/json;charset=UTF-8")
            .header("Content-Type", "application/json")
            .header("X-Client-Id", XunleiConstants.APP_CLIENT_ID)
            .header("X-Device-Id", deviceId)
            .header("X-Client-Version", "8.31.0.9726")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        runCatching {
            client.newCall(request).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                json.optString("captcha_token").takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    /** 2. 账号密码登录（官方首次登录：creditkey=""，sdk UA）。
     * 新客户端第一次登录必然返回 review_panel(1007) → 走短信验证；不要填任何 creditkey/captcha。 */
    suspend fun loginWithPassword(
        username: String,
        password: String,
        deviceId: String,
        checkCode: String = ""
    ): XunleiLoginStep = withContext(Dispatchers.IO) {
        val body = baseLoginBody(deviceId, "25.0.5.25", "513006")
            .put("userName", username)
            .put("passWord", password)
            .put("verifyKey", "")
            .put("verifyCode", checkCode)
            .put("isMd5Pwd", "0")
            .toString()
        // 官方抓包 v3/login 头：sdk UA + content-type，无 Cookie，无 x-device-id/x-client-id
        val request = Request.Builder()
            .url(XunleiConstants.LOGIN_URL)
            .header("User-Agent", "android-ok-http-client/xl-acc-sdk/version-5.1.3.513006")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { resp ->
            val json = JSONObject(resp.body?.string() ?: "{}")
            parseLoginResponse(json)
        }
    }

    /** 3a. 发送短信验证码（官方：UA=xl-acc-sdk/version-5.0.12.512000，creditkey=""，无 Cookie） */
    suspend fun sendSms(mobile: String, deviceId: String): XunleiLoginStep = withContext(Dispatchers.IO) {
        val body = baseLoginBody(deviceId, "8.31.0.9726", "231500")
            .put("mobile", mobile)
            .put("register", "0")
            .toString()
        val request = Request.Builder()
            .url(XunleiConstants.SEND_SMS_URL)
            .header("User-Agent", "android-ok-http-client/xl-acc-sdk/version-5.0.12.512000")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { resp ->
            val json = JSONObject(resp.body?.string() ?: "{}")
            XunleiLoginStep(
                needSms = true,
                smsCreditKey = json.optString("creditkey"),
                smsToken = json.optString("token"),
                message = json.optString("errorDesc").ifBlank { AppStrings.get(R.string.e2_xunlei_sms_sent) }
            )
        }
    }

    /** 3b. 短信验证码登录（官方：UA=xl-acc-sdk/version-5.0.12.512000，body 带 creditkey/token，无 Cookie） */
    suspend fun smsLogin(
        mobile: String,
        smsCode: String,
        creditKey: String,
        smsToken: String,
        deviceId: String
    ): XunleiLoginStep = withContext(Dispatchers.IO) {
        val body = baseLoginBody(deviceId, "8.31.0.9726", "231500", creditKey)
            .put("mobile", mobile)
            .put("smsCode", smsCode)
            .put("token", smsToken)
            .put("register", "0")
            .toString()
        val request = Request.Builder()
            .url(XunleiConstants.SMS_LOGIN_URL)
            .header("User-Agent", "android-ok-http-client/xl-acc-sdk/version-5.0.12.512000")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { resp ->
            val json = JSONObject(resp.body?.string() ?: "{}")
            parseLoginResponse(json)
        }
    }

    /** 兜底：OAuth2 密码直换 token（官方抓包证实此路径不存在，v3/login + signin_token 才是正路） */
    suspend fun loginWithTokenPassword(
        username: String,
        password: String,
        deviceId: String,
        captchaToken: String,
        checkCode: String = ""
    ): Pair<String, String>? = null

    /** 4. 用 v3/smslogin 返回的 sessionID 换取 access_token（官方抓包 POST /v1/auth/signin/token）。
     * body：{"client_id":"Xp6vsxz_7IYVw2BB","client_secret":"Xp6vsy4tN9toTVdMSpomVdXpRmES",
     *        "provider":"access_end_point_token","signin_token":"<sessionID>"}
     * 请求头必须带 X-Captcha-Token（captcha/init 返回）。 */
    suspend fun exchangeToken(sessionId: String, deviceId: String, captchaToken: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("client_id", XunleiConstants.APP_CLIENT_ID)
            .put("client_secret", XunleiConstants.APP_CLIENT_SECRET)
            .put("provider", "access_end_point_token")
            .put("signin_token", sessionId)
            .toString()
        val builder = Request.Builder()
            .url(XunleiConstants.TOKEN_URL)
            .header("User-Agent", XunleiConstants.APP_UA)
            .header("Accept", "application/json;charset=UTF-8")
            .header("Content-Type", "application/json")
            .header("X-Client-Id", XunleiConstants.APP_CLIENT_ID)
            .header("X-Device-Id", deviceId)
            .header("X-Client-Version", "8.31.0.9726")
        if (captchaToken.isNotBlank()) builder.header("X-Captcha-Token", captchaToken)
        val request = builder.post(body.toRequestBody(jsonMediaType)).build()
        runCatching {
            client.newCall(request).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                val at = json.optString("access_token").ifBlank { json.optString("accessToken") }
                val rt = json.optString("refresh_token").ifBlank { json.optString("refreshToken") }
                if (at.isBlank()) null else {
                    // 缓存 user_id（JWT sub），captcha/init 的 meta 需要
                    jwtSub(at).takeIf { it.isNotBlank() }?.let { currentUserId = it }
                    currentAccessToken = at
                    at to rt
                }
            }
        }.getOrNull()
    }

    /** 缓存当前用户 ID（从 access_token JWT 解析），供 captcha/init 的 meta 使用 */
    fun cacheUserId(accessToken: String) {
        if (currentUserId.isBlank()) currentUserId = jwtSub(accessToken)
    }

    /**
     * 用 refresh_token 刷新 access_token（OAuth2 refresh_token）。
     * 导入恢复后旧 token 可能已过期（12h），刷新后立即有效。
     *
     * @param authType 登录方式：网页登录（[XunleiWebCredential.AUTH_TYPE]）的 token 与 App token
     *   **不是同一套 OAuth 客户端**——网页 token 只能用网页 client_id 刷新，请求形态也不同
     *   （JSON + 桌面 UA + Origin/Referer，且必须**不带** client_secret）；带错了会被直接拒绝，
     *   表现为「登录才没多久就提示过期」。
     * @return 新 (access_token, refresh_token)；失败返回 null
     */
    suspend fun refreshToken(
        refreshToken: String,
        deviceId: String,
        authType: String = ""
    ): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val web = authType == XunleiWebCredential.AUTH_TYPE
            val request = if (web) {
                val body = JSONObject()
                    .put("grant_type", "refresh_token")
                    .put("client_id", XunleiWebCredential.CLIENT_ID)
                    .put("refresh_token", refreshToken)
                    .toString()
                Request.Builder()
                    .url(XunleiConstants.REFRESH_URL)
                    .header("Content-Type", "application/json")
                    .header("X-Device-Id", deviceId)
                    .header("X-Client-Id", XunleiWebCredential.CLIENT_ID)
                    .header("Origin", "https://pan.xunlei.com")
                    .header("Referer", "https://pan.xunlei.com/")
                    .header("User-Agent", XunleiWebCredential.DESKTOP_UA)
                    // 桌面 UA 必须同步这套 client hints：只改 UA 不同步 Sec-CH-UA 会被判成移动端而冲突
                    .header("Sec-Ch-Ua", XunleiWebCredential.DESKTOP_SEC_CH_UA)
                    .header("Sec-Ch-Ua-Mobile", XunleiWebCredential.DESKTOP_SEC_CH_UA_MOBILE)
                    .header("Sec-Ch-Ua-Platform", XunleiWebCredential.DESKTOP_SEC_CH_UA_PLATFORM)
                    .post(body.toRequestBody(jsonMediaType))
                    .build()
            } else {
                val body = "grant_type=refresh_token" +
                    "&client_id=${XunleiConstants.APP_CLIENT_ID}" +
                    "&client_secret=${XunleiConstants.APP_CLIENT_SECRET}" +
                    "&refresh_token=${java.net.URLEncoder.encode(refreshToken, "UTF-8")}"
                Request.Builder()
                    .url(XunleiConstants.REFRESH_URL)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-Device-Id", deviceId)
                    .post(body.toRequestBody(formMediaType))
                    .build()
            }
            runCatching {
                client.newCall(request).execute().use { resp ->
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    val at = json.optString("access_token").ifBlank { json.optString("accessToken") }
                    val rt = json.optString("refresh_token").ifBlank { json.optString("refreshToken") }
                    if (at.isBlank()) null else {
                        jwtSub(at).takeIf { it.isNotBlank() }?.let { currentUserId = it }
                        currentAccessToken = at
                        at to rt
                    }
                }
            }.getOrNull()
        }

    /**
     * 校验一个 access_token 是否真的能用（网页登录落库前调用）。
     *
     * 只用网页 localStorage 里读到的东西无法判断登录是否已完成——页面在登录过程中会把
     * 中间态写进去，所以这里打一次真实的云盘接口（GET /drive/v1/about）再决定要不要落库；
     * 网络异常也返回 false，交给上层的自动检测继续轮询重试，不会误判成「登录成功」。
     *
     * **必须校验传入的这个 token**（`preferCachedToken = false`）：实例上缓存的 currentAccessToken
     * 属于上一次（可能是另一个账号）的登录，拿它去校验会把「有效」判在错误的账号头上。
     */
    suspend fun verifyAccessToken(
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): Boolean = withContext(Dispatchers.IO) {
        if (accessToken.isBlank()) return@withContext false
        runCatching {
            val request = panRequest(
                "${XunleiConstants.PAN_BASE}/drive/v1/about",
                accessToken, deviceId, captchaToken,
                preferCachedToken = false
            )
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val json = JSONObject(resp.body?.string() ?: "{}")
                // 该接口的返回结构随通道不同：App 通道包在 data 里，网页（webToken）通道是**顶层**
                // kind/quota（没有 data 包裹，实测 `{kind:"drive#about",quota:{...}}`）。只判 data 会把
                // 网页登录的合法 token 误判成无效 →「登录后提示未检测到登录态」。两种结构都接受。
                json.optJSONObject("data") != null || json.optString("kind") == "drive#about"
            }
        }.getOrDefault(false)
    }

    /** 解析 JWT 的 exp（秒）；解析失败返回 0 */
    fun jwtExp(token: String): Long = runCatching {
        val payload = token.split(".").getOrNull(1) ?: return@runCatching 0L
        val json = String(
            android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING)
        )
        JSONObject(json).optLong("exp")
    }.getOrDefault(0L)

    /** 从 JWT 中解析 sub（用户 ID） */
    private fun jwtSub(token: String): String = runCatching {
        val payload = token.split(".").getOrNull(1) ?: return@runCatching ""
        val json = String(
            android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING)
        )
        JSONObject(json).optString("sub")
    }.getOrDefault("")

    /** 解析 v3/login / v3/smslogin 响应 */
    private fun parseLoginResponse(json: JSONObject): XunleiLoginStep {
        val errorCode = json.optString("errorCode")
        if (errorCode == "0" || json.optString("error") == "success") {
            return XunleiLoginStep(
                needSms = false,
                sessionKey = json.optString("loginKey"),
                sessionId = json.optString("sessionID"),
                nickname = json.optString("nickName"),
                userID = json.optString("userID"),
                message = AppStrings.get(R.string.e2_xunlei_login_success)
            )
        }
        // 触发验证面板（review_panel）→ 需要短信验证
        val error = json.optString("error")
        val needSms = error == "review_panel" || errorCode == "1007" ||
            json.optString("verifyType") == "MEA" || json.optString("verifyType").isNotBlank()
        return XunleiLoginStep(
            needSms = needSms,
            reviewUrl = json.optString("reviewurl"), // 短信发不出时可让用户浏览器完成验证（alist 方式）
            message = json.optString("errorDesc").ifBlank { json.optString("error_description") }
        )
    }

    /** 登录请求公共体（对齐官方 app 抓包字段；peerID/devicesign 用动态生成的设备指纹） */
    private fun baseLoginBody(
        deviceId: String,
        clientVersion: String,
        sdkVersion: String,
        creditKey: String = ""
    ): JSONObject = JSONObject()
        .put("protocolVersion", "301")
        .put("sequenceNo", Random.nextLong(10000000, 99999999).toString())
        .put("platformVersion", "10")
        .put("isCompressed", "0")
        .put("appid", "40")
        .put("clientVersion", clientVersion)
        .put("peerID", XunleiDeviceFingerprint.peerId()) // 动态设备 peerID
        .put("appName", "ANDROID-com.xunlei.downloadprovider")
        .put("sdkVersion", sdkVersion)
        .put("devicesign", XunleiDeviceFingerprint.deviceSign()) // 动态设备指纹（§8 公式）
        .put("netWorkType", "WIFI")
        .put("providerName", "NONE")
        .put("deviceModel", "M2004J7AC")
        .put("deviceName", "Xiaomi_M2004j7ac")
        .put("OSVersion", "12")
        .put("creditkey", creditKey)
        .put("hl", "zh-CN")

    // ---------- Pan ----------

    /** 单页文件列表（个人网盘，parent_id 为空=根目录），返回 (文件, 下一页游标 or 空串=末页) */
    private suspend fun getFilesPage(
        parentId: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String,
        pageToken: String
    ): Pair<List<ShareFile>, String> = withContext(Dispatchers.IO) {
        val filters = java.net.URLEncoder.encode("""{"trashed":{"eq":false}}""", "UTF-8")
        val url = buildString {
            append(XunleiConstants.FILES_URL)
            append("?parent_id=").append(parentId)
            append("&page_token=").append(java.net.URLEncoder.encode(pageToken, "UTF-8"))
            append("&limit=100&with_audit=true&filters=").append(filters)
            // 列表行缩略图：不请求这个尺寸的话响应里没有 thumbnail_link（SIZE_SMALL 够 40dp 列表用）
            append("&thumbnail_size=SIZE_SMALL")
        }
        panCall(captchaToken, deviceId, "GET:/drive/v1/files", { t ->
            panRequest(url, accessToken, deviceId, t)
        }) { data ->
            val files = data.optJSONArray("files")?.let(::parseFileArray) ?: emptyList()
            // 解析 next_page_token 作为下一页游标；空串表示已到末页
            val next = data.optString("next_page_token").takeIf { it.isNotBlank() } ?: ""
            files to next
        }
    }

    /** 文件列表（个人网盘，parent_id 为空=根目录；自动翻页，返回该目录下全部文件） */
    suspend fun getFiles(
        parentId: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): List<ShareFile>? {
        val all = mutableListOf<ShareFile>()
        var token = ""
        repeat(100) {            // 封顶 100 页，防异常死循环
            val (files, next) = getFilesPage(parentId, accessToken, deviceId, captchaToken, token)
            all += files
            if (next.isBlank()) return all.ifEmpty { null }
            token = next
        }
        return all.ifEmpty { null }
    }

    /** 创建文件夹（个人网盘），返回新文件夹 id */
    suspend fun createFolder(
        name: String,
        parentId: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): String? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("kind", "drive#folder")
            .put("name", name)
            .put("parent_id", parentId)
            .put("space", "") // 官方 proto 要求字符串，数字会 400
            .toString()
        panCall(captchaToken, deviceId, "POST:/drive/v1/files", { t ->
            panRequest(XunleiConstants.FILES_URL, accessToken, deviceId, t, body)
        }) { data -> data.optString("id").takeIf { it.isNotBlank() } }
    }

    // ---------- 上传 ----------

    /**
     * 上传一个文件到 [parentId] 目录，返回 fileId。
     *
     * 迅雷用「gcid」做秒传判定：把文件按 256 KiB 起、随文件大小指数放大（上限 2 MiB）分块，
     * 每块算 SHA1，再把**这些 SHA1 的原始字节**拼起来整体算一次 SHA1，转大写十六进制。
     * 服务端命中就返回 `UPLOAD_TYPE_INSTANT`（不用传）；否则回 `resumable.params` 的
     * S3 临时凭据，直接分片 PUT 到对象存储（region 固定 `xunlei`）。
     */
    suspend fun upload(
        io: UploadIo,
        file: UploadSource,
        parentId: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): String? = withContext(Dispatchers.IO) {
        require(file.size > 0L) { AppStrings.get(R.string.e2_xunlei_empty_file_unsupported) }
        io.progress(UploadPhase.PREPARING)
        var blockSize = 0x40000L
        while (file.size / blockSize > 0x200 && blockSize < 0x200000L) blockSize *= 2
        val count = maxOf(1L, (file.size + blockSize - 1) / blockSize)
        val blockDigests = (0 until count).map { index ->
            val start = index * blockSize
            io.digestBytes("SHA-1", start, minOf(file.size, start + blockSize))
        }
        val gcid = UploadSigning.gcid(blockDigests)
        val body = JSONObject()
            .put("kind", "drive#file")
            .put("parent_id", parentId)
            .put("name", file.name)
            .put("size", file.size)
            .put("hash", gcid)
            .put("upload_type", "UPLOAD_TYPE_RESUMABLE")
            .put("space", "")
            .toString()
        val task = panCall(captchaToken, deviceId, "POST:/drive/v1/files", { token ->
            panRequest(XunleiConstants.FILES_URL, accessToken, deviceId, token, body)
        }) { data -> data }
        val params = task.optJSONObject("resumable")?.optJSONObject("params")
        val fileId = task.optJSONObject("file")?.optString("id").orEmpty()
            .ifBlank { task.optString("id") }
            .takeIf { it.isNotBlank() }
        if (params != null && params.length() > 0) {
            io.s3Multipart(
                endpoint = params.optString("endpoint"),
                bucket = params.optString("bucket"),
                objectKey = params.optString("key"),
                accessKey = params.optString("access_key_id"),
                secretKey = params.optString("access_key_secret"),
                region = "xunlei",
                securityToken = params.optString("security_token")
            )
        }
        io.progress(UploadPhase.FINISHING, file.size)
        fileId
    }

    /** 文件详情（返回下载直链 links.application/octet-stream.url） */
    suspend fun getFileDetail(
        fileId: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): DownloadLink? = withContext(Dispatchers.IO) {
        val url = "${XunleiConstants.FILES_URL}/$fileId?_magic=2021&usage=PLAY&thumbnail_size=SIZE_LARGE" +
            "&with=hdr10&with=subtitle_files&with=task&with=public_share_tag"
        panCall(captchaToken, deviceId, "GET:/drive/v1/files/$fileId", { t ->
            panRequest(url, accessToken, deviceId, t)
        }) { data ->
            val links = data.optJSONObject("links")
            val urlStr = links?.optJSONObject("application/octet-stream")?.optString("url")
                ?: data.optString("web_content_link")
                ?: ""
            DownloadLink(
                fid = data.optString("id"),
                filename = data.optString("name"),
                downloadUrl = urlStr,
                size = data.optLong("size")
            )
        }
    }

    /** 分享解析（share_id + 可选 pass_code） */
    suspend fun getShare(
        shareId: String,
        passCode: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String,
        pageToken: String = ""
    ): XunleiShareResult? = withContext(Dispatchers.IO) {
        val url = buildString {
            append(XunleiConstants.SHARE_URL)
            append("?share_id=").append(shareId)
            append("&pass_code=").append(java.net.URLEncoder.encode(passCode, "UTF-8"))
            append("&limit=100&page_token=")
                .append(java.net.URLEncoder.encode(pageToken, "UTF-8"))
                .append("&thumbnail_size=SIZE_SMALL")
        }
        val build: (String) -> Request = { t -> panRequest(url, accessToken, deviceId, t) }
        val parse: (JSONObject) -> XunleiShareResult = { data ->
            // 提取码状态检查：PASS_CODE_EMPTY（没填）/ PASS_CODE_ERROR（错误）/ PASS_CODE_NEED（需要）
            // 这三种情况 files 为空数组且 HTTP 200，若不识别会被误判为「此目录为空」
            when (data.optString("share_status")) {
                "PASS_CODE_EMPTY" -> throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_share_enter_passcode))
                "PASS_CODE_ERROR" -> throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_share_passcode_wrong))
                "PASS_CODE_NEED" -> throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_share_passcode_required))
            }
            val files = data.optJSONArray("files")?.let(::parseFileArray) ?: emptyList()
            XunleiShareResult(
                title = data.optString("title"),
                files = files,
                passCodeToken = data.optString("pass_code_token"),
                shareId = shareId,
                nextPageToken = data.optString("next_page_token")
            )
        }
        // 游客模式（无 access_token）走匿名调用：不带验证码、也不刷新 token（见 Agent.md §3.19）
        if (accessToken.isBlank()) {
            panCallAnonymous(captchaToken, deviceId, "GET:/drive/v1/share", build, parse)
        } else {
            panCall(captchaToken, deviceId, "GET:/drive/v1/share", build, parse)
        }
    }

    /** 分享子目录文件列表（share/detail，parent_id + pass_code_token） */
    suspend fun getShareDetail(
        shareId: String,
        parentId: String,
        passCodeToken: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String,
        pageToken: String = ""
    ): XunleiFilePage? = withContext(Dispatchers.IO) {
        val url = buildString {
            append(XunleiConstants.SHARE_DETAIL_URL)
            append("?share_id=").append(shareId)
            append("&parent_id=").append(parentId)
            append("&pass_code_token=").append(java.net.URLEncoder.encode(passCodeToken, "UTF-8"))
            append("&limit=100&page_token=")
                .append(java.net.URLEncoder.encode(pageToken, "UTF-8"))
                .append("&thumbnail_size=SIZE_SMALL")
        }
        val build: (String) -> Request = { t -> panRequest(url, accessToken, deviceId, t) }
        val parse: (JSONObject) -> XunleiFilePage = { data ->
            XunleiFilePage(
                files = data.optJSONArray("files")?.let(::parseFileArray) ?: emptyList(),
                nextPageToken = data.optString("next_page_token")
            )
        }
        // 游客模式（无 access_token）走匿名调用：不带验证码、也不刷新 token（见 Agent.md §3.19）
        if (accessToken.isBlank()) {
            panCallAnonymous(captchaToken, deviceId, "GET:/drive/v1/share/detail", build, parse)
        } else {
            panCall(captchaToken, deviceId, "GET:/drive/v1/share/detail", build, parse)
        }
    }

    /** 转存到指定目录（官方同步返回 RESTORE_COMPLETE + trace_file_ids 映射），返回转存后的新文件 id */
    suspend fun restore(
        shareId: String,
        passCodeToken: String,
        parentFolderId: String,
        fileIds: List<String>,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): String? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("share_id", shareId)
            .put("pass_code_token", passCodeToken)
            .put("parent_id", parentFolderId)
            .put("ancestor_ids", JSONArray())
            .put("file_ids", JSONArray().apply { fileIds.forEach { put(it) } })
            .put("specify_parent_id", true)
            .toString()
        panCall(captchaToken, deviceId, "POST:/drive/v1/share/restore", { t ->
            panRequest(XunleiConstants.RESTORE_URL, accessToken, deviceId, t, body)
        }) { data ->
            // params.trace_file_ids 是 JSON 字符串：{"分享文件id":"转存后新id"}
            val trace = data.optJSONObject("params")?.optString("trace_file_ids").orEmpty()
            runCatching {
                val map = JSONObject(trace)
                fileIds.firstOrNull { map.has(it) }
                    ?.let { map.optString(it) }
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull()
                ?: data.optString("file_id").takeIf { it.isNotBlank() }
        }
    }

    /** 批量删除文件（转存后的临时文件；直链已自带签名，删除不影响下载） */
    suspend fun batchDelete(
        ids: List<String>,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("ids", JSONArray().apply { ids.forEach { put(it) } })
            .put("space", "")
            .toString()
        panCall(captchaToken, deviceId, "POST:/drive/v1/files:batchDelete", { t ->
            panRequest("${XunleiConstants.FILES_URL}:batchDelete", accessToken, deviceId, t, body)
        }) { true }
    }

    /** 轮询转存任务（最多 15 次 × 1s） */
    suspend fun pollTask(taskId: String, accessToken: String, deviceId: String, captchaToken: String): Boolean =
        withContext(Dispatchers.IO) {
            val url = "${XunleiConstants.TASKS_URL}/$taskId?type=share"
            for (i in 0 until 15) {
                val done = runCatching {
                    panCall(captchaToken, deviceId, "GET:/drive/v1/tasks/$taskId", { t ->
                        panRequest(url, accessToken, deviceId, t)
                    }) { data ->
                        val status = data.optString("status").ifBlank { data.optString("phase") }
                        status == "PHASE_TYPE_COMPLETE" || data.optInt("error_code") == 0
                    }
                }.getOrDefault(false)
                if (done) return@withContext true
                delay(1000)
            }
            false
        }

    /** 确保「YunX临时转存」目录存在，返回其 id */
    suspend fun ensureTempDir(
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): String? = withContext(Dispatchers.IO) {
        val root = getFiles("", accessToken, deviceId, captchaToken) ?: emptyList()
        root.firstOrNull { it.isdir && it.fname == XunleiConstants.TEMP_DIR_NAME }?.fid
            ?: createFolder(XunleiConstants.TEMP_DIR_NAME, "", accessToken, deviceId, captchaToken)
    }

    // ---------- 云盘文件管理（迅雷网盘功能） ----------

    /** 网盘空间详情（GET /drive/v1/about：quota.limit / usage） */
    suspend fun getQuota(
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): QuotaInfo? = withContext(Dispatchers.IO) {
        runCatching {
            panCall(captchaToken, deviceId, "GET:/drive/v1/about", { t ->
                panRequest("${XunleiConstants.PAN_BASE}/drive/v1/about", accessToken, deviceId, t)
            }) { data ->
                val quota = data.optJSONObject("quota")
                QuotaInfo(
                    used = quota?.optLong("usage") ?: 0L,
                    total = quota?.optLong("limit") ?: 0L,
                    usedInTrash = quota?.optLong("usage_in_trash") ?: 0L
                )
            }
        }.getOrNull()
    }

    /** 重命名（PATCH /drive/v1/files/{id}，body {"name"}） */
    suspend fun renameFile(
        fileId: String,
        name: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): Boolean = withContext(Dispatchers.IO) {
        panCall(captchaToken, deviceId, "PATCH:/drive/v1/files/$fileId", { t ->
            panRequestM(
                "${XunleiConstants.FILES_URL}/$fileId",
                accessToken, deviceId, t, "PATCH",
                JSONObject().put("name", name).toString()
            )
        }) { data -> data.optString("id").isNotBlank() }
    }

    /** 移动（batchMove：ids + to.parent_id）；返回 task_id */
    suspend fun moveFile(
        fileIds: List<String>,
        toParentId: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): String? = withContext(Dispatchers.IO) {
        panCall(captchaToken, deviceId, "POST:/drive/v1/files:batchMove", { t ->
            panRequestM(
                XunleiConstants.MOVE_URL,
                accessToken, deviceId, t, "POST",
                JSONObject()
                    .put("ids", JSONArray().apply { fileIds.forEach { put(it) } })
                    .put("to", JSONObject().put("parent_id", toParentId).put("space", ""))
                    .put("space", "")
                    .toString()
            )
        }) { data -> data.optString("task_id").takeIf { it.isNotBlank() } }
    }

    /** 创建分享（POST /drive/v1/share，迅雷分享带提取码；官方默认自动生成，可自定义 4 位）
     *  @param expirationDays "-1"=永久 "1"/"7"/"30"=天数（用 [com.yunx.app.data.network.model.ShareExpire.xunleiDays]
     *    从中性码转换，别直接下发中性码，Agent.md §3.20）
     *  @param passCode 自定义提取码（4 位字母数字，留空则服务端自动生成）
     *  @return 分享信息（share_url/pass_code 直接返回，无需二次查询）；接口不返回有效期，
     *    `expiredType` 填 [com.yunx.app.data.network.model.ShareExpire.UNKNOWN]，由调用方用用户所选值覆盖
     */
    suspend fun createShare(
        fileIds: List<String>,
        title: String,
        expirationDays: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String,
        passCode: String = ""
    ): ShareInfo? = withContext(Dispatchers.IO) {
        panCall(captchaToken, deviceId, "POST:/drive/v1/share", { t ->
            panRequestM(
                XunleiConstants.SHARE_CREATE_URL,
                accessToken, deviceId, t, "POST",
                JSONObject()
                    .put("file_ids", JSONArray().apply { fileIds.forEach { put(it) } })
                    .put("share_to", "copy")
                    .put("params", JSONObject()
                        .put("subscribe_push", "false")
                        .put("WithPassCodeInLink", "true")
                        .put("with_pass_code_in_link", "true")
                        .apply { if (passCode.isNotBlank()) put("pass_code", passCode) })
                    .put("title", title.ifBlank { "分享文件" })
                    .put("restore_limit", "-1")
                    .put("expiration_days", expirationDays)
                    .toString()
            )
        }) { data ->
            ShareInfo(
                shareUrl = data.optString("share_url"),
                passcode = data.optString("pass_code"),
                pwdId = data.optString("share_id"),
                title = data.optString("title").ifBlank { title },
                // 响应的 data 里没有有效期字段，中性码由调用方（XunleiCloudViewModel）覆盖
                expiredType = ShareExpire.UNKNOWN
            )
        }
    }

    /** 删除（batchTrash：ids + space，回收站） */
    suspend fun deleteFiles(
        fileIds: List<String>,
        accessToken: String,
        deviceId: String,
        captchaToken: String
    ): Boolean = withContext(Dispatchers.IO) {
        panCall(captchaToken, deviceId, "POST:/drive/v1/files:batchTrash", { t ->
            panRequestM(
                XunleiConstants.TRASH_URL,
                accessToken, deviceId, t, "POST",
                JSONObject()
                    .put("ids", JSONArray().apply { fileIds.forEach { put(it) } })
                    .put("space", "")
                    .toString()
            )
        }) { true }
    }

    // ---------- 请求构造 ----------

    private fun parseFileArray(array: JSONArray): List<ShareFile> = buildList {
        // 迅雷缩略图落在自家 CDN：只认客户端 UA（浏览器 UA 会被降级成错误图/403）
        val thumbnailHeaders = mapOf("User-Agent" to XunleiConstants.APP_UA)
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            add(
                ShareFile(
                    fid = item.optString("id"),
                    fname = item.optString("name"),
                    fsize = item.optLong("size"),
                    isdir = item.optString("kind") == "drive#folder",
                    pdirFid = item.optString("parent_id"),
                    fidToken = "",
                    modifyTime = item.optString("modified_time"),
                    thumbnail = FileThumbnail.of(item.optString("thumbnail_link"), thumbnailHeaders)
                )
            )
        }
    }

    /**
     * pan 请求（Bearer + 设备 + captcha 头，抓包确认无 x-signature）。
     * accessToken 为空 = 游客模式：**不写 Authorization 头** —— 迅雷分享接口允许匿名访问，
     * 但带上失效的 `Bearer ` 反而会被服务端判成 unauthenticated（见 Agent.md §3.19）。
     */
    private fun panRequest(
        url: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String,
        body: String? = null,
        preferCachedToken: Boolean = true
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", XunleiConstants.WEB_UA)
            .header("X-Device-Id", deviceId)
            .header("X-Client-Version", "8.31.0.9726")
            .header("Content-Type", "application/json")
            .header("Origin", "https://pan.xunlei.com")
            .header("Referer", "https://pan.xunlei.com/")
            if (accessToken.isNotBlank()) {
                // 登录态优先用刷新后的 currentAccessToken，避免闭包里的旧值。
                // preferCachedToken=false 时只认传进来的 token（校验「另一份还没落库的凭据」时必须这样）
                val bearer = if (preferCachedToken) currentAccessToken.ifBlank { accessToken } else accessToken
                builder.header("Authorization", "Bearer $bearer")
            }
            if (captchaToken.isNotBlank()) builder.header("X-Captcha-Token", captchaToken)
        return if (body != null) builder.post(body.toRequestBody(jsonMediaType)).build()
        else builder.get().build()
    }

    /** pan 请求（支持 PATCH 等动词，云盘重命名用）；accessToken 为空同 [panRequest]：游客模式不写 Authorization */
    private fun panRequestM(
        url: String,
        accessToken: String,
        deviceId: String,
        captchaToken: String,
        method: String,
        body: String? = null
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", XunleiConstants.WEB_UA)
            .header("X-Device-Id", deviceId)
            .header("X-Client-Version", "8.31.0.9726")
            .header("Content-Type", "application/json")
            .header("Origin", "https://pan.xunlei.com")
            .header("Referer", "https://pan.xunlei.com/")
            if (accessToken.isNotBlank()) {
                builder.header("Authorization", "Bearer ${currentAccessToken.ifBlank { accessToken }}")
            }
            if (captchaToken.isNotBlank()) builder.header("X-Captcha-Token", captchaToken)
        val rb = body?.toRequestBody(jsonMediaType) ?: "{}".toRequestBody(jsonMediaType)
        return when (method) {
            "PATCH" -> builder.patch(rb).build()
            "GET" -> builder.get().build()
            else -> builder.post(rb).build()
        }
    }

    /**
     * pan 请求带验证码自动刷新重试：失败 captcha_invalid → 用旧 token 换新 token → 重试一次（对齐官方）。
     */
    private suspend fun <T> panCall(
        captchaToken: String,
        deviceId: String,
        action: String,
        build: (String) -> Request,
        parse: (JSONObject) -> T
    ): T = panCallInternal(captchaToken, deviceId, action, false, build, parse)

    /**
     * 游客模式的 pan 调用（没有 access_token）：既不带验证码、也不尝试刷新 token / 重试验证码，
     * 把服务端真实错误直接抛给上层 —— 迅雷分享列表接口允许匿名，
     * 带上失效的 `Bearer ` 反而会被判成 unauthenticated（见 Agent.md §3.19）。
     */
    private suspend fun <T> panCallAnonymous(
        captchaToken: String,
        deviceId: String,
        action: String,
        build: (String) -> Request,
        parse: (JSONObject) -> T
    ): T = panCallInternal(captchaToken, deviceId, action, true, build, parse)

    private suspend fun <T> panCallInternal(
        captchaToken: String,
        deviceId: String,
        action: String,
        anonymous: Boolean,
        build: (String) -> Request,
        parse: (JSONObject) -> T
    ): T {
        // 网页账号的 captcha 只有 300s：缓存里过期的绝不再用，直接换新的（本地签名，几百毫秒）。
        // 不这么做的话，每次解析都会先拿死 token 撞一次 captcha_invalid 再重试。
        var token = if (anonymous) {
            captchaToken
        } else {
            val cached = refreshedCaptchas[deviceId]?.takeIf { it.isValid() }
            (cached ?: webCaptchaRefresher(deviceId, action)?.also { refreshedCaptchas[deviceId] = it })
                ?.token ?: captchaToken
        }
        repeat(2) { attempt ->
            val response = client.newCall(build(token)).execute()
            val body = response.use { it.body?.string() ?: throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_response_empty)) }
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_response_parse_failed_http, response.code))
            }
            if (!response.isSuccessful || json.has("error")) {
                val err = json.optString("error")
                // access_token 过期（401/unauthenticated）：refresh_token 换新 → 重新 init captcha → 重试（对齐官方抓包）
                if (!anonymous && (response.code == 401 || err == "unauthenticated") && attempt == 0) {
                    val refreshed = refreshTokenProvider(deviceId)
                    if (refreshed != null) {
                        currentAccessToken = refreshed.first
                        val newCaptcha = webCaptchaRefresher(deviceId, action)
                            ?: initPanCaptcha(deviceId, action, token)
                                ?.let { PanCaptcha(it, Long.MAX_VALUE) }
                        if (newCaptcha != null) {
                            refreshedCaptchas[deviceId] = newCaptcha
                            token = newCaptcha.token
                        }
                        return@repeat
                    }
                }
                if (!anonymous && err == "captcha_invalid" && attempt == 0) {
                    // client_id 配错：回退网页会话也救不回来（网页会话同样只认网页 client_id），
                    // 只会白等十几秒再失败，所以直接报错。
                    if (isClientIdMismatch(json)) {
                        throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_captcha_mismatch))
                    }
                    // 网页账号：本地 9 盐签名换 token（被拒时由实现内部回退网页会话）；
                    // 非网页账号返回 null，继续走原来的 App 通道 captcha_sign 重签。
                    val newCaptcha = webCaptchaRefresher(deviceId, action)
                        ?: initPanCaptcha(deviceId, action, token)
                            ?.let { PanCaptcha(it, Long.MAX_VALUE) }
                    if (newCaptcha != null) {
                        refreshedCaptchas[deviceId] = newCaptcha
                        token = newCaptcha.token
                        return@repeat
                    }
                }
                val msg = json.optString("error_description").ifBlank { json.optString("message") }
                    .ifBlank { err }.ifBlank { AppStrings.get(R.string.e2_xunlei_request_failed) }
                throw QuarkApiException(msg)
            }
            return parse(json.optJSONObject("data") ?: json)
        }
        throw QuarkApiException(AppStrings.get(R.string.e2_xunlei_captcha_refresh_failed))
    }

    /** 服务端是否明确回了 client_id 配错（`error_details[].detail = "client_id not match"`） */
    private fun isClientIdMismatch(json: JSONObject): Boolean =
        json.toString().contains("client_id not match")

    /** 用请求对应 action + 正确 captcha_sign 初始化 captcha（pan 专用，alist 算法已验证）。
     * 算法：raw = client_id+client_version+package_name+device_id+timestamp_ms，10 层 md5(raw+salt)，sign="1."+结果 */
    private suspend fun initPanCaptcha(deviceId: String, action: String, oldToken: String): String? =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis().toString()
            val sign = buildCaptchaSign(deviceId, ts)
            val body = JSONObject()
                .put("client_id", XunleiConstants.APP_CLIENT_ID)
                .put("action", action)
                .put("device_id", deviceId)
                .put("redirect_uri", "xlaccsdk01://xunlei.com/callback?state=harbor")
                .put(
                    "meta",
                    JSONObject()
                        .put("client_version", XunleiConstants.APP_CLIENT_VERSION)
                        .put("package_name", XunleiConstants.APP_PACKAGE_NAME)
                        .put("timestamp", ts)
                        .put("captcha_sign", sign)
                        .put("user_id", currentUserId) // 真实 user_id，空会得到降级 token（POST 类接口拒绝）
                )
                .put("captcha_token", oldToken)
                .toString()
            val request = Request.Builder()
                .url(XunleiConstants.CAPTCHA_INIT_URL)
                .header("User-Agent", XunleiConstants.APP_UA)
                .header("Accept", "application/json;charset=UTF-8")
                .header("Content-Type", "application/json")
                .header("X-Client-Id", XunleiConstants.APP_CLIENT_ID)
                .header("X-Device-Id", deviceId)
                .header("X-Client-Version", "8.31.0.9726")
                .post(body.toRequestBody(jsonMediaType))
                .build()
            runCatching {
                client.newCall(request).execute().use { resp ->
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    json.optString("captcha_token").takeIf { it.isNotBlank() }
                }
            }.getOrNull()
        }

    /**
     * 网页通道 captcha/init：本地用网页 9 盐签名换 token（不依赖隐藏 WebView）。
     *
     * 网页的 `captcha_sign` 约一天有效（每天 00:00 失效），换来的 token 只有 300s，
     * 所以这里每次需要 token 就现签一次；签名被服务端拒绝（盐/版本轮换）返回 [WebCaptchaInit.Failed]，
     * 由调用方回退网页会话。`client_id not match` 单独返回：那种情况换谁都救不回来，不能回退。
     */
    suspend fun initWebCaptcha(deviceId: String, action: String): WebCaptchaInit =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis()
            val sign = XunleiWebCredential.computeCaptchaSign(deviceId, ts)
            val body = JSONObject()
                .put("client_id", XunleiWebCredential.CLIENT_ID)
                .put("action", action)
                .put("device_id", deviceId)
                .put(
                    "meta",
                    JSONObject()
                        .put("username", "")
                        .put("phone_number", "")
                        .put("email", "")
                        .put("package_name", XunleiWebCredential.WEB_PACKAGE_NAME)
                        .put("client_version", XunleiWebCredential.WEB_CLIENT_VERSION)
                        .put("captcha_sign", sign)
                        .put("timestamp", ts.toString())
                        .put("user_id", currentUserId)
                )
                .toString()
            val request = Request.Builder()
                .url(XunleiConstants.CAPTCHA_INIT_URL)
                .header("Accept", "*/*")
                .header("Content-Type", "text/plain;charset=UTF-8")
                .header("Origin", "https://pan.xunlei.com")
                .header("Referer", "https://pan.xunlei.com/")
                .header("User-Agent", XunleiConstants.WEB_UA)
                .post(body.toRequestBody(jsonMediaType))
                .build()
            runCatching {
                client.newCall(request).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(text) }.getOrNull()
                    if (json == null) return@use WebCaptchaInit.Failed
                    val token = json.optString("captcha_token")
                    if (resp.isSuccessful && token.isNotBlank()) {
                        // 与网页一致：提前 30s 视为过期，避免踩在边界上刚好失效
                        val ttl = json.optLong("expires_in", 300L).coerceAtLeast(1L)
                        val expiresAt = System.currentTimeMillis() + ttl * 1000L - 30_000L
                        WebCaptchaInit.Ok(PanCaptcha(token, expiresAt))
                    } else {
                        DiagnosticLog.warn(
                            DiagnosticLog.NETWORK,
                            "xunlei_web_captcha_init_failed",
                            "status=${resp.code} err=${json.optString("error")} " +
                                "desc=${json.optString("error_description")} " +
                                "details=${json.optString("error_details")}"
                        )
                        val detail = json.toString()
                        if (detail.contains("client_id not match")) {
                            WebCaptchaInit.ClientIdMismatch
                        } else {
                            WebCaptchaInit.Failed
                        }
                    }
                }
            }.getOrElse { WebCaptchaInit.Failed }
        }

    /** captcha_sign：client_id+client_version+package_name+device_id+timestamp_ms → 10 层 md5(raw+salt)，前缀 "1." */
    private fun buildCaptchaSign(deviceId: String, tsMs: String): String {
        var h = XunleiConstants.APP_CLIENT_ID + XunleiConstants.APP_CLIENT_VERSION +
            XunleiConstants.APP_PACKAGE_NAME + deviceId + tsMs
        for (salt in XunleiConstants.CAPTCHA_SALTS) {
            h = md5Hex(h + salt)
        }
        return "1.$h"
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 迅雷中文口令（如「张三丰资源」）→ 带提取码的分享链接（免登录）。
     *
     * 口令是「分享链接 + 提取码」的打包形式：把口令当关键词打 shoulei 的搜索跳转接口，
     * `ext.kouling_type == "share_page"` 时 `location` 就是带 `pwd` 的分享页地址（明文，无需解密）；
     * 没有对应资源时只返回 `search_url`，这里按「口令无效」抛出。
     * 纯逻辑（判定 / 拼 URL / 解 location）在 [XunleiKouling]，便于单测。
     */
    suspend fun parseKouling(keyword: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(XunleiKouling.buildJumpUrl(keyword))
            .header("User-Agent", XunleiKouling.USER_AGENT)
            .header("Accept", "*/*")
            .header("Origin", XunleiKouling.ORIGIN)
            .header("Referer", XunleiKouling.REFERER)
            .header("Accept-Language", "zh-CN")
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                // 5xx 是迅雷侧服务异常（issue #271 的 502），不是口令无效；给可操作的提示而不是 HTTP 码
                throw IllegalStateException(
                    if (resp.code in 500..599) {
                        AppStrings.get(R.string.e2_kouling_service_unavailable)
                    } else {
                        AppStrings.get(R.string.e2_xunlei_kouling_http_failed, resp.code)
                    }
                )
            }
            val json = runCatching { JSONObject(body) }.getOrNull()
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_xunlei_kouling_bad_response))
            val type = json.optJSONObject("ext")?.optString("kouling_type").orEmpty()
            if (type != "share_page") throw IllegalStateException(AppStrings.get(R.string.e2_xunlei_kouling_no_share, keyword))
            XunleiKouling.shareUrlFromLocation(json.optString("location"))
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_xunlei_kouling_no_share, keyword))
        }
    }

    companion object {
        /** 设备 ID：动态生成的设备指纹（进程启动时由 Application 初始化并持久化） */
        fun newDeviceId(): String = XunleiDeviceFingerprint.deviceId()

        /**
         * 解析 reviewurl（review_panel 返回的验证面板链接）的查询参数。
         * 响应体通常自带 creditkey / token，可优先用于自有短信登录流，而非跳外部浏览器。
         */
        fun parseReviewUrl(reviewUrl: String): Map<String, String> {
            val map = mutableMapOf<String, String>()
            runCatching {
                val q = reviewUrl.substringAfter('?', "")
                q.split('&').forEach { pair ->
                    val parts = pair.split('=', limit = 2)
                    if (parts.size == 2) {
                        map[parts[0]] = java.net.URLDecoder.decode(parts[1], "UTF-8")
                    } else if (parts.size == 1 && parts[0].isNotBlank()) {
                        map[parts[0]] = ""
                    }
                }
            }
            return map
        }
    }
}
