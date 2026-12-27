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
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import com.yunx.app.data.upload.UploadIo
import com.yunx.app.data.upload.UploadPhase
import com.yunx.app.data.upload.UploadSource
import com.yunx.app.util.AppStrings
import org.json.JSONObject
import java.net.URI

/** 个人盘登录态参数（文档 §B1）。 */
data class LanzouLoginParams(val uid: String, val vei: String)

/** 文件夹分页参数（文档 §A7）。 */
data class LanzouFolderParams(val lx: String, val fid: String, val t: String, val k: String)

/** 分享页解析结果。 */
data class LanzouSharePage(
    val shareUrl: String,
    val baseUrl: String,
    val title: String,
    val isFolder: Boolean,
    val needsPwd: Boolean,
    val iframeUrl: String?,
    val fileId: String?,
    val folderParams: LanzouFolderParams?,
    val html: String,
    val singleFile: ShareFile?
)

/**
 * 蓝奏云 API 封装（文档 §3/§4）：
 * - 匿名分享：分享页 HTML → 同源 iframe → ajaxm/ajaxfile 取参数 → HEAD 探测直链 → 验证并下载；
 * - 个人盘：Cookie（ylogin + phpdisk_info）→ mydisk.php 取 uid/vei → doupload.php 系列 task。
 */
