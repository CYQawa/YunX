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

package com.yunx.app.data.download

import android.util.Log
import com.yunx.app.R
import com.yunx.app.data.network.BaiduConstants
import com.yunx.app.data.network.BaiduDownloadCrypto
import com.yunx.app.data.network.BaiduEncryptKey
import com.yunx.app.data.network.BaiduP2pAddressPolicy
import com.yunx.app.data.network.BaiduP2pProto
import com.yunx.app.data.network.BaiduP2pSpec
import com.yunx.app.data.network.HttpClients
import com.yunx.app.util.AppStrings
import com.yunx.app.util.DiagnosticLog
import com.yunx.app.util.LogRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.math.min

private const val TAG = "YunX-BD-P2P"

/** 慢节点冷却时间：被低速看门狗踢掉后，这段时间内不再优先选它。 */
private const val SLOW_NODE_COOLDOWN_MS = 60_000L

/**
 * 百度 Seed + POP + TPDATA 下载器。
 *
 * 边界（不可放宽）：
 * - 只做客户端：不监听端口、不响应 `tpdata` 上传请求、不上报资源；
 * - Seed 前必须先通过 `/cms/config` 声明 `open_p2p_upload=0`，关闭失败不启用 P2P；
 * - `query_peer.resource_capability` 固定为 0，明确声明本机不做种；
 * - 只访问 locatedownload 已授权的 fgid，不实现分享转存/网盘权限之外的任何绕过。
 */