class LanzouApi(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() }
) {
    private val client get() = clientProvider()
    private val noRedirect get() = client.newBuilder().followRedirects(false).build()

    // 蓝奏可能返回 acw_sc__v2 的 JS 校验页（并下发 down_ip 等 Cookie）：
    // 按 host 记录 Cookie，遇到校验页时本地计算 Cookie 并重放一次（acw_sc__v2 的置换算法见本文件）。
    private val cookieJar = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String>>()

    private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull().orEmpty()

    private fun setCookie(host: String, name: String, value: String) {
        if (host.isBlank()) return
        cookieJar.getOrPut(host) { java.util.concurrent.ConcurrentHashMap() }[name] = value
    }

    private fun cookieHeader(host: String): String =
        cookieJar[host]?.entries?.joinToString("; ") { "${it.key}=${it.value}" } ?: ""

    /** 合并按域 Cookie 罐与调用方追加的 Cookie 串（如 down_ip=1）。 */
    private fun mergedCookie(host: String, extra: String?): String =
        listOfNotNull(
            cookieHeader(host).takeIf { it.isNotEmpty() },
            extra?.takeIf { it.isNotBlank() }
        ).joinToString("; ")

    // ---------- 个人盘（文档 §4） ----------

    /** B1：从 mydisk.php 提取 uid / vei。 */
    suspend fun fetchLoginParams(cookie: String): LanzouLoginParams? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(LanzouConstants.MYDISK_FILES_URL)
            .header("Cookie", cookie)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .header("Referer", LanzouConstants.MYDISK_URL)
            .header("Origin", LanzouConstants.ORIGIN)
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_invalid))
            val html = resp.body?.string().orEmpty()
            // 文件页里形如：url:'/doupload.php?uid=4133097', data:{ 'vei':'B1UHVFBWVQgFB1JWAFo=' }
            // uid 出现在 URL（uid=数字）；vei 带引号包裹、值为含 '=' 的 base64 —— 两者都要兼容。
            val uid = Regex("""uid['"]?\s*[=:]\s*['"]?(\d{1,20})""").find(html)?.groupValues?.get(1)
            val vei = Regex("""vei['"]?\s*[=:]\s*['"]?([A-Za-z0-9_\-+/=]{1,256})""").find(html)?.groupValues?.get(1)
            if (uid.isNullOrBlank() || vei.isNullOrBlank()) {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_invalid))
            }
            LanzouLoginParams(uid, vei)
        }
    }

    /**
     * 原生账号密码登录（官网 accounts.woozooo.com）：
     * 1) POST /accounts.php（表单 task=uselogin / username / password / ref=pc.woozooo.com）；
     *    若返回 JS 人机校验页（`arg1` + acw_sc__v2）则计算 Cookie 后重试（最多 4 次）；
     * 2) 成功响应 `{zt:'1', msgs:<中转鉴权 URL>}` → GET msgs（带 Cookie、跟随跳转）下发登录 Cookie；
     * 3) 返回 `ylogin=..; ylogins=..; uag=..; phpdisk_info=..; lanzou_ifo=..`。
     * 失败抛 IllegalStateException（服务端 msg，如「密码错误」「用户名不正确」）。
     */
    suspend fun login(account: String, password: String): String = withContext(Dispatchers.IO) {
        val name = account.trim()
        if (name.isEmpty() || password.isEmpty()) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_credentials_required))
        val jar = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String>>()
        val loginClient = client.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .cookieJar(object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    cookies.forEach { c ->
                        jar.getOrPut(url.host) { java.util.concurrent.ConcurrentHashMap() }[c.name] = c.value
                    }
                }

                override fun loadForRequest(url: HttpUrl): List<Cookie> =
                    jar[url.host]?.map { (k, v) ->
                        Cookie.Builder().domain(url.host).path("/").name(k).value(v).build()
                    } ?: emptyList()
            })
            .build()
        val headers = Headers.Builder()
            .add("User-Agent", LanzouConstants.WEB_UA)
            .add("Origin", LanzouConstants.ACCOUNTS_ORIGIN)
            .add("Referer", "${LanzouConstants.ACCOUNTS_ORIGIN}/accounts.php?action=login&ref=${LanzouConstants.LOGIN_REF}")
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Accept", "application/json, text/javascript, */*; q=0.01")
            .build()
        fun postLogin(): String {
            val form = FormBody.Builder()
                .add("task", "uselogin")
                .add("username", name)
                .add("password", password)
                .add("ref", LanzouConstants.LOGIN_REF)
                .build()
            loginClient.newCall(
                Request.Builder().url(LanzouConstants.ACCOUNTS_URL).headers(headers).post(form).build()
            ).execute().use { return it.body?.string().orEmpty() }
        }

        var body = postLogin()
        var attempt = 0
        while (attempt < 4 && body.contains("arg1=") && !body.contains("\"zt\"")) {
            val arg1 = Regex("""arg1\s*=\s*'([0-9A-Fa-f]{40})'""").find(body)?.groupValues?.getOrNull(1)
                ?: break
            jar.getOrPut("accounts.woozooo.com") { java.util.concurrent.ConcurrentHashMap() }["acw_sc__v2"] = acwScV2(arg1)
            body = postLogin()
            attempt++
        }

        val json = runCatching { JSONObject(body) }.getOrElse {
            throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_failed))
        }
        if (json.optString("zt") != "1") {
            throw IllegalStateException(json.optString("msgs").ifBlank { AppStrings.get(R.string.e2_lanzou_login_failed_credentials) })
        }
        val msgs = json.optString("msgs")
        if (msgs.isNotBlank()) {
            runCatching {
                loginClient.newCall(
                    Request.Builder().url(msgs).headers(
                        Headers.Builder()
                            .add("User-Agent", LanzouConstants.WEB_UA)
                            .add("Referer", "${LanzouConstants.ACCOUNTS_ORIGIN}/")
                            .build()
                    ).get().build()
                ).execute().use { it.body?.string() }
            }
            // 再访问一次文件页：获取/固定 PHPSESSID（vei 与该会话绑定，后续 doupload 需同一会话）
            runCatching {
                loginClient.newCall(
                    Request.Builder().url(LanzouConstants.MYDISK_FILES_URL).headers(
                        Headers.Builder()
                            .add("User-Agent", LanzouConstants.WEB_UA)
                            .add("Referer", LanzouConstants.MYDISK_URL)
                            .build()
                    ).get().build()
                ).execute().use { it.body?.string() }
            }
        }
        // 汇总 pc.woozooo.com 域下全部 Cookie（含 PHPSESSID），与网页登录得到的 Cookie 串等价
        val pc = jar["pc.woozooo.com"].orEmpty()
        val cookie = pc.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (!cookie.contains("ylogin") || !cookie.contains("phpdisk_info")) {
            throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_no_credential))
        }
        cookie
    }

    /**
     * 计算 JS 人机校验 Cookie `acw_sc__v2`（固定公开变换，仅字符串运算、不执行页面脚本）：
     * 页面给 40 位十六进制 `arg1`，按固定位置重排后与掩码逐字节异或。
     */
    private fun acwScV2(arg1: String): String {
        val pos = intArrayOf(
            15, 35, 29, 24, 33, 16, 1, 38, 10, 9, 19, 31, 40, 27, 22, 23, 25, 13, 6, 11,
            39, 18, 20, 8, 14, 21, 32, 26, 2, 30, 7, 4, 17, 5, 3, 28, 34, 37, 12, 36
        )
        val mask = "3000176000856006061501533003690027800375"
        val q = CharArray(pos.size)
        for (x in arg1.indices) {
            for (z in pos.indices) {
                if (pos[z] == x + 1) q[z] = arg1[x]
            }
        }
        val u = String(q)
        return buildString {
            var i = 0
            while (i + 2 <= u.length && i + 2 <= mask.length) {
                val a = u.substring(i, i + 2).toInt(16)
                val b = mask.substring(i, i + 2).toInt(16)
                append("%02x".format(a xor b))
                i += 2
            }
        }
    }

    /** 个人盘列目录：文件夹（task=47）+ 文件（task=5）合并。 */
    suspend fun listCloudFiles(cookie: String, uid: String, vei: String, folderId: String): List<ShareFile> =
        withContext(Dispatchers.IO) {
            val result = mutableListOf<ShareFile>()
            // 文件夹
            val folderJson = doupload(cookie, uid, vei, listOf("task" to "47", "folder_id" to folderId), allowEnd = true)
            folderJson.optJSONArray("text")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = firstNonBlank(item.optString("fol_id"), item.optString("id"))
                    if (id.isBlank()) continue
                    result.add(
                        ShareFile(
                            fid = LanzouConstants.FOLDER_PREFIX + id,
                            fname = firstNonBlank(item.optString("name"), item.optString("name_all")),
                            fsize = 0L,
                            isdir = true,
                            pdirFid = folderId,
                            fidToken = "",
                            modifyTime = item.optString("time")
                        )
                    )
                }
            }
            // 文件
            val seen = mutableSetOf<String>()
            var pg = 1
            while (pg <= LanzouConstants.MAX_FILE_PAGES) {
                val json = doupload(
                    cookie, uid, vei,
                    listOf("task" to "5", "folder_id" to folderId, "pg" to pg.toString()),
                    allowEnd = true
                )
                val arr = json.optJSONArray("text")
                if (arr == null || arr.length() == 0) break
                var added = 0
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isBlank() || !seen.add(id)) continue
                    result.add(
                        ShareFile(
                            fid = LanzouConstants.FILE_PREFIX + id,
                            fname = firstNonBlank(item.optString("name_all"), item.optString("name")),
                            fsize = parseDisplaySize(item.optString("size")),
                            isdir = false,
                            pdirFid = folderId,
                            fidToken = "",
                            modifyTime = item.optString("time")
                        )
                    )
                    added++
                }
                if (added == 0) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_file_paging_duplicate))
                pg++
            }
            result
        }

    /** B4：新建文件夹，返回新目录 id。 */
    suspend fun createFolder(cookie: String, uid: String, vei: String, parentId: String, name: String): String =
        withContext(Dispatchers.IO) {
            val json = doupload(
                cookie, uid, vei,
                listOf(
                    "task" to "2",
                    "parent_id" to parentId,
                    "folder_name" to name,
                    "folder_description" to ""
                )
            )
            val text = json.optString("text")
            if (!Regex("""^\d+$""").matches(text)) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_folder_info_missing))
            text
        }

    /**
     * B12：个人盘上传。蓝奏只有这一条上传通道——整个文件走一次 multipart POST，
     * **没有分片、没有秒传、没有预上传/合并**，所以大文件体验取决于网络稳定性。
     *
     * 成功判定看响应 `zt`：1 成功；4 请求频繁；9 登录过期。
     * 文件 id 取 `text[0].id`，与列表里的 `f:<id>` 前缀保持一致。
     */
    suspend fun upload(
        io: UploadIo,
        file: UploadSource,
        parentFolderId: String,
        cookie: String,
        uid: String,
        vei: String
    ): String? = withContext(Dispatchers.IO) {
        io.progress(UploadPhase.PREPARING)
        val response = io.send(
            url = "${LanzouConstants.HTML5UP_URL}?uid=$uid&vei=$vei",
            method = "POST",
            headers = mapOf(
                "Cookie" to cookie,
                "User-Agent" to LanzouConstants.WEB_UA,
                "Referer" to LanzouConstants.MYDISK_URL,
                "Origin" to LanzouConstants.ORIGIN
            ),
            fields = listOf(
                "task" to "1",
                "vie" to "2",
                "ve" to "2",
                "id" to "WU_FILE_0",
                "name" to file.name,
                "folder_id_bb_n" to parentFolderId.ifBlank { LanzouConstants.ROOT_FOLDER_ID }
            ),
            fieldName = "upload_file",
            retries = 0
        )
        if (response.code == 401 || response.code == 403) {
            throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_expired))
        }
        if (!response.isSuccessful) {
            throw IllegalStateException(AppStrings.get(R.string.e2_upload_failed_http, response.code))
        }
        io.progress(UploadPhase.FINISHING, file.size)
        val json = runCatching { JSONObject(response.body) }.getOrElse {
            if (response.body.trimStart().startsWith("<")) {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_page_before_upload))
            }
            throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_upload_response_invalid))
        }
        val zt = json.optInt("zt", -1)
        if (zt != 1) {
            val info = json.optString("info").replace(Regex("<[^>]*>"), "").trim()
            when (zt) {
                4 -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent_short))
                9 -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_expired))
                else -> throw IllegalStateException(
                    AppStrings.get(R.string.e2_lanzou_upload_failed_zt, zt) +
                        if (info.isNotBlank()) AppStrings.get(R.string.e2_lanzou_upload_failed_detail, info)
                        else AppStrings.get(R.string.e2_lanzou_upload_failed_hint)
                )
            }
        }
        val id = json.optJSONArray("text")?.optJSONObject(0)?.optString("id").orEmpty()
        if (id.isBlank()) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_upload_file_info_missing))
        LanzouConstants.FILE_PREFIX + id
    }

    /** B5：重命名文件夹。 */
    suspend fun renameFolder(cookie: String, uid: String, vei: String, folderId: String, newName: String) =
        withContext(Dispatchers.IO) {
            doupload(
                cookie, uid, vei,
                listOf(
                    "task" to "4",
                    "folder_id" to folderId,
                    "folder_name" to newName,
                    "folder_description" to ""
                )
            )
        }

    /** B6：重命名文件。 */
    suspend fun renameFile(cookie: String, uid: String, vei: String, fileId: String, newName: String) =
        withContext(Dispatchers.IO) {
            doupload(
                cookie, uid, vei,
                listOf("task" to "46", "file_id" to fileId, "file_name" to newName, "type" to "2")
            )
        }

    /** B7：移动文件（逐个）。 */
    suspend fun moveFile(cookie: String, uid: String, vei: String, folderId: String, fileId: String) =
        withContext(Dispatchers.IO) {
            doupload(cookie, uid, vei, listOf("task" to "20", "folder_id" to folderId, "file_id" to fileId))
        }

    /** B8：删除文件夹。 */
    suspend fun deleteFolder(cookie: String, uid: String, vei: String, folderId: String) =
        withContext(Dispatchers.IO) {
            doupload(cookie, uid, vei, listOf("task" to "3", "folder_id" to folderId))
        }

    /** B9：删除文件。 */
    suspend fun deleteFile(cookie: String, uid: String, vei: String, fileId: String) =
        withContext(Dispatchers.IO) {
            doupload(cookie, uid, vei, listOf("task" to "6", "file_id" to fileId))
        }

    /** B10：获取文件分享链接。 */
    suspend fun createFileShare(cookie: String, uid: String, vei: String, fileId: String): ShareInfo =
        withContext(Dispatchers.IO) {
            val json = doupload(cookie, uid, vei, listOf("task" to "22", "file_id" to fileId))
            val info = json.optJSONObject("info") ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_link_missing))
            buildShareInfo(info.optString("f_id"), info.optString("is_newd"), info.optString("pwd"))
        }

    /** B11：获取文件夹分享链接。 */
    suspend fun createFolderShare(cookie: String, uid: String, vei: String, folderId: String): ShareInfo =
        withContext(Dispatchers.IO) {
            val json = doupload(cookie, uid, vei, listOf("task" to "18", "file_id" to folderId))
            val info = json.optJSONObject("info") ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_link_missing))
            buildShareInfo(info.optString("new_url"), info.optString("is_newd"), info.optString("pwd"))
        }

    // ---------- 匿名分享（文档 §3） ----------

    /** A1/A2：获取分享页并解析（文件夹分享 / 文件分享）。 */
    suspend fun resolveShare(shareUrl: String, pwd: String?): LanzouSharePage = withContext(Dispatchers.IO) {
        val normalized = LanzouConstants.normalizeShareUrl(shareUrl)
        val html = fetchPageFollowingLanzou(normalized)
        val uri = URI(normalized)
        val origin = "${uri.scheme}://${uri.host}"
        val title = extractTitle(html)
        val needsPwd = html.contains("请输入密码") || html.contains("id=\"pwbox\"") ||
            html.contains("input_password") || html.contains("密码不正确") ||
            // 新版模板用 `function down_p(` 标记「这个分享要提取码」，页面上不再有中文提示
            html.contains("function down_p(")
        val isFolder = html.contains("filemoreajax") || html.contains("class=\"filemore\"") ||
            html.contains("file_more")
        val iframeUrl = Regex("""<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?.let { absolutize(origin, it) }
        val fileId = Regex("""(?:ajaxm|ajaxfile)\.php\?file=(\d+)""").find(html)?.groupValues?.get(1)
            ?: Regex("""name=["']file["']\s+value=["'](\d+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""file=(\d+)""").find(html)?.groupValues?.get(1)
        val folderParams = if (isFolder) {
            val lx = jsVar(html, "lx")
            val fid = jsVar(html, "fid") ?: uri.path.substringAfterLast('/')
            val t = jsVar(html, "t")
            val k = jsVar(html, "k")
            if (lx != null && t != null && k != null) LanzouFolderParams(lx, fid, t, k) else null
        } else null
        val shareId = uri.path.trim('/').substringAfterLast('/').ifBlank { uri.path.trim('/') }
        // 单文件分享的展示大小：从页面文本「文件大小：1.5 M」里读
        val displaySize = Regex("""(?:文件大小|大小)\s*[:：]\s*([\d.]+)\s*([KMGT]?)(?:i?B)?""", RegexOption.IGNORE_CASE)
            .find(html)?.let { parseDisplaySize("${it.groupValues[1]} ${it.groupValues[2]}") } ?: 0L
        val singleFile = if (!isFolder) {
            ShareFile(
                fid = shareId,
                fname = title,
                fsize = displaySize,
                isdir = false,
                pdirFid = "",
                fidToken = ""
            )
        } else null
        LanzouSharePage(
            shareUrl = normalized,
            baseUrl = origin,
            title = title.ifBlank { "蓝奏分享" },
            isFolder = isFolder,
            needsPwd = needsPwd,
            iframeUrl = iframeUrl,
            fileId = fileId,
            folderParams = folderParams,
            html = html,
            singleFile = singleFile
        )
    }

    /** A7：文件夹分页列表。 */
    suspend fun listShareFolder(page: LanzouSharePage, pwd: String?, dirFid: String): List<ShareFile> =
        withContext(Dispatchers.IO) {
            val params = page.folderParams
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_paging_error))
            val all = mutableListOf<ShareFile>()
            val seen = mutableSetOf<String>()
            var pg = 1
            var retries = 0
            while (pg <= LanzouConstants.MAX_FOLDER_PAGES) {
                // 翻页之间退避：蓝奏对连续分页很敏感，实测每页前要等 600ms×(retries+1)。
                // 旧实现只在抛异常时 delay，正常翻页直接连打，容易触发 zt=4（频繁）。
                if (pg > 1 || retries > 0) delay(if (retries > 0) 600L * (retries + 1) else 250L)
                var body: JSONObject? = null
                try {
                    body = formPost(
                        url = "${page.baseUrl}/filemoreajax.php",
                        fields = listOf(
                            "lx" to params.lx,
                            "fid" to params.fid,
                            "t" to params.t,
                            "k" to params.k,
                            "pwd" to pwd.orEmpty(),
                            "pg" to pg.toString()
                        ),
                        referer = page.shareUrl,
                        origin = page.baseUrl,
                        cookie = null
                    )
                } catch (e: Exception) {
                    retries++
                    if (retries > 2) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent))
                }
                val pageBody = body ?: continue
                val zt = pageBody.optInt("zt", 0)
                // zt=4 是「请求太频繁」：不换页、只退避后重试同一页（最多 2 次）
                if (zt == 4) {
                    retries++
                    if (retries > 2) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent))
                    continue
                }
                retries = 0
                if (zt == 2) return@withContext all
                if (zt == 3) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_passcode_wrong))
                if (zt != 1) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_failed))
                val arr = pageBody.optJSONArray("text")
                if (arr == null || arr.length() == 0) break
                var added = 0
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    // 文件夹成员的 id 可能是 `iXXXX?...`（带签名参数）：裸 id 用于去重/匹配，
                    // 完整地址存进 fidToken —— 取下载参数时要用它二次落地成员自己的分享页，
                    // 否则文件夹里的文件永远取不到 sign。
                    val reference = item.optString("id")
                    if (reference.isBlank()) continue
                    val id = reference.substringBefore('?')
                    if (id.isBlank() || !seen.add(id)) continue
                    all.add(
                        ShareFile(
                            fid = id,
                            fname = firstNonBlank(item.optString("name_all"), item.optString("name")),
                            fsize = parseDisplaySize(item.optString("size")),
                            isdir = false,
                            pdirFid = "",
                            fidToken = if (reference.contains('?')) "${page.baseUrl}/$reference" else "",
                            modifyTime = item.optString("time")
                        )
                    )
                    added++
                }
                if (added == 0) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_paging_duplicate))
                pg++
            }
            all
        }

    /** A2-A6：获取分享文件下载直链（匿名）。 */
    suspend fun getShareDownloadLink(page: LanzouSharePage, file: ShareFile, pwd: String?): DownloadLink =
        withContext(Dispatchers.IO) {
            val origin = page.baseUrl
            // ★ 文件夹分享的成员：落地页里没有该文件的下载参数（没有 ajaxm?file=N，也没有 sign），
            //   必须先用成员自己的地址（listShareFolder 存在 fidToken 里的 `iXXXX?...`）二次落地，
            //   再从这个成员页取参（文件夹页本身没有这些参数）。
            val memberUrl = file.fidToken.takeIf { it.isNotBlank() }
            var referer = memberUrl ?: page.shareUrl
            var html = if (memberUrl != null) fetchPageFollowingLanzou(memberUrl) else page.html
            // A2：同源 iframe 下载页（从当前落地页里取，成员页也走同一套）
            val iframeSrc = Regex("""<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
                ?.let { absolutize(origin, it) }
            if (iframeSrc != null) {
                val iframeUri = runCatching { URI(iframeSrc) }.getOrNull()
                if (iframeUri != null && iframeUri.host.equals(URI(referer).host, ignoreCase = true)) {
                    html = fetchPage(iframeSrc, referer, null)
                    referer = iframeSrc
                } else if (iframeUri != null && iframeUri.host != null) {
                    throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_page_invalid))
                }
            }
            val fileId = page.fileId
                ?: Regex("""(?:ajaxm|ajaxfile)\.php\?file=(\d+)""").find(html)?.groupValues?.get(1)
                ?: Regex("""file=(\d+)""").find(html)?.groupValues?.get(1)
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_failed))
            // A3：取下载参数（新版模板放在 data 对象里，旧版是 var）
            // 是否走「带密码」分支要看**页面本身**要不要提取码，不能只看用户填没填：
            // 不需要密码的分享被塞进 p/kd 分支会直接失败，需要密码的分享填了码也可能被当普通页。
            val passwordRequired = page.needsPwd || html.contains("function down_p(")
            if (passwordRequired && pwd.isNullOrBlank()) {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_passcode_required))
            }
            val withPwd = passwordRequired && !pwd.isNullOrBlank()
            // 下载接口可能在同源，也可能在 apifile.woozooo.com（新版页面用 domain1/domain2 或 url: 给出完整地址）
            val ajaxUrl = resolveAjaxUrl(html, origin, fileId, withPwd)
            // 新版把参数放在 data:{action:'downprocess',sign:…} 里，旧版才是 var sign / wp_sign
            val downData = dataObjects(html).lastOrNull {
                it["action"] == "downprocess" && !it["sign"].isNullOrBlank()
            }
            val sign = downData?.get("sign")
                ?: jsVar(html, "wp_sign")
                ?: jsVar(html, "sign")
                ?: inputValue(html, "sign")
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_params_missing))
            val fields = mutableListOf<Pair<String, String>>()
            fields += "action" to "downprocess"
            fields += "sign" to sign
            if (withPwd) {
                fields += "p" to pwd!!
                fields += "kd" to "1"
            } else {
                // 无密码协议：signs/websignkey 来自 ajaxdata（或 data 对象），websign 原样透传，kd 固定 1。
                // key 为空时服务端必拒 —— 这时直接报「缺少下载参数」，别把空 key 发出去换一个看不懂的失败。
                val ajaxData = jsVar(html, "ajaxdata") ?: downData?.get("signs") ?: ""
                val key = downData?.get("websignkey")?.takeIf { it.isNotBlank() }
                    ?: ajaxData.ifBlank { jsVar(html, "websignkey") ?: inputValue(html, "websignkey") ?: "" }
                if (key.isBlank()) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_params_missing))
                if (ajaxData.isNotBlank()) fields += "signs" to ajaxData
                fields += "websignkey" to key
                fields += "websign" to (downData?.get("websign") ?: jsVar(html, "websign") ?: "")
                fields += "kd" to "1"
                fields += "ves" to "1"
            }
            val ajaxJson = formPost(ajaxUrl, fields, referer, origin, null)
            validateAjax(ajaxJson)
            val dom = ajaxJson.optString("dom")
            val rel = ajaxJson.optString("url")
            if (dom.isBlank() || rel.isBlank() || rel.startsWith("/") || rel.contains("://")) {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_failed))
            }
            val domOrigin = runCatching { URI(dom) }.getOrNull()
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_failed))
            val jump = "${domOrigin.scheme}://${domOrigin.host}/file/$rel"
            val (finalUrl, size) = probeAndVerify(jump, origin)
            DownloadLink(
                fid = file.fid,
                filename = resolveDownloadFilename(file.fname, ajaxJson.optString("inf")),
                downloadUrl = finalUrl,
                size = size
            )
        }

    // ---------- 个人盘下载 ----------

    /**
     * 个人盘文件下载：蓝奏云文档未提供个人盘直链接口，这里按官方能力组合实现 ——
     * 先用 task=22 生成该文件的分享链接，再走匿名分享的下载链路取直链。
     */
    suspend fun getPersonalDownloadLink(
        cookie: String,
        uid: String,
        vei: String,
        fileId: String,
        fileName: String
    ): DownloadLink = withContext(Dispatchers.IO) {
        val info = createFileShare(cookie, uid, vei, fileId)
        val page = resolveShare(info.shareUrl, info.passcode)
        val file = page.singleFile
            ?: ShareFile(fid = page.shareUrl, fname = fileName, fsize = 0L, isdir = false, pdirFid = "", fidToken = "")
        getShareDownloadLink(page, file, info.passcode)
    }

    // ---------- 内部 ----------

    private fun probeAndVerify(jump: String, shareOrigin: String): Pair<String, Long> {
        var url = jump
        // 下载节点要求注入 down_ip=1 Cookie（文档 §A4）
        setCookie(hostOf(jump), "down_ip", "1")
        var confirmedHosts = mutableSetOf<String>()
        val challenges = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        repeat(8) {
            val uri = runCatching { URI(url) }.getOrNull()
                ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_unavailable))
            val host = uri.host ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_unavailable))
            if (!visited.add(url)) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_loop))
            val response = headRequest(url, shareOrigin)
            when {
                response.code in 300..399 -> {
                    val loc = response.location ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_unavailable))
                    url = absolutize("${uri.scheme}://${uri.host}", loc)
                    response.close()
                }
                response.code == 200 || response.code == 206 -> {
                    val size = response.size
                    val contentType = response.contentType.orEmpty()
                    val isHtml = contentType.contains("text/html")
                    response.close()
                    if (isHtml) {
                        val body = httpGetText(url, shareOrigin)
                        // 下载节点可能先返回 acw_sc__v2 人机校验页：计算 Cookie 后重放
                        val challenge = lanzouChallengeCookie(body)
                        if (challenge != null) {
                            if (!challenges.add(host)) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_required))
                            setCookie(host, "acw_sc__v2", challenge)
                            // 带 Cookie 重放的是**同一个 URL**：要先把它从「已访问」里摘掉，
                            // 否则下一轮 visited.add 会误判成循环跳转（旧实现就是这么必死的）
                            visited.remove(url)
                            return@repeat
                        }
                        if (body.contains("验证并下载")) {
                            if (confirmedHosts.add(host)) {
                                val verified = submitVerify(url, body, shareOrigin)
                                if (verified != null) {
                                    url = verified
                                    return@repeat
                                }
                            }
                            throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_required))
                        }
                        throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_page_no_task))
                    }
                    // HEAD 未给大小或缺少 content-type：回退 GET Range
                    if (size <= 0) {
                        val fallback = rangeProbe(url, shareOrigin)
                        if (fallback.second > 0) return url to fallback.second
                    }
                    return url to size
                }
                response.code == 403 || response.code == 404 || response.code == 410 -> {
                    response.close()
                    throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_expired))
                }
                response.code == 429 -> {
                    response.close()
                    throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_too_frequent))
                }
                else -> {
                    response.close()
                    val fallback = rangeProbe(url, shareOrigin)
                    if (fallback.second > 0) return url to fallback.second
                    throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_unavailable))
                }
            }
        }
        throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_download_url_unavailable))
    }

    /** A6：提交「验证并下载」，返回新的直链 URL 或 null。 */
    private fun submitVerify(nodeUrl: String, html: String, shareOrigin: String): String? {
        val uri = runCatching { URI(nodeUrl) }.getOrNull() ?: return null
        // 新版确认页：data : { 'file':'<base64>','el':el,'sign':'<base64>' }
        val dataMatch = Regex("""data\s*:\s*\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("'file'") || it.contains("\"file\"") }
        val file = dataMatch?.let { Regex("""['"]?file['"]?\s*:\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1) }
            ?: Regex("""name=["']file["'][^>]*value=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: return null
        val sign = dataMatch?.let { Regex("""['"]?sign['"]?\s*:\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1) }
            ?: jsVar(html, "sign") ?: inputValue(html, "sign")
            ?: return null
        // 节点页面 2 秒后才显示按钮，需等同样时长再提交
        Thread.sleep(2000)
        val ajaxUrl = runCatching { uri.resolve("ajax.php").toString() }
            .getOrDefault("${uri.scheme}://${uri.host}/ajax.php")
        val json = runCatching {
            formPost(
                ajaxUrl,
                listOf("file" to file, "el" to "2", "sign" to sign),
                nodeUrl,
                "${uri.scheme}://${uri.host}",
                null
            )
        }.getOrNull() ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_service_unavailable))
        val zt = json.optInt("zt", 0)
        val url = json.optString("url")
        if (zt != 1 || url.isBlank()) {
            // zt!=1 时 url 字段承载错误文案（如「验证码错误」）
            throw IllegalStateException(url.ifBlank { AppStrings.get(R.string.e2_lanzou_verify_required) })
        }
        if (url == "?SignError") throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_expired))
        return url
    }

    private class HeadResult(
        val code: Int,
        val location: String?,
        val size: Long,
        val contentType: String?,
        private val closeAction: () -> Unit
    ) {
        fun close() = closeAction.invoke()
    }

    private fun headRequest(url: String, shareOrigin: String): HeadResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .header("Referer", "$shareOrigin/")
            .apply {
                val c = mergedCookie(hostOf(url), LanzouConstants.DOWN_IP_COOKIE)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .head()
            .build()
        val response = noRedirect.newCall(request).execute()
        val cr = response.header("Content-Range")
        val size = when {
            cr != null -> cr.substringAfterLast('/').toLongOrNull() ?: 0L
            response.code == 200 -> response.header("Content-Length")?.toLongOrNull() ?: 0L
            else -> 0L
        }
        return HeadResult(
            code = response.code,
            location = response.header("Location"),
            size = size,
            contentType = response.header("Content-Type"),
            closeAction = { response.close() }
        )
    }

    private fun rangeProbe(url: String, shareOrigin: String): Pair<String, Long> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .header("Referer", "$shareOrigin/")
            .apply {
                val c = mergedCookie(hostOf(url), LanzouConstants.DOWN_IP_COOKIE)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .header("Range", "bytes=0-8191")
            .get()
            .build()
        noRedirect.newCall(request).execute().use { resp ->
            val cr = resp.header("Content-Range")
            val size = if (cr != null) cr.substringAfterLast('/').toLongOrNull() ?: 0L else 0L
            resp.body?.close()
            return url to size
        }
    }

    private fun httpGetText(url: String, referer: String?): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .apply { if (referer != null) header("Referer", referer) }
            .apply {
                val c = mergedCookie(hostOf(url), LanzouConstants.DOWN_IP_COOKIE)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            return resp.body?.string().orEmpty()
        }
    }

    private fun fetchPageFollowingLanzou(url: String): String {
        var current = url
        val challenged = mutableSetOf<String>()
        repeat(8) {
            val host = hostOf(current)
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", LanzouConstants.WEB_UA)
                .header("Referer", current)
                .apply { val c = cookieHeader(host); if (c.isNotEmpty()) header("Cookie", c) }
                .get()
                .build()
            noRedirect.newCall(request).execute().use { resp ->
                val code = resp.code
                if (code in 300..399) {
                    val loc = resp.header("Location")
                        ?: throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_redirect_too_many))
                    val next = absolutize(current, loc)
                    val nextHost = runCatching { URI(next).host }.getOrNull()
                    if (nextHost == null || !LanzouConstants.isLanzouHost(nextHost)) {
                        throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_link_invalid))
                    }
                    current = next
                    return@use
                }
                val body = resp.body?.string().orEmpty()
                if (body.length > 2_000_000) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_page_too_large))
                // 分享页可能先返回 acw_sc__v2 人机校验页：计算 Cookie 后重放
                val challenge = lanzouChallengeCookie(body)
                if (challenge != null) {
                    if (!challenged.add(host)) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_required))
                    setCookie(host, "acw_sc__v2", challenge)
                    return@use
                }
                if (body.contains("文件已取消") || body.contains("不存在")) {
                    throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_cancelled))
                }
                if (body.contains("请求过于频繁") || body.contains("稍后再试")) {
                    throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent))
                }
                return body
            }
        }
        throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_redirect_too_many))
    }

    private fun fetchPage(url: String, referer: String?, cookie: String?): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .header("Referer", referer ?: url)
            .apply {
                val c = mergedCookie(hostOf(url), cookie)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_cancelled))
            return resp.body?.string().orEmpty()
        }
    }

    private fun validateAjax(json: JSONObject) {
        if (json.optInt("zt", 0) == 1) return
        val inf = json.optString("inf")
        when {
            inf.contains("密码") || inf.contains("提取码") -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_passcode_wrong))
            inf.contains("不存在") || inf.contains("取消") || inf.contains("过期") || inf.contains("删除") ->
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_share_cancelled))
            inf.contains("频繁") || inf.contains("次数") || inf.contains("稍后") ->
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent))
            else -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_failed))
        }
    }

    /** doupload.php 系列统一请求；allowEnd 时 zt==2 视为成功（列表结束）。 */
    private fun doupload(
        cookie: String,
        uid: String,
        vei: String,
        fields: List<Pair<String, String>>,
        allowEnd: Boolean = false
    ): JSONObject {
        val request = Request.Builder()
            .url("${LanzouConstants.DOUPLOAD_URL}?uid=$uid&vei=$vei")
            .header("Cookie", cookie)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .header("Referer", LanzouConstants.MYDISK_URL)
            .header("Origin", LanzouConstants.ORIGIN)
            .header("X-Requested-With", "XMLHttpRequest")
            .post(formBody(fields))
            .build()
        client.newCall(request).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_expired))
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_operation_failed))
            }
            val zt = json.optInt("zt", -1)
            when {
                zt == 1 -> return json
                zt == 2 && allowEnd -> return json
                zt == 4 -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent_short))
                zt == 9 -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_login_expired))
                else -> throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_operation_failed_zt, zt))
            }
        }
    }

    private fun formPost(
        url: String,
        fields: List<Pair<String, String>>,
        referer: String,
        origin: String,
        cookie: String?
    ): JSONObject = formPostRaw(url, fields, referer, origin, cookie).let { body ->
        runCatching { JSONObject(body) }.getOrElse {
            if (body.trimStart().startsWith("<")) {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_verify_page_retry))
            }
            throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_service_error))
        }
    }

    private fun formPostRaw(
        url: String,
        fields: List<Pair<String, String>>,
        referer: String,
        origin: String,
        cookie: String?
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", LanzouConstants.WEB_UA)
            .header("Referer", referer)
            .header("Origin", origin)
            .header("X-Requested-With", "XMLHttpRequest")
            .apply {
                val c = mergedCookie(hostOf(url), cookie)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .post(formBody(fields))
            .build()
        noRedirect.newCall(request).execute().use { resp ->
            if (resp.code == 429) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_too_frequent))
            val body = resp.body?.string().orEmpty()
            if (body.length > 4_000_000) throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_service_too_large))
            if (!resp.isSuccessful && body.isBlank()) {
                throw IllegalStateException(AppStrings.get(R.string.e2_lanzou_parse_service_error_http, resp.code))
            }
            return body
        }
    }

    private fun formBody(fields: List<Pair<String, String>>): FormBody {
        val builder = FormBody.Builder()
        fields.forEach { (k, v) -> builder.add(k, v) }
        return builder.build()
    }

    private fun buildShareInfo(raw: String, domain: String, pwd: String): ShareInfo {
        val base = when {
            domain.isBlank() -> "https://pan.lanzoui.com"
            domain.contains("://") -> domain
            else -> "https://$domain"
        }
        val url = if (raw.contains("://")) {
            raw
        } else {
            val origin = runCatching { URI(base) }.getOrNull()?.let { "${it.scheme}://${it.host}" } ?: base
            "$origin/${raw.trimStart('/')}"
        }
        return ShareInfo(
            shareUrl = url,
            passcode = pwd,
            pwdId = raw,
            title = "蓝奏云分享",
            expiredType = com.yunx.app.data.network.model.ShareExpire.UNKNOWN
        )
    }

    /**
     * 页面给的泛型占位名，不是真实文件名。
     *
     * ★ 新版蓝奏分享页的 `<title>` 经常只是「文件」两个字（issue #343 后续反馈：
     *   下载下来的文件就叫「文件」、没有后缀，手动补后缀才能打开）。这种标题必须
     *   当作「没取到名字」继续往下找，不能因为非空就直接当文件名用。
     * ★ 只做精确匹配：真实文件完全可以叫「文件.pdf」，那是带后缀的真名，不能误杀。
     */
    internal fun isGenericLanzouName(name: String): Boolean {
        val normalized = name.trim().trimEnd('-', '_', '|', '·', ' ').trim()
        return normalized in setOf("文件", "分享文件", "文件分享", "蓝奏云", "蓝奏分享", "file", "File")
    }

    /**
     * 下载文件名取舍：`fname` 是真名就用它，泛型名/空名才退到下载接口返回的 `inf`。
     *
     * ★ 旧写法 `fname.ifBlank { inf }` 只在 fname 为空时才看 inf；fname 是泛型标题
     *   「文件」时非空，inf 里的真实文件名永远轮不到，下载文件就没有后缀。
     * ★ 文件夹成员的 fname 来自列表接口的 `name_all` 真名（见 listShareFolder），
     *   这种情况下必须保留 fname，不能被 inf 覆盖，所以这里只在 fname 无效时才换。
     * ★ 两边都无效时保留原样兜底（宁可叫「文件」也不要空文件名）。
     */
    internal fun resolveDownloadFilename(fname: String, inf: String): String = when {
        fname.isNotBlank() && !isGenericLanzouName(fname) -> fname
        inf.isNotBlank() && !isGenericLanzouName(inf) -> inf
        else -> fname.ifBlank { inf }
    }

    internal fun extractTitle(html: String): String {
        Regex("""<title>([^<]*)</title>""").find(html)?.groupValues?.get(1)?.let { t ->
            val clean = t.replace(" - 蓝奏云", "").replace("蓝奏云", "").trim()
            if (clean.isNotBlank() && !clean.contains("密码") && !isGenericLanzouName(clean)) return clean
        }
        Regex("""class=["']n["']>([^<]+)<""").find(html)?.groupValues?.get(1)?.let { n ->
            val clean = n.trim()
            if (clean.isNotBlank() && !isGenericLanzouName(clean)) return clean
        }
        // var filename 同样可能先声明空占位再赋真值，走 jsVar 取最后一个非空赋值
        jsVar(html, "filename")?.let { name ->
            if (!isGenericLanzouName(name)) return name
        }
        return ""
    }

    /**
     * 读取 JS 字符串变量的**最后一个非空赋值**。
     *
     * ★ 不能取第一个匹配：新版蓝奏页面会先声明一个空占位再赋真值，例如
     *   `var isngis = ''; var isngis = 'A2UFO…';`（issue #343）。取第一个会拿到空串，
     *   导致 `dataObjects` 里的 `sign` 被当成空、最终报「缺少下载参数」。
     * ★ 变量名左侧加边界，避免把 `postsign = 'c'` 这类别的变量误当成 `sign`。
     */
    internal fun jsVar(html: String, name: String): String? =
        Regex("""(?:(?:var|let|const)\s+)?(?<![A-Za-z0-9_$])$name\s*=\s*['"]([^'"]*)['"]""")
            .findAll(html)
            .map { it.groupValues[1] }
            .lastOrNull { it.isNotEmpty() }

    /** 读取未加引号的 JS 变量值（如 `var kdns = 0`）。 */
    private fun jsVarRaw(html: String, name: String): String? =
        Regex("""(?:var|let|const)\s+$name\s*=\s*([^;,\n\r]+)""").find(html)?.groupValues?.get(1)
            ?.trim()?.trim('\'', '"')

    /** 页面若是 acw_sc__v2 校验页则返回应设置的 Cookie 值。 */
    private fun lanzouChallengeCookie(source: String): String? {
        val arg1 = Regex("""\barg1\s*=\s*'([0-9A-Fa-f]{40})'""").find(source)?.groupValues?.getOrNull(1)
            ?: return null
        return acwScV2(arg1)
    }

    /**
     * 下载接口 URL。
     * 优先级：脚本里 `url : '…/ajaxm.php?file=N'` 显式给出的（新版，可能是跨域 apifile）→
     * `domain1`/`domain2` → 页面里的绝对地址 → 最后才回退同源。
     *
     * ★ 同源回退是最后手段：按「有没有密码」猜端点（带密码 ajaxfile / 不带 ajaxm）实测会把页面打错接口，
     *   只有页面完全没线索时才用（能确定端点时不做猜测）。
     */
    private fun resolveAjaxUrl(html: String, origin: String, fileId: String, withPwd: Boolean): String {
        val fromScript = Regex(
            """['"]?url['"]?\s*:\s*['"]((?:\./)?[^'"]*ajax(?:m|file)\.php\?file=\d+[^'"]*)['"]"""
        ).find(html)?.groupValues?.get(1)
        val candidate = fromScript?.takeIf { it.isNotBlank() }?.let { absolutize(origin, it) }
            ?: jsVar(html, "domain1")?.takeIf { it.contains("/ajax") }
            ?: jsVar(html, "domain2")?.takeIf { it.contains("/ajax") }
            ?: Regex("""https?://[^'"\s]+/(?:ajaxm|ajaxfile)\.php\?file=\d+""").find(html)?.value
        if (!candidate.isNullOrBlank()) return candidate
        return if (withPwd) "$origin/ajaxfile.php?file=$fileId" else "$origin/ajaxm.php?file=$fileId"
    }

    /**
     * 解析页面里 `data : { … }` 形式的 JS 对象（新版蓝奏把下载参数放进 data 对象，不再只是 `var sign = '…'`）。
     * 返回每个对象的属性表，调用方按出现顺序取最后一个匹配项（页面里常有注释掉的诱饵对象）。
     */
    private fun dataObjects(html: String): List<Map<String, String>> =
        Regex("""\bdata\s*:\s*\{([^{}]*)\}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { jsProperties(it.groupValues[1], html) }
            .toList()

    /** 解析 JS 对象字面量的属性：值可以是带引号字符串、数字，或同一页面里的 var 变量名。 */
    private fun jsProperties(source: String, page: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        Regex(
            """(?:['"]([A-Za-z_][\w]*)['"]|([A-Za-z_][\w]*))\s*:\s*('(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|[A-Za-z_][\w]*|\d+)"""
        ).findAll(source).forEach { match ->
            val key = match.groupValues[1].ifBlank { match.groupValues[2] }
            val raw = match.groupValues[3]
            val value = when {
                raw.startsWith("'") || raw.startsWith("\"") -> raw.substring(1, raw.length - 1)
                raw.all { it.isDigit() } -> raw
                // 变量引用：到同一页面的 var 定义里找（`sign: sign` 这种赋值）
                else -> jsVar(page, raw) ?: return@forEach
            }
            result[key] = value
        }
        return result
    }

    private fun inputValue(html: String, name: String): String? =
        Regex("""<input[^>]*name=["']$name["'][^>]*value=["']([^"']*)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""<input[^>]*value=["']([^"']*)["'][^>]*name=["']$name["']""").find(html)?.groupValues?.get(1)

    /** 相对地址合并：补全 `//host`、`/path`、`?query`、`./`、`../`（旧实现只认绝对地址和 `/` 开头）。 */
    private fun absolutize(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        val uri = runCatching { URI(base) }.getOrNull() ?: return target
        val root = "${uri.scheme}://${uri.host}"
        return when {
            target.startsWith("//") -> "${uri.scheme}:$target"
            target.startsWith("/") -> root + target
            target.startsWith("?") -> root + uri.path.orEmpty() + target
            else -> runCatching { URI("$root/").resolve(target).toString() }.getOrDefault("$root/$target")
        }
    }

    private fun parseDisplaySize(text: String): Long {
        val t = text.trim()
        if (t.isEmpty()) return 0L
        val m = Regex("""([\d.]+)\s*([KMGT]?)""", RegexOption.IGNORE_CASE).find(t) ?: return 0L
        val value = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = m.groupValues[2].uppercase()
        val factor = when (unit) {
            "K" -> 1024L
            "M" -> 1024L * 1024
            "G" -> 1024L * 1024 * 1024
            "T" -> 1024L * 1024 * 1024 * 1024
            else -> 1L
        }
        return (value * factor).toLong()
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
}