class BaiduP2pDownloader(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() },
    /** 低速判定窗口（毫秒）：窗口内平均速度低于阈值就断开当前节点换下一个 */
    private val slowNodeWindowMillis: Long = 6_000L,
    /** 低速阈值（字节/秒）：默认 128 KiB/s，低于它视为节点过慢 */
    private val slowNodeMinBytesPerSecond: Long = 128L * 1024L,
    /** 最小切换分片（字节）：小于该值的尾片不折腾，避免为几十 KB 反复换节点 */
    private val slowNodeMinRemainBytes: Long = 256L * 1024L
) {
    private val client get() = clientProvider()

    /** ip:port -> 冷却截止时间（毫秒）。多分片并发时共享，避免同一慢节点被反复选中。 */
    private val nodeCooldownUntil = ConcurrentHashMap<String, Long>()

    /**
     * 建立一次 P2P 会话：Seed query_peer -> query_pop -> 可用 POP 节点。
     *
     * 控制面是抓包确认的 HTTP 80/8827；Android 明文策略只为本项目的
     * `nj.t.bcsp2p.baidu.com` 单独开域，绝不打开全局 cleartext。
     */
    suspend fun prepare(
        spec: BaiduP2pSpec,
        cookie: String
    ): BaiduP2pSession = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) {
            throw IOException(AppStrings.get(R.string.ed_baidu_p2p_need_login))
        }
        val timestamp = System.currentTimeMillis() / 1000
        val sequence = ((System.nanoTime() ushr 1) and 0x7FFFFFFFL)
        val logId = BaiduDownloadCrypto.makeLogId(timestamp, sequence)
        val peerId = BaiduDownloadCrypto.md5(
            (spec.devuid.ifBlank { spec.uid } + "|yunx-p2p-peer").toByteArray(Charsets.UTF_8)
        ).copyOf(16)
        configureNoUpload(spec, cookie, peerId)
        val payload = BaiduP2pProto.queryPeer(
            peerId = peerId,
            fgid = spec.fgid,
            fileSize = spec.fileSize,
            uid = spec.uid,
            sequence = sequence,
            logId = logId
        )
        val packet = BaiduDownloadCrypto.buildSeedPacket(
            payload = payload,
            cmd = BaiduDownloadCrypto.SEED_CMD_REQUEST,
            timestamp = timestamp,
            sequence = sequence,
            logId = logId
        )
        val seedUrl = BaiduConstants.P2P_SEED_URL +
            "?uk=" + URLEncoder.encode(spec.uid, "UTF-8")
        val request = Request.Builder()
            .url(seedUrl)
            .header("User-Agent", BaiduConstants.UA_P2SP)
            .header("Content-Type", "application/octet-stream")
            .post(packet.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        val responseBody = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException(
                    AppStrings.get(R.string.ed_baidu_p2p_seed_failed, "HTTP ${response.code}")
                )
            }
            response.body?.bytes()
                ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
        }
        val plain = BaiduDownloadCrypto.unpackSeedPacket(responseBody)
            ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_seed_failed, "bad packet"))
        val response = BaiduP2pProto.parseQueryPeerResponse(plain)
            ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_seed_failed, "bad response"))
        if (response.result != 0) {
            throw IOException(
                AppStrings.get(R.string.ed_baidu_p2p_seed_failed, "result=${response.result}")
            )
        }
        if (response.fileSize > 0 && response.fileSize != spec.fileSize) {
            throw IOException(
                AppStrings.get(
                    R.string.ed_baidu_p2p_size_mismatch,
                    response.fileSize,
                    spec.fileSize
                )
            )
        }
        // ★ 信任边界：Seed 是明文 HTTP、节点列表没有完整性保护，中间人可以塞入内网地址。
        //   这里先把非公网 IPv4 全部丢弃，再做「没有节点」判定；requestPeer 里还有第二道校验。
        val declared = response.peers
        val peers = declared.filter { peer ->
            BaiduP2pAddressPolicy.isPublicIpv4(peer.ip).also { public ->
                if (!public) {
                    Log.w(TAG, "Seed 返回非公网节点，已丢弃：${peer.ip}:${peer.publicPort}")
                }
            }
        }
        if (peers.size != declared.size) {
            DiagnosticLog.warn(
                DiagnosticLog.NETWORK, "baidu_p2p_peer_filtered",
                "丢弃非公网节点 ${declared.size - peers.size}/${declared.size}"
            )
        }
        // 同一 endpoint 可能在 Seed 里出现多次，各自携带不同的 2 MiB 区间；
        // 这里不能按 IP:port 去重，否则会丢掉后续区间。
        if (peers.isEmpty()) {
            throw IOException(AppStrings.get(R.string.ed_baidu_p2p_no_peers))
        }
        Log.d(
            TAG,
            "P2P 会话就绪 peers=${response.peerCount} routes=${peers.size} " +
                "ranges=${peers.sumOf { it.ranges.size }} size=${spec.fileSize} " +
                "path=${LogRedactor.url(spec.path)}"
        )
        BaiduP2pSession(peers = peers, cookie = cookie)
    }

    /**
     * 先向百度声明 `open_p2p_upload=0`，再进入 Seed。
     *
     * 本机本来就不监听/不做种，但这个服务端开关决定百度是否把本机登记成
     * 可上传资源。若关闭失败就不继续 P2P（上层回退 CDN），保证“只下载不上传”
     * 不是仅靠客户端自觉。
     */
    private fun configureNoUpload(
        spec: BaiduP2pSpec,
        cookie: String,
        peerId: ByteArray
    ) {
        val uid = URLEncoder.encode(spec.uid, "UTF-8")
        val url = "https://pan.baidu.com/cms/config?method=query" +
            "&clienttype=${BaiduConstants.P2P_CLIENT_TYPE}" +
            "&version=${BaiduConstants.P2P_SDK_VERSION}" +
            "&uk=$uid&open_p2p_upload=0"
        val peerIdHex = BaiduDownloadCrypto.hex(peerId).uppercase()
        val form = "version=${BaiduConstants.P2P_SDK_VERSION}" +
            "&peerid=$peerIdHex" +
            "&uk=$uid" +
            "&fgid=${URLEncoder.encode(spec.fgid, "UTF-8")}" +
            "&cfg=p2sp_time_sharing"
        val request = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_P2SP)
            .header("Accept", "*/*")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(form.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException(
                    AppStrings.get(R.string.ed_baidu_p2p_upload_off_failed, "HTTP ${response.code}")
                )
            }
            val json = runCatching {
                JSONObject(response.body?.string() ?: "{}")
            }.getOrElse {
                throw IOException(
                    AppStrings.get(R.string.ed_baidu_p2p_upload_off_failed, "non-json")
                )
            }
            val errorCode = json.optInt("error_code", -1)
            if (errorCode != 0) {
                throw IOException(
                    AppStrings.get(R.string.ed_baidu_p2p_upload_off_failed, "error_code=$errorCode")
                )
            }
        }
    }

    /**
     * 连续下载 [start]..[endInclusive]（含端点）到 [partFile]。
     *
     * 每 1 MiB 才落一次盘，因此断点只可能落在完整分片边界；若进程在 write 中被杀，
     * 下次会把残缺尾块截掉，绝不会把半片密文当成有效进度。
     */
    suspend fun downloadRange(
        spec: BaiduP2pSpec,
        session: BaiduP2pSession,
        start: Long,
        endInclusive: Long,
        partFile: File,
        onBytes: suspend (Long) -> Unit
    ) {
        requireAlignedRange(start)
        appendRanges(partFile, start, endInclusive, onBytes) { position, length ->
            requestRange(spec, session, position, length)
        }
    }

    /**
     * CDN 续传：Seed/fgid/密钥失效后保留已下载的 part，用 locatedownload 下发的明文 CDN
     * 按**同一套 1 MiB 分片**补齐剩余区间。
     *
     * ★ 不能整任务改走通用 CDN 分片：那会重建 chunk 计划并清空 part，等于从头再下。
     *   这里只替换「取数通道」，落盘边界、断点语义与 P2P 完全一致。
     */
    suspend fun downloadCdnRange(
        spec: BaiduP2pSpec,
        cookie: String,
        start: Long,
        endInclusive: Long,
        partFile: File,
        onBytes: suspend (Long) -> Unit
    ) {
        requireAlignedRange(start)
        appendRanges(partFile, start, endInclusive, onBytes) { position, length ->
            requestCdnRange(spec, cookie, position, length)
        }
    }

    private fun requireAlignedRange(start: Long) {
        require(start % BaiduConstants.P2P_ENCRYPT_SLICE_SIZE == 0L) {
            "P2P 分片起点必须按 ${BaiduConstants.P2P_ENCRYPT_SLICE_SIZE} 字节对齐"
        }
    }

    /** 两种取数通道共用的落盘/断点逻辑。 */
    private suspend fun appendRanges(
        partFile: File,
        start: Long,
        endInclusive: Long,
        onBytes: suspend (Long) -> Unit,
        fetch: suspend (position: Long, length: Long) -> ByteArray
    ) {
        if (endInclusive < start) return
        val expected = endInclusive - start + 1
        var existing = partFile.length().coerceAtMost(expected)
        if (existing == expected) return
        // 上次可能死在 append 中途：只保留完整 1 MiB 块。
        val aligned = existing - existing % BaiduConstants.P2P_RANGE_SIZE
        if (aligned != existing) {
            java.io.RandomAccessFile(partFile, "rw").use { it.setLength(aligned) }
            existing = aligned
        }
        if (!partFile.exists()) partFile.createNewFile()
        FileOutputStream(partFile, true).use { output ->
            var position = start + existing
            while (position <= endInclusive) {
                if (!coroutineContext.isActive) throw CancellationException("P2P 下载被取消")
                val length = min(
                    BaiduConstants.P2P_RANGE_SIZE.toLong(),
                    endInclusive - position + 1
                )
                val plain = fetch(position, length)
                if (plain.size.toLong() != length) {
                    throw IOException(
                        AppStrings.get(R.string.ed_baidu_p2p_bytes_mismatch, length, plain.size)
                    )
                }
                output.write(plain)
                output.flush()
                onBytes(length)
                position += length
            }
        }
    }

    private suspend fun requestRange(
        spec: BaiduP2pSpec,
        session: BaiduP2pSession,
        offset: Long,
        length: Long
    ): ByteArray {
        // Seed 的 range_list 就是各节点的负责区间。节点只接受区间内请求，
        // 区间外会返回 404 invalid fgid；这不是 fgid 本身错误。
        val covering = session.peers
            .filter { it.covers(offset, length) }
            .distinctBy { "${it.ip}:${it.publicPort}" }
        val now = System.currentTimeMillis()
        val fresh = covering.filter {
            (nodeCooldownUntil["${it.ip}:${it.publicPort}"] ?: 0L) <= now
        }
        // 全部都在冷却时仍然要试（总比直接回退 CDN 好），否则优先未冷却节点。
        val candidates = (fresh.ifEmpty { covering }).take(5)
        if (candidates.isEmpty()) {
            Log.d(
                TAG,
                "P2P 无节点覆盖 offset=$offset length=$length，改用 CDN 补齐"
            )
            return requestCdnRange(spec, session.cookie, offset, length)
        }
        var lastError: Throwable? = null
        for (peer in candidates) {
            val key = "${peer.ip}:${peer.publicPort}"
            try {
                val data = requestPeer(spec, peer, offset, length)
                nodeCooldownUntil.remove(key)
                return data
            } catch (e: CancellationException) {
                throw e
            } catch (e: SlowNodeException) {
                // 标记冷却后继续试下一个候选节点；全部失败再走 CDN。
                nodeCooldownUntil[key] =
                    System.currentTimeMillis() + SLOW_NODE_COOLDOWN_MS
                lastError = e
                Log.w(
                    TAG,
                    "POP 节点低速冷却 node=$key offset=$offset " +
                        "err=${e.message ?: e.javaClass.simpleName}"
                )
            } catch (e: Throwable) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("P2P 下载被取消")
                }
                lastError = e
                Log.w(
                    TAG,
                    "POP 节点失败 node=${peer.ip}:${peer.publicPort} offset=$offset " +
                        "err=${e.message ?: e.javaClass.simpleName}"
                )
            }
        }
        Log.w(
            TAG,
            "P2P 覆盖节点均失败 offset=$offset length=$length，改用 CDN 补齐：" +
                "${lastError?.message ?: "未知错误"}"
        )
        return try {
            requestCdnRange(spec, session.cookie, offset, length)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException(
                AppStrings.get(
                    R.string.ed_baidu_p2p_node_and_cdn,
                    e.message ?: e.javaClass.simpleName
                ),
                e
            )
        }
    }

    private suspend fun requestPeer(
        spec: BaiduP2pSpec,
        peer: BaiduP2pProto.PeerNode,
        offset: Long,
        length: Long
    ): ByteArray {
        // Seed 列表来自明文通道，不能直接信任：只允许公网 IPv4 字面量，
        // 内网/回环/链路本地等地址一律拒绝（与 prepare 的过滤互为兜底）。
        if (!BaiduP2pAddressPolicy.isPublicIpv4(peer.ip)) {
            throw IOException(
                AppStrings.get(
                    R.string.ed_baidu_p2p_peer_private,
                    "${peer.ip}:${peer.publicPort}"
                )
            )
        }
        val body = BaiduP2pProto.tpdataRequest(
            fgid = spec.fgid,
            uid = spec.uid,
            offset = offset,
            length = length,
            devuid = spec.devuid,
            deviceId = spec.deviceId,
            sl = spec.sl,
            fsl = spec.fsl,
            locateDownloadLocalTime = spec.localTime,
            locateDownloadServerTime = spec.serverTime
        )
        val hostText = if (peer.ip.contains(':')) "[${peer.ip}]" else peer.ip
        val hostHeader = if (peer.publicPort == 80) hostText else "$hostText:${peer.publicPort}"
        val header = buildString {
            append("POST /pop/tpdata HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Accept: */*\r\n")
            append("Accept-Language: zh-CN\r\n")
            append("Connection: close\r\n")
            append("Range: bytes=").append(offset).append('-').append(offset + length - 1).append("\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("User-Agent: ").append(BaiduConstants.UA_P2SP).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n\r\n")
        }
        val response = rawPost(
            peer.ip,
            peer.publicPort,
            header.toByteArray(Charsets.US_ASCII),
            body,
            length
        )
        val headers = response.headers
        val range = HttpRangePolicy.parse(headers["content-range"])
            ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
        val requestedEnd = offset + length - 1
        if (range.start != offset || range.end != requestedEnd) {
            throw IOException(
                AppStrings.get(
                    R.string.ed_baidu_p2p_content_range,
                    offset,
                    requestedEnd,
                    range.start,
                    range.end
                )
            )
        }
        if (range.total != null && range.total != spec.fileSize) {
            throw IOException(
                AppStrings.get(R.string.ed_baidu_p2p_size_mismatch, range.total, spec.fileSize)
            )
        }
        // Keyversion 缺失表示该 POP 直接回明文；有值就必须命中 locatedownload 下发的 key。
        // 解密必须紧贴响应头处理，不能把 keyversion 存进共享字段（并发分片会串号）。
        val version = headers["keyversion"]?.toLongOrNull()
        val plain = if (version == null) {
            response.body
        } else {
            val key = spec.encryptKeys.firstOrNull { it.version == version }
                ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_key_missing, version))
            decryptWithKey(key, response.body, offset)
        }
        // POP 每个 1 MiB 分片都带 Content-Crc。官方内核按分片校验，校验失败应换节点重取，
        // 否则坏块会直接写盘，最终表现为文件损坏。
        //
        // ★ 抓包未能 100% 确认服务端是十进制还是十六进制：纯数字按十进制解析（保持旧行为），
        //   带 0x 前缀或含 a-f 的按十六进制解析，避免「解析失败 → 静默跳过校验」。
        val expectedCrc = headers["content-crc"]?.trim()?.let(::parseCrc)
        if (expectedCrc != null) {
            val plainCrc = crc32(plain)
            if (plainCrc != expectedCrc) {
                // 兼容一种实现差异：若服务端按密文计算 CRC，则密文匹配也放行；
                // 两者都不匹配才判定坏块，避免因 CRC 口径不同误杀正常节点。
                val encryptedCrc = if (version == null) plainCrc else crc32(response.body)
                if (encryptedCrc != expectedCrc) {
                    throw IOException(AppStrings.get(R.string.ed_baidu_p2p_crc_failed, offset))
                }
                Log.w(TAG, "POP Content-Crc 命中密文 offset=$offset，按兼容模式接受")
            }
        }
        return plain
    }

    /**
     * P2SP 节点只缓存文件的一部分；未被任何节点覆盖的区间由 locatedownload
     * 下发的明文 CDN 直链补齐。这样不会把 `invalid fgid` 当成整任务失败。
     */
    private fun requestCdnRange(
        spec: BaiduP2pSpec,
        cookie: String,
        offset: Long,
        length: Long
    ): ByteArray {
        val end = offset + length - 1
        var lastError: Throwable? = null
        for (url in spec.cdnUrls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Range", "bytes=$offset-$end")
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", BaiduConstants.UA_P2SP)
                    .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException(
                            AppStrings.get(R.string.ed_baidu_p2p_cdn_failed, response.code)
                        )
                    }
                    val range = HttpRangePolicy.parse(response.header("Content-Range"))
                        ?: throw IOException(
                            AppStrings.get(R.string.ed_baidu_p2p_response_incomplete)
                        )
                    if (range.start != offset || range.end != end) {
                        throw IOException(
                            AppStrings.get(
                                R.string.ed_baidu_p2p_content_range,
                                offset,
                                end,
                                range.start,
                                range.end
                            )
                        )
                    }
                    if (range.total != null && range.total != spec.fileSize) {
                        throw IOException(
                            AppStrings.get(
                                R.string.ed_baidu_p2p_size_mismatch,
                                range.total,
                                spec.fileSize
                            )
                        )
                    }
                    val body = response.body?.bytes()
                        ?: throw IOException(
                            AppStrings.get(R.string.ed_baidu_p2p_response_incomplete)
                        )
                    if (body.size.toLong() != length) {
                        throw IOException(
                            AppStrings.get(
                                R.string.ed_baidu_p2p_bytes_mismatch,
                                length,
                                body.size
                            )
                        )
                    }
                    // CDN 206 会带 Content-MD5（原始文件分片的 MD5，Base64）。
                    // 这是第二道分片校验，防止 POP 节点失败后 CDN 补齐的坏块混入。
                    val expectedMd5 = response.header("Content-MD5")
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                    if (expectedMd5 != null) {
                        val expected = BaiduDownloadCrypto.decodeBase64(expectedMd5)
                        if (expected != null &&
                            !expected.contentEquals(BaiduDownloadCrypto.md5(body))
                        ) {
                            throw IOException(
                                AppStrings.get(R.string.ed_baidu_p2p_cdn_md5, offset)
                            )
                        }
                    }
                    return body
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw IOException(
            AppStrings.get(
                R.string.ed_baidu_p2p_no_cdn_source,
                lastError?.message ?: lastError?.javaClass?.simpleName ?: "no-cdn"
            ),
            lastError
        )
    }

    private fun decryptWithKey(
        key: BaiduEncryptKey,
        encrypted: ByteArray,
        offset: Long
    ): ByteArray {
        if (!key.algorithmMode.equals("CTR", ignoreCase = true) ||
            !key.padding.equals("NoPadding", ignoreCase = true)
        ) {
            throw IOException(
                AppStrings.get(
                    R.string.ed_baidu_p2p_crypto_unsupported,
                    "${key.algorithmMode}/${key.padding}"
                )
            )
        }
        if (key.algorithmBit != 256 || key.key.length != 64 || key.algorithmIv.length != 64) {
            throw IOException(
                AppStrings.get(
                    R.string.ed_baidu_p2p_crypto_unsupported,
                    "bit=${key.algorithmBit} key=${key.key.length} iv=${key.algorithmIv.length}"
                )
            )
        }
        return BaiduDownloadCrypto.decryptP2pRange(
            encrypted = encrypted,
            keyHex = key.key,
            ivHex = key.algorithmIv,
            absoluteStart = offset,
            sliceSize = key.sliceSize.coerceAtLeast(16)
        )
    }

    /** 标准 IEEE CRC32，与 POP `Content-Crc` 一致。 */
    private fun crc32(bytes: ByteArray): Long {
        val crc = java.util.zip.CRC32()
        crc.update(bytes)
        return crc.value
    }

    /** `Content-Crc` 解析：纯数字按十进制，`0x` 前缀或含 a-f 按十六进制。 */
    private fun parseCrc(text: String): Long? {
        val clean = text.lowercase()
        return when {
            clean.startsWith("0x") -> clean.substring(2).toLongOrNull(16)
            clean.any { it in 'a'..'f' } -> clean.toLongOrNull(16)
            else -> clean.toLongOrNull()
        }
    }

    private suspend fun rawPost(
        host: String,
        port: Int,
        header: ByteArray,
        body: ByteArray,
        contentLength: Long
    ): RawResponse {
        val addresses = InetAddress.getAllByName(host)
        var lastError: Throwable? = null
        for (address in addresses) {
            val socket = Socket()
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                runCatching { socket.close() }
            }
            try {
                socket.connect(InetSocketAddress(address, port), 10_000)
                // 单次 read 的停顿上限与低速窗口对齐：完全不出数据的节点也不必等 20 秒。
                socket.soTimeout = maxOf(6_000L, slowNodeWindowMillis).toInt()
                socket.tcpNoDelay = true
                val output = BufferedOutputStream(socket.getOutputStream())
                output.write(header)
                output.write(body)
                output.flush()
                return readResponse(
                    BufferedInputStream(socket.getInputStream()),
                    guardBody = contentLength >= slowNodeMinRemainBytes
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: SlowNodeException) {
                // 同一 host 的其它地址也是同一节点，不重复等一个窗口。
                throw e
            } catch (e: Throwable) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("P2P 下载被取消")
                }
                lastError = e
            } finally {
                cancelHandle?.dispose()
                runCatching { socket.close() }
            }
        }
        throw IOException(
            AppStrings.get(R.string.ed_baidu_p2p_connect_failed, "$host:$port"),
            lastError
        )
    }

    private fun readResponse(input: InputStream, guardBody: Boolean): RawResponse {
        val headerBytes = readHeader(input)
        val headerText = String(headerBytes, Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        if (lines.isEmpty()) {
            throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
        }
        val statusParts = lines.first().split(' ')
        val status = statusParts.getOrNull(1)?.toIntOrNull()
            ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
        val headers = linkedMapOf<String, String>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] =
                line.substring(colon + 1).trim()
        }
        if (status !in 200..299) {
            val detail = runCatching {
                readBody(input, headers).toString(Charsets.UTF_8).trim()
            }.getOrNull().orEmpty().take(120)
            throw IOException(
                AppStrings.get(R.string.ed_baidu_p2p_pop_http, status) +
                    detail.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            )
        }
        // 只对响应体做低速看门狗，响应头阶段不计入，避免把建连/TLS/首包延迟误判为节点慢。
        // 小尾片不启用，避免为几十 KB 反复换节点。
        val guarded = if (guardBody) {
            SlowNodeGuardInputStream(
                delegate = input,
                minBytesPerSecond = slowNodeMinBytesPerSecond,
                windowMillis = slowNodeWindowMillis
            )
        } else {
            input
        }
        return RawResponse(headers, readBody(guarded, headers))
    }

    /** 低速节点专用异常：让 [rawPost] 立即换节点，而不是在同一 host 的多个地址上重复等待。 */
    private class SlowNodeException(message: String) : IOException(message)

    /**
     * 响应体低速看门狗。
     *
     * POP 节点有时能建连但持续以几 KB/s 吐数据；如果只靠 20s socket 超时，会把整段拖死。
     * 这里按“窗口内平均速度”判定：窗口结束前不杀（避开 TCP 爬坡），窗口后低于阈值立即抛错，
     * 由 [requestRange] 换下一个节点，全部失败再走 CDN 补齐。
     */
    private class SlowNodeGuardInputStream(
        private val delegate: InputStream,
        private val minBytesPerSecond: Long,
        private val windowMillis: Long
    ) : InputStream() {
        private val startedAt = System.nanoTime()
        private var total = 0L

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) {
                total++
                checkSpeed()
            }
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = delegate.read(b, off, len)
            if (count > 0) {
                total += count
                checkSpeed()
            }
            return count
        }

        private fun checkSpeed() {
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            if (elapsedMs < windowMillis) return
            val bps = if (elapsedMs <= 0L) Long.MAX_VALUE else total * 1000L / elapsedMs
            if (bps < minBytesPerSecond) {
                throw SlowNodeException(
                    "slow peer ${bps / 1024} KiB/s < ${minBytesPerSecond / 1024} KiB/s " +
                        "(read=$total t=${elapsedMs}ms)"
                )
            }
        }

        override fun available(): Int = delegate.available()

        override fun close() = delegate.close()
    }

    private fun readBody(
        input: InputStream,
        headers: Map<String, String>
    ): ByteArray {
        return when {
            headers["transfer-encoding"].orEmpty().contains("chunked", ignoreCase = true) ->
                readChunked(input)
            headers["content-length"]?.toLongOrNull() != null -> {
                val length = headers["content-length"]!!.toLong()
                if (length < 0 || length > Int.MAX_VALUE) {
                    throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
                }
                readExactly(input, length.toInt())
            }
            else -> readLimited(input, 4 * 1024 * 1024)
        }
    }

    private fun readHeader(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(1024)
        var matched = 0
        val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 64 * 1024) {
            val value = input.read()
            if (value < 0) throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            out.write(value)
            matched = if (value.toByte() == terminator[matched]) matched + 1 else if (value.toByte() == terminator[0]) 1 else 0
            if (matched == terminator.size) {
                return out.toByteArray().copyOfRange(0, out.size() - terminator.size)
            }
        }
        throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readAsciiLine(input)
            val size = line.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            if (size == 0) {
                // 读取 trailer，直到空行
                while (readAsciiLine(input).isNotEmpty()) Unit
                break
            }
            if (size < 0 || out.size() + size > 4 * 1024 * 1024) {
                throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            }
            out.write(readExactly(input, size))
            if (input.read() != '\r'.code || input.read() != '\n'.code) {
                throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            }
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 4096) {
            val value = input.read()
            if (value < 0) throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            if (value == '\n'.code) {
                val bytes = out.toByteArray()
                val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, length, Charsets.US_ASCII)
            }
            out.write(value)
        }
        throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(out, offset, length - offset)
            if (read <= 0) throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            offset += read
        }
        return out
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            if (out.size() + read > limit) {
                throw IOException(AppStrings.get(R.string.ed_baidu_p2p_response_incomplete))
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private data class RawResponse(val headers: Map<String, String>, val body: ByteArray)
}

/** 一次 P2P 会话的 Seed 节点及其负责区间；由 [BaiduP2pDownloader.prepare] 创建。 */
class BaiduP2pSession internal constructor(
    internal val peers: List<BaiduP2pProto.PeerNode>,
    internal val cookie: String
)
