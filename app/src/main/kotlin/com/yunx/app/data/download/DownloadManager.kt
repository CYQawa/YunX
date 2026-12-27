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

import android.content.Context
import android.util.Log
import com.yunx.app.R
import com.yunx.app.util.AppStrings
import com.yunx.app.util.DiagnosticLog
import com.yunx.app.util.DownloadFileNames
import com.yunx.app.util.LogRedactor
import com.yunx.app.data.db.DownloadTaskDao
import com.yunx.app.data.db.DownloadTaskEntity
import com.yunx.app.data.db.DownloadTaskSummary
import com.yunx.app.data.gopeed.GopeedEngine
import com.yunx.app.data.prefs.SettingsRepository
import com.yunx.app.data.security.CredentialCipher
import com.yunx.app.data.security.PlaintextCredentialCipher
import com.yunx.app.data.network.HttpClients
import com.yunx.app.data.network.BaiduConstants
import com.yunx.app.data.network.BaiduP2pSpec
import okhttp3.Request
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.min

/** 实时下载统计（用于 UI 展示速度/剩余时间/线程数） */
data class DownloadStats(
    val speed: Long = 0L,        // 字节/秒
    val remainMillis: Long = -1L, // 剩余时间（毫秒），未知为 -1
    val chunkCount: Int = 1,      // 分片（线程）数
    /**
     * 分片合并进度（0~100）：-1 表示不在合并阶段。
     * 合并只活在内存里、不写 DB —— 进程被杀时合并本来就会中断，无需在库里留状态。
     */
    val mergePercent: Int = -1
)

/**
 * 单个「在飞分片」的调试快照（下载调试页用）。
 * 一路在飞分片就对应一个正在干活的 worker，所以这张表就是「每个线程此刻在干什么」。
 * [key] 形如 `m<片号>`（主池）/ `seg@<起点>`（弹性区）/ `retry@<起点>`（失败重试）。
 */
data class ChunkDebug(
    val key: String,
    val start: Long,
    val size: Long,
    /** 负责这一片的 worker 序号（0 起）：`worker #k`，方便看「哪个线程在干什么」 */
    val worker: Int,
    val received: Long,
    /** 看门狗上一次采样算出的瞬时速度（字节/秒） */
    val bps: Long,
    val elapsedMs: Long,
    /** 距上一次「收到字节」过去了多久（毫秒）：0 附近=正在推进，持续增大=连接被挂住 */
    val idleMs: Long,
    /** 已被「慢连接抢占」换连接的次数 */
    val preemptCount: Int,
    /** 是否已置位抢占标志（下一次检查点会断开换连接） */
    val preempting: Boolean
)

/** 下载引擎的全局资源快照（下载调试页的「全局资源」面板用） */
data class DownloadResourceDebug(
    /** 全进程在飞分片配额（MAX_INFLIGHT_CHUNKS） */
    val inflightCap: Int,
    /** 当前已占用的在飞槽位 */
    val inflightUsed: Int,
    /** 正在跑的任务协程数 */
    val activeTasks: Int,
    val heapUsed: Long,
    val heapMax: Long,
    /** 分片 IO 线程池当前线程数 */
    val poolSize: Int,
    /** 分片 IO 线程池正在执行任务的线程数 */
    val poolActive: Int,
    /** 分片 IO 线程池等待队列长度（>0 说明有 worker 在排队等线程，常因并发开得比线程池大） */
    val poolQueue: Int
)

private const val TAG = "YunX-DL"

/** 单文件 Range 分片的安全并发上限。迅雷等 CDN 对单文件并发 Range 有阈值，
 *  超过约 8 个并发会把多余请求降级为 200 整文件（忽略 Range），
 *  进而触发整任务回退单流、速度暴跌。压在安全上限内，所有分片都能稳定拿到 206。 */
private const val RANGE_WORKERS_CAP = 8

/** 错峰建连上限（序号）：第 i 个分片首次请求前延迟 (min(i, STAGGER_CAP) * STAGGER_MS) */
private const val STAGGER_CAP = 8
private const val STAGGER_MS = 25L

/** 慢连接抢占的采样间隔：看门狗每隔这么久刷新一次每路瞬时速度，再据此判定是否换连接 */
private const val PREEMPT_TICK_MS = 5_000L

// ---------- ★ 慢连接抢占（治「收尾塌到 KB 级」，勿删）----------
// 网盘 CDN 是**按连接**限速的，且个别连接会落在慢节点上：真机日志（70.6MB 文件）实测多数连接
// 40~80KB/s，少数只有 3~7KB/s。慢分片如果正好是收尾时唯一在跑的那几路，总速就塌到 KB 级
// （日志实测：64 路里 61 路空转 37 秒，只为等最后 500KB）。抢占 = 断开这条慢连接、换一条新连接续传。
/** 判定「慢连接」的绝对下限：低于 12KB/s 才算慢（实测正常连接 40~80KB/s） */
private const val PREEMPT_MIN_BPS = 12 * 1024L
/** 分片至少跑这么久才允许被抢占（避开建连与 TCP 爬坡期，否则会误杀刚起步的正常分片） */
private const val PREEMPT_MIN_AGE_MS = 15_000L
/** 同一分片两次抢占之间的冷却期（换完连接要给新连接爬坡时间，避免反复重连） */
private const val PREEMPT_COOLDOWN_MS = 10_000L
/** 剩余不足这个数就不再折腾（换连接本身也有握手成本） */
private const val PREEMPT_MIN_REMAIN = 128 * 1024L
/** 单个分片最多被抢占几次：全局都慢时（如整站限速）避免无意义的重连风暴 */
private const val PREEMPT_MAX = 3
/** 每轮看门狗最多抢占几路，避免同一时刻大批连接同时重建 */
private const val PREEMPT_PER_TICK = 2
/** 收尾判定：在飞分片不超过这个数就认为「其余连接已无事可做」，放宽抢占门槛（真机日志：收尾只剩 1~3 路在磨） */
private const val PREEMPT_ENDGAME_INFLIGHT = 3
/** 收尾时的最小存活时间：比常规门槛短得多，但也要避开刚建连的爬坡期 */
private const val PREEMPT_ENDGAME_MIN_AGE_MS = 3_000L

/** RANGE_IGNORED 容忍次数：CDN 偶发 200（限流中间态）前 N 次不触发整任务回退，继续领新片；超过才回退单流 */
private const val RANGE_IGNORED_TOLERANCE = 3

/** DASH 分轨断流续传最大重试次数：B 站 CDN 偶发 unexpected end of stream，带 Range 从断点续写，超过才抛错交给整任务重跑兜底 */
private const val MAX_STREAM_RETRIES = 3

/** 暂停/删除时等待任务协程退出的上限（毫秒）：阻塞式 IO 不响应取消，不能无限等，否则按钮「点不动」 */
private const val JOB_EXIT_WAIT_MS = 10_000L

/**
 * 下载列表兜底条数：轻量投影仍然超出 CursorWindow 时只展示最近这么多条。
 * 200 条 × 单行约 1KB 远低于 2MB 窗口上限，保证极端情况下列表还能渲染而不是崩溃。
 */
private const val TASK_LIST_FALLBACK_LIMIT = 200

/**
 * 下载引擎分流策略（纯函数，便于单测）：
 * - 需要本地后处理、GitHub 镜像回退、P2P 快照只能走内置下载器；
 * - 百度选择 P2P 模式时全局固定走内置下载器，即使本次取链失败回退到 CDN；
 *   这样 P2P/CDN 混合调度、断点分片和“只下载不上传”逻辑始终由同一实现负责。
 */
internal fun shouldUseEngineForTask(
    platform: String,
    needMerge: Boolean,
    engine: String,
    engineInstalled: Boolean,
    baiduDownloadMode: String
): Boolean =
    !needMerge &&
        platform != DownloadPlatform.GITHUB &&
        !(platform == DownloadPlatform.BAIDU &&
            baiduDownloadMode == SettingsRepository.BAIDU_DOWNLOAD_MODE_P2P) &&
        engine == SettingsRepository.ENGINE_GOPEED &&
        engineInstalled

/** 重试区间（主池 part_i 或弹性区间 seg_{start}_{end}） */
private data class RetryRange(val start: Long, val end: Long, val file: File)

/**
 * 弹性区动态分片分配器（IDM 式）。
 * 核心矛盾：块太大会让尾部只剩少数几个大块 → 空闲线程空转（"最后一点特别慢"）；
 * 块太小会产生海量 Range 请求 → 拖慢快连接。故不再用固定块，改为**实时速度自适应 + 尾部收缩**：
 * - 按字节顺序发块（物理相邻），保持连接复用（不搞"中点劈分"，避免中后段掉速）；
 * - 起步块 = 主池 chunkSize（快连接不会一上来被切成碎片）；
 * - 稳定后块 ≈ 单 worker 下载 TARGET_SECONDS 秒的量：快则大块（省 Range 开销），慢则小块（充分并行摊平拖尾）；
 * - 尾部收缩：剩余字节 <= workers*块 时，把块压到 remaining/workers，让全部连接并行冲完最后一段，
 *   彻底消除"其他分片下完、只剩最后一个线程慢慢爬"的拖尾塌缩。
 */
private class ElasticAllocator(
    private val total: Long,
    private val elasticStart: Long,
    private val workers: Int,
    private val chunkSize: Long
) {
    private val lock = Any()
    private var nextStart = elasticStart

    /** 最近实测总速度（字节/秒），由外部实时注入；<=0 表示尚未探测到 */
    @Volatile
    var recentSpeedBps: Long = 0L

    /** 领取下一个弹性块（按字节顺序；块大小随速度与剩余量动态收缩） */
    fun take(): LongRange? = synchronized(lock) {
        if (nextStart >= total) return null
        val remaining = total - nextStart
        val base = baseBlockSize()
        // ★ 尾部收缩：剩余不足 workers 个整块时，均分到约 workers 份，让全部连接忙到最后；
        //   下限 MIN_TAIL_BLOCK（不碎成海量请求），上限 base（块不会越滚越大）。
        val w = workers.coerceAtLeast(1)
        val block = if (remaining <= w * base) {
            (remaining / w).coerceIn(MIN_TAIL_BLOCK, base)
        } else {
            base
        }
        val s = nextStart
        val e = minOf(s + block - 1, total - 1)
        nextStart = e + 1
        s..e
    }

    /** 速度自适应块大小：块 ≈ 单 worker 下载 TARGET_SECONDS 秒的量，夹在 [MIN, MAX]；未探测到速度时沿用主池 chunkSize */
    private fun baseBlockSize(): Long {
        val w = workers.coerceAtLeast(1)
        val perWorker = (recentSpeedBps / w).coerceAtLeast(0L)
        if (perWorker <= 0L) return chunkSize.coerceIn(MIN_ELASTIC_BLOCK, MAX_ELASTIC_BLOCK)
        return (perWorker * TARGET_SECONDS).coerceIn(MIN_ELASTIC_BLOCK, MAX_ELASTIC_BLOCK)
    }

    /** 断点续传：跳过已下载前缀（nextStart 只前进） */
    fun skipTo(start: Long) = synchronized(lock) {
        if (start > nextStart) nextStart = start
    }

    companion object {
        /** 常态块下限：慢连接稳定态每块至少 256KB（避免过多请求）；快连接起步也不低于此 */
        const val MIN_ELASTIC_BLOCK = 256 * 1024L
        /** 常态块上限：快连接单块封顶 4MB（过大块会降低动态性/连接复用友好度） */
        const val MAX_ELASTIC_BLOCK = 4 * 1024 * 1024L
        /** 尾部收缩下限：最后一段可细到 64KB，尽量榨干全部连接；再小则 Range 开销不划算 */
        const val MIN_TAIL_BLOCK = 64 * 1024L
        /** 自适应支点：每块 ≈ 单 worker 下载此秒数（快则大块、慢则小块） */
        const val TARGET_SECONDS = 5L
    }
}

/**
 * 一个在飞分片的采样状态（慢连接抢占的判定依据，**永久结构，勿删**）。
 *
 * 累加已收字节（每个读块一次 `AtomicLong.addAndGet`，开销可忽略）、记住起点/块大小，供看门狗协程
 * 每 PREEMPT_TICK_MS 刷新一次瞬时速度（[lastBps]）；[preempt] / [preemptCount] / [lastPreemptAtMs]
 * 决定该路是否换连接续传——删掉它们收尾长尾就会回来（见 PREEMPT_MIN_BPS 注释）。
 */
private class InflightChunk(val start: Long, val size: Long, val worker: Int) {
    val bytes = AtomicLong(0L)
    val startedAtMs = System.currentTimeMillis()

    /** 上一次快照时的字节数与时刻（只由看门狗协程读写） */
    var lastBytes = 0L
    var lastAtMs = startedAtMs

    /** 本次快照算出的瞬时速度（只由看门狗协程读写） */
    var lastBps = 0L

    /**
     * 最近一次「收到字节」的时刻（只由看门狗协程读写）。
     * ★ 它是判断连接是否真的卡住的**直接**证据（见 [idleMs]）：瞬时速度低只说明慢，
     *   而「多久一个字节都没收到」才是连接被 CDN 挂住的判据（2026-10-23 用户实测需要）。
     */
    var lastProgressAtMs = startedAtMs

    /** 距上次收到字节过去了多久（毫秒）—— 0 附近表示在正常推进 */
    val idleMs: Long get() = System.currentTimeMillis() - lastProgressAtMs

    /** ★ 慢连接抢占标志：置位后 ChunkDownloader 断开当前连接、换新连接从已收字节续传（不丢数据） */
    val preempt = AtomicBoolean(false)

    /** 本分片已被抢占次数（上限 PREEMPT_MAX） */
    var preemptCount = 0

    /** 上次被抢占的时刻（冷却期用） */
    var lastPreemptAtMs = 0L

    val elapsedMs: Long get() = System.currentTimeMillis() - startedAtMs
}

/**
 * 下载任务管理器：
 * - 任务持久化（Room），状态流转 PENDING → DOWNLOADING → COMPLETED / PAUSED / FAILED；
 * - 分片多线程下载（每片一个协程，信号量限并发）；
 * - 断点续传：part 文件保留，暂停/重启后从已有大小继续；
 * - 完成后合并分片并保存到公共 Download 目录。
 */
class DownloadManager(
    private val context: Context,
    private val dao: DownloadTaskDao,
    private val downloader: ChunkDownloader,
    /** 下载线程数提供者（按平台，可在设置中修改，动态生效），默认 32 */
    private val threadProvider: (String) -> Int = { 32 },
    /** 自定义下载保存目录提供者（SAF tree Uri，可空）；null 时保存到系统默认 Download */
    private val saveDirProvider: () -> String? = { null },
    /** 最大同时下载任务数提供者（默认 3）：限制后台并发任务，避免占满带宽/耗尽路由器连接 */
    private val concurrencyProvider: () -> Int = { 3 },
    /** 全局下载速度限制提供者（字节/秒；0 = 不限速） */
    private val speedLimitProvider: () -> Long = { 0L },
    /** 下载失败后自动重试次数提供者（默认 3，上限 10） */
    private val retryCountProvider: () -> Int = { 3 },
    /** 锁屏后保持下载开关（开启时获取 WakeLock 维持 Wi-Fi/CPU） */
    private val keepWhenLockedProvider: () -> Boolean = { true },
    /** 通知栏显示下载速度开关（false 时仅显示通知，隐藏速度） */
    private val showSpeedProvider: () -> Boolean = { true }
) {
    /**
     * ★ 必须与其他调用方共用同一个 cipher 实例（见 [PlaintextCredentialCipher.shared]）：
     *   保证「读到旧密文 → 一次性迁移成明文」的判断口径一致。
     */
    private val credentialCipher: CredentialCipher = PlaintextCredentialCipher.shared
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 下载引擎开关等设置（DownloadManager 是应用级单例，读一次足够） */
    private val settings by lazy { SettingsRepository(context) }

    /** 引擎任务 ID 的内存索引：DB 的 `engineTaskId` 是持久化真源，这里只给 pause/start/remove 做同步判断 */
    private val taskEngineIds = ConcurrentHashMap<Long, String>()

    /**
     * 已经计入「前台服务保活」的引擎任务。
     *
     * 引擎任务不走 [onTaskStarted]/[onTaskFinished] 的下载协程路径，保活要自己配对：**加入时**才
     * 拉起前台服务 + WakeLock，**移除时**才允许释放。用集合的 add/remove 返回值去重，
     * 保证无论从哪条路径终结（完成 / 失败 / 用户暂停 / 用户删除 / 引擎侧自己变 pause）都只扣一次。
     */
    private val engineKeepAliveIds = ConcurrentHashMap.newKeySet<Long>()

    /** 引擎任务进度同步协程（同一时刻只跑一个；没有可同步任务时自己退出） */
    private var engineSyncJob: Job? = null

    /** 引擎任务同步间隔（毫秒）：引擎调用是本进程内分发，不存在网络开销，可以问得勤一点 */
    private val engineSyncIntervalMs = 700L

    init {
        // 应用重启后历史引擎任务也要继续同步（引擎重启后它们一般是 pause，会被回写成本地「已暂停」）
        startEngineSync()
    }

    /** 当前实际下载中的任务数（用于最大同时下载任务数限制） */
    private val activeDownloads = java.util.concurrent.atomic.AtomicInteger(0)

    /** 全局限速器（令牌桶）：所有任务合计不超过 speedLimitProvider 的字节/秒 */
    private val speedLimiter = SpeedLimiter()

    /**
     * ★ 全进程在飞分片信号量（跨任务共享）。
     *   这里钉的是「同时在飞的下载请求数」，而不是设置里的线程数：分片 IO 都是**同步阻塞**的
     *   `call.execute()`，设置写 512 也只是「允许 512 路同时下」，真正的闸门是这道信号量
     *   （容量 [MAX_INFLIGHT_CHUNKS]，按最大堆预算推导、封顶 512）。
     *   OOM（见 log/oom）的历史机制在 OkHttp 侧：HTTP/2 客户端对外声明 **每流 16MB** 窗口
     *   （`OKHTTP_CLIENT_WINDOW_SIZE`），消费端一慢（写盘慢、限速挂起、落盘节流），读线程仍会把数据
     *   填进该流 readBuffer 直到 16MB 用完 —— 几十路叠加就能撑满 256MB 堆，两份 OOM 报告的栈正好
     *   落在 `Http2Stream$FramingSource.receive` / okio `SegmentPool` 上。现已从源头拆掉：
     *   ① 下载客户端固定 HTTP/1.1（无应用层流窗口，读多少由 TCP 背压决定，见 HttpClients.buildDownload）；
     *   ② 每路读缓冲 64KB（原本 256KB，[ChunkDownloader.BUFFER_SIZE]）；
     *   ③ 在飞路数由本信号量钉住：512 路 × 64KB = 32MB，占 256MB 堆的 1/8（FD 实测软限 32768，1100 个连接+句柄远未用满）；
     *   ④ 分片 IO 走专用线程池 `chunkIoDispatcher`（不再受 `Dispatchers.IO` 的 `max(64, 核数)` 限制）。
     *   ★ 绝不手动 release；也不要改回「每任务一个信号量」。
     */
    private val inflightLimiter = Semaphore(MAX_INFLIGHT_CHUNKS)

    /**
     * 保存前存储权限检查（Android 9- 写公共 Download 需 WRITE_EXTERNAL_STORAGE 运行时授权）。
     * UI 层注入：无权限时动态申请并等待授权结果；已授权/Android 10+ 直接返回 true。
     * 授权后会自动继续保存（同一协程 await 授权结果再往下走）。
     */
    var storagePermissionProvider: suspend () -> Boolean = { true }

    /**
     * 运行中的任务 Job：value 为 CompletableDeferred，注册/移除全程由 jobsLock 保护，
     * 保证 start/pause/remove 之间无 TOCTOU 竞态（防止"暂停/删除瞬间任务继续跑"）。
     */
    private val activeJobs = ConcurrentHashMap<Long, CompletableDeferred<Job>>()
    private val jobsLock = Any()

    /** 前台服务计数：有任务在下载时保持前台（避免切后台限速/进程被杀） */
    private val activeTaskCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 前台通知进度节流（毫秒）：2 秒更新一次，避免频繁刷新系统通知 */
    private val notifyThrottleMs = 2000L
    private val lastNotifyTs = AtomicLong(0)

    /** 合并阶段进度上报节流（毫秒）：分片合并回调很密，百分比不变时最多这么久报一次 */
    private val mergeReportIntervalMs = 300L

    /** 更新前台通知进度（2 秒节流；total<=0 时不确定进度，只更新标题；可显示下载速度） */
    private fun notifyProgress(id: Long, fileName: String, new: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastNotifyTs.get() >= notifyThrottleMs) {
            lastNotifyTs.set(now)
            // ★ 内存观测（复用同一条 2 秒节流，无额外开销）：已用堆超 3/4 时打一行，
            //   让「日志导出」带上 OOM 前的堆时间线，事后不依赖 HPROF 也能看出趋势
            val rt = Runtime.getRuntime()
            val used = rt.totalMemory() - rt.freeMemory()
            if (used * 4 > rt.maxMemory() * 3) {
                Log.w(TAG, "内存高压 used=${used / 1024 / 1024}MB max=${rt.maxMemory() / 1024 / 1024}MB " +
                    "tasks=${_stats.value.size} inflightCap=$MAX_INFLIGHT_CHUNKS " +
                    "inflightUsed=${MAX_INFLIGHT_CHUNKS - inflightLimiter.availablePermits}")
            }
            val percent = if (total > 0) ((new * 100 / total).toInt().coerceIn(0, 100)) else -1
            val speed = _stats.value[id]?.speed ?: 0L
            val speedText = if (speed > 0) formatSpeed(speed) else ""
            DownloadService.update(context, fileName, percent, speedText, showSpeedProvider())
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0) return ""
        val units = arrayOf("B/s", "KB/s", "MB/s", "GB/s")
        var value = bytesPerSec.toDouble()
        var i = 0
        while (value >= 1024 && i < units.size - 1) {
            value /= 1024
            i++
        }
        return String.format("%.1f %s", value, units[i])
    }

    /**
     * 刷新每路在飞分片的瞬时速度（抢占判定的依据，不产生日志）。
     *
     * 每个采样周期调一次：`lastBps = 本周期新增字节 / 本周期耗时`，随后由 [preemptSlowChunks]
     * 挑出「远低于同伴」的那几路换连接续传。真实速度必须来自窗口差值（累计均速看不出刚变慢的连接）。
     */
    private fun sampleInflightChunks(diag: Map<String, InflightChunk>) {
        val now = System.currentTimeMillis()
        for (d in diag.values) {
            val bytes = d.bytes.get()
            val delta = bytes - d.lastBytes
            d.lastBps = delta.coerceAtLeast(0L) * 1000 / (now - d.lastAtMs).coerceAtLeast(1L)
            // 本周期有增长才刷新「最近收到字节」时刻：idleMs 由此得出，日志/调试页据此说「多少秒没有数据」
            if (delta > 0) d.lastProgressAtMs = now
            d.lastBytes = bytes
            d.lastAtMs = now
        }
    }

    /**
     * ★ 慢连接抢占（永久逻辑）：把「跑得远低于同伴」的在飞分片换到新连接上续传。
     *
     * 判定阈值 = max(绝对下限 PREEMPT_MIN_BPS, 本任务平均单连接速度 / 2)：
     * 用相对值是为了适配不同 CDN 的限速档次（夸克单连接几十 KB/s、迅雷更低），绝对下限兜住
     * 「收尾只剩一两路、平均值被自己拉低」的退化情况。命中后只把 [InflightChunk.preempt] 置位，
     * 由 ChunkDownloader 断开连接并从已收字节续传——不丢数据、不退避、不改变对外结果。
     *
     * 每轮最多抢 PREEMPT_PER_TICK 路、单路最多 PREEMPT_MAX 次，避免全局慢时变成重连风暴。
     * 收尾（在飞 ≤ PREEMPT_ENDGAME_INFLIGHT）时放宽年龄/剩余两条门槛——真机日志里最后几百 KB
     * 常常只剩 1~3 路在磨，那几路的瞬时速度就是用户看到的「掉到 KB 级」。
     */
    private fun preemptSlowChunks(
        id: Long,
        downloaded: Long,
        elapsedMs: Long,
        workers: Int,
        diag: Map<String, InflightChunk>
    ) {
        if (diag.isEmpty()) return
        val avgPerConn = if (elapsedMs > 0 && workers > 0) downloaded * 1000 / elapsedMs / workers else 0L
        val floor = maxOf(PREEMPT_MIN_BPS, avgPerConn / 2)
        val now = System.currentTimeMillis()
        var taken = 0
        for ((chunkKey, d) in diag.entries.sortedBy { it.value.lastBps }) {
            if (taken >= PREEMPT_PER_TICK) break
            if (d.preemptCount >= PREEMPT_MAX) continue
            if (now - d.lastPreemptAtMs < PREEMPT_COOLDOWN_MS) continue
            // 收尾（在飞 ≤ PREEMPT_ENDGAME_INFLIGHT）时放宽「跑够久」和「剩余够多」两条门槛：
            // 此时其余连接已经没活干，再等下去毫无意义，重连握手（~0.5s）远比慢连接磨完剩余字节便宜。
            if (diag.size <= PREEMPT_ENDGAME_INFLIGHT) {
                if (d.elapsedMs < PREEMPT_ENDGAME_MIN_AGE_MS) continue
            } else {
                if (d.elapsedMs < PREEMPT_MIN_AGE_MS) continue
                if (d.size - d.bytes.get() < PREEMPT_MIN_REMAIN) continue
            }
            if (d.lastBps >= floor) continue
            d.preemptCount++
            d.lastPreemptAtMs = now
            d.preempt.set(true)
            // ★ 必须主动掐断在飞连接：只置标志位时，连接被 CDN 挂住（read 阻塞）就永远轮不到检查标志，
            //   日志里就会看到「标了卡死 / 记了抢占，但那条连接一直不换」（2026-10-23 实测）
            downloader.cancelChunkCall(id, d.start.toString())
            taken++
            Log.w(TAG, "runTask: id=$id 抢占慢连接 分片=$chunkKey(worker#${d.worker}) 起点=${d.start} 块=${diagSize(d.size)} 已收=${diagSize(d.bytes.get())} " +
                "瞬时=${diagSpeed(d.lastBps)} 阈值=${diagSpeed(floor)} 第${d.preemptCount}/$PREEMPT_MAX 次（换连接续传）")
            DownloadDebugLog.record(
                id, "自动重连",
                "分片=$chunkKey worker#${d.worker} 起点=${d.start} 块=${diagSize(d.size)} 已收=${diagSize(d.bytes.get())} " +
                    "瞬时=${diagSpeed(d.lastBps)} 阈值=${diagSpeed(floor)} 已跑=${d.elapsedMs / 1000}s " +
                    "无数据=${d.idleMs / 1000}s " +
                    "第${d.preemptCount}/$PREEMPT_MAX 次 → 已掐断当前连接、换新连接从已收字节续传" +
                    (if (d.preemptCount >= PREEMPT_MAX) "（已达自动重连上限，之后不再重连，直到该片重新排队）" else "")
            )
        }
    }

    /** 字节数转可读文本（抢占日志用） */
    private fun diagSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2fGB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format("%.1fMB", bytes / 1048576.0)
        bytes >= 1024L -> String.format("%.1fKB", bytes / 1024.0)
        else -> "${bytes}B"
    }

    /**
     * 速度转可读文本（调试日志用）：与 [formatSpeed] 的区别是**取不到就写「未知」而不是空串**——
     * 看门狗刚判定慢连接时 lastBps 可能还是 0，留空会让日志出现 `瞬时=` 这种没有值的字段。
     */
    private fun diagSpeed(bytesPerSec: Long): String =
        if (bytesPerSec > 0) formatSpeed(bytesPerSec) else "未知"

    /**
     * 进度落盘节流：多 worker 并发回调下，每 progressPersistIntervalMs 最多写一次 DB。
     * - force / (total>0 且 new>=total)：完成时强制写，确保最终进度准确；
     * - total<=0（大小未知）时仅按时间节流；
     * - 用 lastAt 的 CAS 保证并发下同一任务只有一个回调写库（避免多线程重复 UPDATE）。
     */
    private suspend fun persistProgressIfDue(
        id: Long,
        new: Long,
        total: Long,
        force: Boolean,
        lastAt: AtomicLong
    ) {
        val now = System.currentTimeMillis()
        val last = lastAt.get()
        if (force || (total > 0 && new >= total) || now - last >= progressPersistIntervalMs) {
            if (lastAt.compareAndSet(last, now)) {
                dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, new, total)
            }
        }
    }

    /** 完成任务并写入平均速度（字节/秒）：avg = total / 本次运行耗时 */
    private suspend fun completeWithAvg(id: Long, savedPath: String, total: Long) {
        val start = taskStartTimes.remove(id) ?: 0L
        val elapsedSec = ((System.currentTimeMillis() - start) / 1000.0).coerceAtLeast(1.0)
        val avg = if (total > 0 && elapsedSec > 0) (total / elapsedSec).toLong() else 0L
        DownloadDebugLog.record(id, "完成", "总大小=$total 本段耗时=${elapsedSec.toInt()}s 平均速度=$avg B/s 保存=$savedPath")
        DiagnosticLog.dbOp("download_task", "complete", rowsOf = { -1 }) {
            dao.complete(id, DownloadTaskEntity.STATUS_COMPLETED, savedPath, avg)
        }
    }

    /** 每个任务一把互斥锁：暂停后立即恢复时避免新旧协程并发写分片 */
    private val taskLocks = ConcurrentHashMap<Long, Mutex>()

    /** 任务请求头（Cookie/UA），暂停后恢复仍需使用 */
    private val taskHeaders = ConcurrentHashMap<Long, Map<String, String>>()

    /**
     * 单文件多源分片（实验性 C2）的备选源：同一文件其他账号的直链 + 各自请求头。
     * 与 [taskHeaders] 同寿命（入队写入、任务终态清理），重启后从 download_task 里恢复。
     */
    private val taskAltSources = ConcurrentHashMap<Long, List<DownloadSource>>()

    /** 已知文件大小（API 返回，避免探测失败）；-1 表示未知 */
    private val taskSizes = ConcurrentHashMap<Long, Long>()

    /** 镜像主 URL 的回退直连（仅 GitHub 等显式传入）；主 URL 探测失败时整任务切到此 URL 重下 */
    private val taskFallbackUrls = ConcurrentHashMap<Long, String>()

    /** 任务开始时间（毫秒）：完成时计算平均速度用（暂停/恢复会重置，表示最近一次运行段均值） */
    private val taskStartTimes = ConcurrentHashMap<Long, Long>()

    /** 任务下载完成后的清理回调（如删除网盘临时转存文件；下载成功后才触发） */
    private val taskCallbacks = ConcurrentHashMap<Long, suspend () -> Unit>()

    /**
     * DASH 合轨任务的**音轨请求头**：与 [taskHeaders] 同寿命（入队写入、终态清理），
     * 重启恢复时从 `download_task.mergeAudioHeadersJson` 读回（见 [loadPersistedMergeAudioHeaders]）。
     */
    private val taskMergeAudioHeaders = ConcurrentHashMap<Long, Map<String, String>>()

    /** 实时下载统计（速度/剩余时间/线程数） */
    private val _stats = MutableStateFlow<Map<Long, DownloadStats>>(emptyMap())
    val stats: StateFlow<Map<Long, DownloadStats>> = _stats.asStateFlow()

    /**
     * 各任务当前的在飞分片表（taskId → 该任务 runTask 里的在飞表）。
     *
     * ★ 只为「下载调试」按需读取，不参与任何下载逻辑：`runTask` 建表时登记、`start` 的 finally 里移除。
     *   用拉取式快照（[chunkDebugSnapshot]）而不是定时推送，是为了让没打开调试页时**零额外开销**。
     */
    private val activeChunkMaps = ConcurrentHashMap<Long, ConcurrentHashMap<String, InflightChunk>>()

    /**
     * 分片级校验：taskId → 每个分片**下载时**算出的 SHA-256（文件名 → 十六进制）。
     * 合并时逐片重算比对（`finishDownload`），内容对不上就拒绝保存损坏文件。
     * 只活在内存里、随任务结束清理；断点续传前缀由 [newPartDigest] 预先喂好，不额外读整片。
     */
    private val taskPartDigests = ConcurrentHashMap<Long, ConcurrentHashMap<String, String>>()

    /**
     * 百度 P2P 任务「带进度失败」的连续次数（taskId → 次数）。
     *
     * ★ Seed/fgid/密钥过期后重试只会一直失败。已有分片时不能整任务丢掉进度，也不能无限重试：
     *   连续失败达到阈值后保留 part、改用同一套 1 MiB 分片计划从 locatedownload 下发的明文 CDN
     *   续传（见 [runTask] 的 P2P 分支与 [BaiduP2pDownloader.downloadCdnRange]）。
     *   任务结束时清理，避免影响下一次全新下载。
     */
    private val p2pResumeFailures = ConcurrentHashMap<Long, Int>()

    /**
     * 为某个分片准备分片级校验摘要：先把**断点续传已有的前缀**喂进去，之后由
     * [ChunkDownloader.downloadChunk] 在写入时增量更新（全程只多读一次前缀，不额外读整个分片）。
     * ★ 前缀读取失败时返回 null（这一片放弃校验）：校验只做"额外保险"，绝不能把正常下载弄挂。
     */
    private fun newPartDigest(partFile: File): MessageDigest? = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        if (partFile.length() > 0) {
            FileInputStream(partFile).use { fis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = fis.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            }
        }
        md
    }.onFailure {
        Log.w(TAG, "分片摘要前缀读取失败（该片跳过校验）：${partFile.name} ${it.message}")
    }.getOrNull()

    /** 下载调试：某任务当前每个在飞分片（= 每个线程正在干什么）；无在飞分片时返回空表 */
    fun chunkDebugSnapshot(taskId: Long): List<ChunkDebug> {
        val map = activeChunkMaps[taskId] ?: return emptyList()
        return map.map { (key, d) ->
            ChunkDebug(
                key = key,
                start = d.start,
                size = d.size,
                worker = d.worker,
                received = d.bytes.get(),
                bps = d.lastBps,
                elapsedMs = d.elapsedMs,
                idleMs = d.idleMs,
                preemptCount = d.preemptCount,
                preempting = d.preempt.get()
            )
        }.sortedBy { it.start }
    }

    /** 下载调试：手动把某一路标记为「慢连接、换连接续传」（调试页的「强制重连」） */
    fun forcePreemptChunk(taskId: Long, key: String): Boolean {
        val d = activeChunkMaps[taskId]?.get(key) ?: return false
        DownloadDebugLog.record(
            taskId, "手动重连",
            "key=$key 起点=${d.start} 已收=${diagSize(d.bytes.get())}/${diagSize(d.size)} " +
                "瞬时=${diagSpeed(d.lastBps)} 已跑=${d.elapsedMs / 1000}s 无数据=${d.idleMs / 1000}s " +
                "已抢占${d.preemptCount}/$PREEMPT_MAX 次 → 已掐断当前连接、换新连接从已收字节续传"
        )
        d.preempt.set(true)
        // ★ 必须真的掐断在飞连接：只置标志位时，连接被 CDN 挂住（read 阻塞）就永远轮不到检查标志，
        //   界面表现就是「点了重连没反应」（2026-10-23 实测）
        downloader.cancelChunkCall(taskId, d.start.toString())
        return true
    }

    /** 下载调试：全局资源快照（在飞配额占用 / 活跃任务数 / 堆内存 / 分片 IO 线程池） */
    fun resourceDebugSnapshot(): DownloadResourceDebug {
        val rt = Runtime.getRuntime()
        val pool = chunkIoExecutor
        return DownloadResourceDebug(
            inflightCap = MAX_INFLIGHT_CHUNKS,
            inflightUsed = MAX_INFLIGHT_CHUNKS - inflightLimiter.availablePermits,
            activeTasks = activeJobs.size,
            heapUsed = rt.totalMemory() - rt.freeMemory(),
            heapMax = rt.maxMemory(),
            poolSize = pool.poolSize,
            poolActive = pool.activeCount,
            poolQueue = pool.queue.size
        )
    }

    /** 进度落盘节流（毫秒）：updateProgress 写库会触发全表 Flow 重发 → 主线程全列表重组；
     *  按字节（256KB）节流时高速下载每秒写库几十次，主线程重组洪峰 → ANR。
     *  改为按时间节流落盘，UI 进度由内存 _stats 高频展示、DB 低频持久化（断点续传最多丢几百 ms 进度）。 */
    private val progressPersistIntervalMs = 500L

    /**
     * 下载页任务流：只读轻量投影（[DownloadTaskDao.observeSummaries]），不再一次性加载
     * 请求头 / 多源直链 / 音轨等大字段 —— 那正是 issue #306 里 CursorWindow NO_MEMORY 崩溃的根因。
     *
     * 大字段按 id 单独取（`dao.get`），下载执行链路完全不受影响。
     * 若投影在历史任务极多时仍超窗，退化为最近 [TASK_LIST_FALLBACK_LIMIT] 条，不让整个页面崩掉。
     */
    val tasks: Flow<List<DownloadTaskEntity>> = dao.observeSummaries()
        .map { list -> list.map(DownloadTaskSummary::toUiEntity) }
        .catch { e ->
            if (e !is IllegalStateException) throw e
            DiagnosticLog.warn(
                DiagnosticLog.DOWNLOAD, "download_list_cursor_overflow",
                "任务列表 CursorWindow 读取失败，退化为最近 $TASK_LIST_FALLBACK_LIMIT 条：${e.message}"
            )
            emitAll(
                dao.observeRecentSummaries(TASK_LIST_FALLBACK_LIMIT)
                    .map { list -> list.map(DownloadTaskSummary::toUiEntity) }
            )
        }

    /** 入队并立即开始下载 */
    suspend fun enqueue(
        url: String,
        fileName: String,
        headers: Map<String, String> = emptyMap(),
        /** 已知文件大小（字节）；-1 表示未知，需探测 */
        size: Long = -1L,
        /** 下载来源平台标识（按平台应用下载线程数设置）；通用/手动添加传空串 */
        platform: String = "",
        /** 镜像主 URL 不可达时的回退直连（默认空=不回退）；仅 GitHub 等镜像下载传入 */
        fallbackUrl: String = "",
        /**
         * 单文件多源分片（实验性 C2）的备选源（同一文件其他账号的直链 + 各自请求头）。
         * 空 = 单源，行为与未开启该功能时完全一致；只对内置分片下载器生效，Gopeed 引擎任务忽略它。
         */
        altSources: List<DownloadSource> = emptyList(),
        /**
         * 需要合轨的**音轨直链**（哔哩哔哩 DASH 高清：音视频分离成两路）。
         * 非空 = 先下视频轨（[url]）与音轨（本字段）再合轨成一个 mp4（见 `DashMuxer`）；
         * 空 = 普通单文件下载。带合轨的任务**强制走内置下载器**（Gopeed 引擎没有合轨能力）。
         */
        mergeAudioUrl: String = "",
        /** 音轨的请求头（与 [headers] 一样加密落库；各平台校验 Referer/Cookie） */
        mergeAudioHeaders: Map<String, String> = emptyMap(),
        /**
         * 动图（Live Photo）的**动图资源直链**（微博 `.mov` / 抖音 mp4）。
         * 非空 = 先下 [url] 的静图与该资源，再合成为相册认可的动态照片；默认产物是 `.jpg`，
         * iQOO Neo9S Pro+（V2403A）保存为同 ID 的 JPG + MP4 双文件（见 `MotionPhotoWriter`）。
         * 空 = 普通单文件下载。
         * 带动图的任务同样**强制走内置下载器**（引擎不支持合成）。
         */
        motionUrl: String = "",
        /**
         * **只要音频**：下完整个视频后把音轨抽出来，产物是 `.m4a`（见 `AudioExtractor`）。
         * [fileName] 应当已经是 `.m4a` 名字。带这个标记的任务**强制走内置下载器**（引擎没有后处理能力）。
         */
        audioOnly: Boolean = false,
        /** 下载成功完成后的清理回调（如删除网盘临时转存文件）；失败/取消不触发。
         * 注意：必须是最后一个参数（调用点有大量尾随 lambda 用法，放它之后会编译失败）。 */
        onComplete: suspend () -> Unit = {}
    ): Long {
        // 磁力链接只能交给 Gopeed 引擎（见 magnetBlockReason）；平台标识同时落库，便于事后区分
        val isMagnet = MagnetLink.isMagnet(url)
        val taskPlatform = if (isMagnet) DownloadPlatform.MAGNET else platform
        // 文件名兜底：空白时从 URL 推导，避免保存时变成时间戳。
        // 磁力链接走 dn= 里自带的显示名（元数据到手后再换成真正的种子名，见 completeEngineTask）
        val rawName = fileName.ifBlank {
            if (isMagnet) {
                MagnetLink.displayName(url)
            } else {
                url.substringAfterLast('/').substringBefore('?')
                    .ifBlank { "download_${System.currentTimeMillis()}" }
            }
        }
        // ★ 全应用唯一的文件名归一化点（issue #215）：任务文件名都从这里进库，所以内置下载器与
        //   Gopeed 引擎两条路径一起修。上游会把「同名冲突」写成 `x.apk (1)`（后缀被顶到最后，
        //   系统按末尾后缀认类型 ⇒ 安装器打不开），也会把 MIME 兜底扩展名叠上去变成 `x.md.txt`。
        val safeName = DownloadFileNames.normalize(rawName)
        Log.d(TAG, "enqueue: origin=${LogRedactor.url(url)} fileName=$safeName headers=${headers.keys} size=$size")
        val id = DiagnosticLog.dbOp("download_task", "insert", rowsOf = { 1 }) {
            dao.insert(
                DownloadTaskEntity(
                    url = url,
                    fileName = safeName,
                    requestHeadersJson = encodeHeaders(headers),
                    altSourcesJson = encodeAltSources(altSources),
                    mergeAudioUrl = mergeAudioUrl,
                    mergeAudioHeadersJson = if (mergeAudioUrl.isNotBlank()) encodeHeaders(mergeAudioHeaders) else "",
                    motionUrl = motionUrl,
                    audioOnly = audioOnly,
                    platform = taskPlatform
                )
            )
        }
        // 诊断日志：任务入队（下载模块记体积/平台，操作模块记一笔「用户加了任务」）
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "task_enqueue", taskId = id, status = "pending",
            size = size.takeIf { it > 0 },
            summary = "platform=$taskPlatform name=$safeName url=${LogRedactor.url(url)}"
        )
        DiagnosticLog.event(
            DiagnosticLog.OPERATION, "download_enqueue",
            "id=$id platform=$taskPlatform size=$size name=$safeName"
        )
        DownloadDebugLog.record(
            id, "入队",
            "平台=${taskPlatform.ifBlank { "-" }} 文件名=$safeName " +
                "大小=${if (size > 0) size else "未知"} 直链=${LogRedactor.url(url)}"
        )
        // 保存请求头（Cookie/UA），暂停后恢复仍需携带
        if (headers.isNotEmpty()) taskHeaders[id] = headers
        // 备选源（多源分片）同样留在内存里，恢复/续传时不必回查数据库
        if (altSources.isNotEmpty()) taskAltSources[id] = altSources
        if (size > 0) taskSizes[id] = size
        if (fallbackUrl.isNotBlank()) taskFallbackUrls[id] = fallbackUrl
        if (mergeAudioUrl.isNotBlank()) taskMergeAudioHeaders[id] = mergeAudioHeaders
        taskCallbacks[id] = onComplete
        // 磁力但引擎不可用：立刻落一条**带原因的失败任务**并结束。若照常走内置下载器，
        // 它会把 magnet: 当普通 URL 发 HTTP 请求，最后抛一个和「该去导入内核」毫无关系的协议错误。
        val blocked = magnetBlockReason(isMagnet)
        if (blocked != null) {
            Log.w(TAG, "磁力任务被拦下：id=$id 原因=$blocked")
            DownloadDebugLog.record(id, "拦截失败", blocked)
            taskCallbacks.remove(id)
            // 不会有下载协程来消费这几份内存数据了，直接清掉
            taskHeaders.remove(id)
            taskAltSources.remove(id)
            taskMergeAudioHeaders.remove(id)
            taskSizes.remove(id)
            taskFallbackUrls.remove(id)
            dao.updateStatus(id, DownloadTaskEntity.STATUS_FAILED)
            dao.updateError(id, blocked)
            DownloadService.notifyResult(
                context, id, safeName, success = false, error = blocked, promote = showSpeedProvider()
            )
            return id
        }
        if (shouldUseEngine(
                taskPlatform,
                needMerge = mergeAudioUrl.isNotBlank() ||
                    motionUrl.isNotBlank() ||
                    audioOnly ||
                    // P2P 快照只有本项目内置下载器认识；Gopeed 会把它当未知协议。
                    BaiduP2pSpec.isP2p(url)
            )
        ) {
            // 任务登记、下载页展示、完成清理回调都与内置下载器完全一致，只有「执行」交给 Gopeed 引擎
            startViaEngine(id, url, safeName, headers, taskPlatform)
        } else {
            start(id, headers)
        }
        return id
    }

    /**
     * 保存本地生成的小文本文件（如 B 站字幕转出的 SRT）到下载目录，返回落盘路径；失败返回 null。
     *
     * ★ 字幕不是网络直链，不能走 [enqueue]（那会把原始 JSON 原样存下来、也不会有 SRT 转换）：
     *   这里复用与普通下载一致的 [DownloadSaver] 与 [saveDirProvider]，保存目录和重名策略
     *   才和用户预期一致（自定义目录 / 系统 Download 目录）。
     */
    suspend fun saveGeneratedText(fileName: String, content: String): String? =
        withContext(Dispatchers.IO) {
            val tmp = File(context.cacheDir, "generated_${System.nanoTime()}.txt")
            try {
                tmp.writeText(content)
                DownloadSaver.save(context, fileName, tmp, saveDirProvider())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticLog.warn(
                    DiagnosticLog.DOWNLOAD, "save_generated_failed",
                    "保存生成文本失败：$fileName ${e.message}"
                )
                null
            } finally {
                tmp.delete()
            }
        }

    /**
     * 是否把任务交给 Gopeed 引擎：设置里选了引擎 + 引擎已导入；GitHub 走镜像回退（引擎不支持），
     * **需要本地后处理的任务**（DASH 合轨、动图合成、抽取音轨 —— 引擎都没有这些能力）也始终用内置下载器。
     */
    private fun shouldUseEngine(platform: String, needMerge: Boolean = false): Boolean =
        shouldUseEngineForTask(
            platform = platform,
            needMerge = needMerge,
            engine = settings.downloadEngine,
            engineInstalled = GopeedEngine.isInstalled(context),
            baiduDownloadMode = settings.baiduDownloadMode
        )

    /**
     * 磁力链接是否可下：返回 null = 可以（交给引擎），否则是给用户看的拦截原因。
     *
     * 磁力（BT）只有 Gopeed 内核里有实现（内核注册了 hls/http/bt/ed2k 四个协议），内置分片下载器
     * 是纯 HTTP Range 实现，喂它 magnet: 只会得到没意义的报错 —— 所以这里宁可拦住并说清楚要做什么。
     */
    private fun magnetBlockReason(isMagnet: Boolean): String? {
        if (!isMagnet) return null
        if (!GopeedEngine.isInstalled(context)) {
            return AppStrings.get(R.string.ed_magnet_need_kernel)
        }
        if (settings.downloadEngine != SettingsRepository.ENGINE_GOPEED) {
            return AppStrings.get(R.string.ed_magnet_need_engine)
        }
        return null
    }

    /**
     * 用 Gopeed 引擎开始下载：确保引擎在跑 → 建任务 → 引擎任务 ID 写回本地记录 → 拉起进度同步。
     *
     * 建任务失败按普通失败任务落库（errorMsg 写引擎原文），不做静默回退到内置下载器——
     * 用户明确选了引擎，悄悄换下载器比报错更难排查。
     */
    private suspend fun startViaEngine(
        id: Long,
        url: String,
        fileName: String,
        headers: Map<String, String>,
        platform: String
    ) {
        val engineTaskId = try {
            withContext(Dispatchers.IO) {
                val dir = GopeedEngine.resolveDownloadDir(context)
                if (GopeedEngine.state.value != GopeedEngine.State.RUNNING) {
                    GopeedEngine.start(context, dir)
                }
                // ★ 目录结构必须拆成「saveDir + 纯文件名」两段交给引擎，不能把带斜杠的相对路径
                //   整串塞进 opts.name：引擎按纯文件名处理时（取 basename / 净化非法字符）斜杠会被吃掉，
                //   整批文件就平铺到引擎目录根 —— 表现为「整个文件夹下载后只有一个文件进了文件夹，
                //   其余散落在下载目录」。桌面版一直是这样拆的，Android 这边之前漏了。
                val safe = DownloadPathPolicy.sanitize(
                    fileName,
                    "download_${System.currentTimeMillis()}"
                )
                val destDir = if (safe != null && safe.relativeDirectory.isNotBlank()) {
                    File(dir, safe.relativeDirectory)
                } else {
                    dir
                }
                // 引擎不会替我们建目录：目录不存在就把任务建在了一个不存在的路径上
                if (!destDir.exists() && !destDir.mkdirs()) {
                    throw java.io.IOException(AppStrings.get(R.string.ed_engine_create_dir_failed, destDir))
                }
                GopeedEngine.createTask(
                    url = url,
                    saveDir = destDir,
                    headers = headers,
                    // 磁力（BT）不吃连接数：那是 http 协议的分片并发参数
                    connections = if (platform == DownloadPlatform.MAGNET) 0 else threadProvider(platform),
                    // 磁力在元数据到手前没有名字：交给引擎自己命名（种子名稍后写回本地记录）
                    name = if (platform == DownloadPlatform.MAGNET) "" else (safe?.fileName ?: fileName),
                    labels = mapOf("yunxTaskId" to id.toString())
                )
            }
        } catch (e: Throwable) {
            Log.e(TAG, "引擎建任务失败：id=$id ${e.message}", e)
            DownloadDebugLog.record(id, "失败", "引擎建任务失败：${e.message ?: e.javaClass.simpleName}")
            dao.updateStatus(id, DownloadTaskEntity.STATUS_FAILED)
            dao.updateError(id, e.message ?: e.toString())
            return
        }
        Log.d(TAG, "引擎任务已创建：yunxId=$id engineId=$engineTaskId")
        DownloadDebugLog.record(id, "引擎任务创建", "engineId=$engineTaskId 平台=$platform 连接数=${threadProvider(platform)}")
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "engine_task_created", taskId = id, status = "downloading",
            summary = "engineId=$engineTaskId platform=$platform name=$fileName"
        )
        taskEngineIds[id] = engineTaskId
        // 记录本段运行起点：完成时用它算平均速度
        taskStartTimes[id] = System.currentTimeMillis()
        // 保活：第一个引擎任务拉起前台服务 + WakeLock，锁屏/退后台引擎才不会被系统收掉
        if (engineKeepAliveIds.add(id)) onTaskStarted(id)
        dao.updateEngineTaskId(id, engineTaskId)
        dao.updateStatus(id, DownloadTaskEntity.STATUS_DOWNLOADING)
        startEngineSync()
    }

    /**
     * 引擎任务进度同步：把引擎侧状态回写到本地记录（下载页读的还是 Room，所以必须回写），
     * 完成时触发 onComplete 清理回调。没有可同步任务就自动退出，下次建引擎任务时再拉起。
     *
     * 每轮先确保引擎在运行：进程重启后引擎里可能还有未完成任务（引擎自己持久化在 bolt 里），
     * 引擎重启后这些任务一般是 pause 状态，会被回写成本地「已暂停」，由用户决定是否继续。
     */
    private fun startEngineSync() {
        if (engineSyncJob?.isActive == true) return
        engineSyncJob = scope.launch {
            while (isActive) {
                val pending = runCatching { dao.listSyncableEngineTasks() }.getOrDefault(emptyList())
                if (pending.isEmpty()) return@launch
                if (GopeedEngine.state.value != GopeedEngine.State.RUNNING) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            GopeedEngine.start(context, GopeedEngine.resolveDownloadDir(context))
                        }
                    }.onFailure { Log.e(TAG, "引擎同步时启动引擎失败：${it.message}", it) }
                }
                for (task in pending) {
                    taskEngineIds[task.id] = task.engineTaskId
                    val status = runCatching {
                        withContext(Dispatchers.IO) { GopeedEngine.taskStatus(task.engineTaskId) }
                    }.getOrNull() ?: continue
                    when (status.status) {
                        "done" -> completeEngineTask(task, status.total)
                        "error" -> {
                            Log.e(TAG, "引擎任务失败：yunxId=${task.id} engineId=${task.engineTaskId}")
                            DiagnosticLog.error(
                                DiagnosticLog.DOWNLOAD, "engine_task_failed", code = "ENGINE_ERROR",
                                summary = "task=${task.id} engineId=${task.engineTaskId} name=${task.fileName}"
                            )
                            dao.updateStatus(task.id, DownloadTaskEntity.STATUS_FAILED)
                            dao.updateError(task.id, AppStrings.get(R.string.ed_engine_download_failed))
                            _stats.update { it - task.id }
                            taskEngineIds.remove(task.id)
                            taskStartTimes.remove(task.id)
                            releaseEngineTaskMemory(task.id)
                            if (engineKeepAliveIds.remove(task.id)) onTaskFinished()
                            DownloadService.notifyResult(
                                context, task.id, task.fileName,
                                success = false, error = AppStrings.get(R.string.ed_engine_download_failed),
                                promote = showSpeedProvider()
                            )
                        }
                        "pause" -> {
                            dao.updateStatus(task.id, DownloadTaskEntity.STATUS_PAUSED)
                            _stats.update { it - task.id }
                            // 引擎侧自己变暂停（进程重启后未续传等）：保活到此为止，用户点继续时会重新拉起
                            if (engineKeepAliveIds.remove(task.id)) onTaskFinished()
                        }
                        "wait" -> {
                            // 超出「最大同时下载任务数」，被引擎排在 waitTasks 里等空位（上限见 GopeedEngine.applyRuntimeConfig）
                            // → 本地记成「等待中」。★ 不能落到下面的 else：那会显示成 0% 的「下载中」，看着像卡死。
                            // 进度一律不动（排队中引擎报的是 0）：任务被挤出后重新上车时，库里的进度还是上次那份。
                            dao.updateStatus(task.id, DownloadTaskEntity.STATUS_PENDING)
                            _stats.update { it - task.id }
                            DiagnosticLog.log(
                                DiagnosticLog.DOWNLOAD, "task_queued", taskId = task.id, status = "wait",
                                summary = "engineId=${task.engineTaskId} 超出最大同时下载任务数，引擎排队中"
                            )
                        }
                        else -> {
                            val total = if (status.total > 0L) status.total else task.totalSize
                            dao.updateProgress(
                                task.id,
                                DownloadTaskEntity.STATUS_DOWNLOADING,
                                status.downloaded,
                                total
                            )
                            // 实时速度直接取引擎给的（TaskRuntimeStatus.speed），剩余时间自己算
                            _stats.update {
                                it + (task.id to DownloadStats(
                                    speed = status.speed,
                                    remainMillis = if (status.speed > 0L && total > status.downloaded) {
                                        (total - status.downloaded) * 1000L / status.speed
                                    } else {
                                        -1L
                                    },
                                    chunkCount = threadProvider(task.platform).coerceAtLeast(1)
                                ))
                            }
                            // 前台通知：与内置下载器共用同一条 2 秒节流和速度来源（_stats），所以写在 _stats 之后
                            notifyProgress(task.id, task.fileName, status.downloaded, total)
                        }
                    }
                }
                delay(engineSyncIntervalMs)
            }
        }
    }

    /** 引擎任务完成：状态/保存路径/平均速度落库 + 触发清理回调（语义与内置下载器的完成路径一致） */
    private suspend fun completeEngineTask(task: DownloadTaskEntity, size: Long) {
        val dir = GopeedEngine.resolveDownloadDir(context)
        DownloadDebugLog.record(task.id, "完成", "引擎任务完成 大小=$size 目录=$dir")
        // 磁力（BT）任务的真实名字/落盘结构只有引擎解析完元数据才知道：
        // 引擎侧 TorrentDirMaker 用 opts.path、FilePathMaker 返回「种子名/子路径」⇒ 多文件种子落成
        // <下载目录>/<种子名>/...，单文件种子落成 <下载目录>/<种子名>。本地记录里的 fileName 是元数据
        // 到手前自己起的显示名，直接拿它拼路径会指向一个不存在的文件（打开/删除本地文件全会错）。
        // 非磁力任务读一次详情也无害（名字与 fileName 一致，多一次 GET 而已），所以不做分支区别对待。
        val detail = runCatching { withContext(Dispatchers.IO) { GopeedEngine.taskDetail(task.engineTaskId) } }
            .onFailure { Log.w(TAG, "读取引擎任务详情失败，用本地文件名兜底：id=${task.id} ${it.message}") }
            .getOrNull()
        val isMagnetTask = task.platform == DownloadPlatform.MAGNET
        val realName = detail?.name?.takeIf { it.isNotBlank() } ?: task.fileName
        // ★ 非磁力任务的实际落盘位置 = 引擎目录 + 相对子目录 + 文件名（子目录是作为 saveDir 下发的，
        //   见 startViaEngine）。只用「引擎目录 + 引擎报的名字」拼会丢掉子目录 ⇒ 记录指向一个
        //   不存在的文件，之后「打开 / 删除本地文件」都会找错地方。磁力例外：落盘结构由种子决定。
        val savedPath = if (isMagnetTask) {
            File(dir, realName).absolutePath
        } else {
            val safe = DownloadPathPolicy.sanitize(task.fileName, "download_${task.id}")
            if (safe != null) {
                File(File(dir, safe.relativeDirectory), safe.fileName).absolutePath
            } else {
                File(dir, realName).absolutePath
            }
        }
        // 平均速度 = 引擎给出的总大小 ÷ 本段运行时长（暂停/继续会重置起点，与内置下载器口径一致）
        val startedAt = taskStartTimes.remove(task.id) ?: 0L
        val avgSpeed = if (startedAt > 0L && size > 0L) {
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            size * 1000L / elapsed
        } else {
            0L
        }
        dao.complete(task.id, DownloadTaskEntity.STATUS_COMPLETED, savedPath, avgSpeed)
        _stats.update { it - task.id }
        Log.d(TAG, "引擎任务完成：yunxId=${task.id} engineId=${task.engineTaskId} path=$savedPath size=$size " +
            "avg=$avgSpeed files=${detail?.fileCount ?: -1} folder=${detail?.folder ?: false}")
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "engine_task_complete", taskId = task.id, status = "completed",
            size = size,
            summary = "path=$savedPath 文件数=${detail?.fileCount ?: -1} 目录=${detail?.folder ?: false}"
        )
        if (isMagnetTask && realName != task.fileName) {
            // 磁力：把界面上占位的显示名换成真正的种子名（失败只记日志，不影响已完成状态）。
            // ★ 非磁力不要回写：task.fileName 里带着相对目录，用引擎报的纯文件名覆盖会把目录丢掉。
            runCatching { dao.updateFileName(task.id, realName) }
                .onFailure { Log.w(TAG, "回写种子名失败：id=${task.id} ${it.message}") }
        }
        taskEngineIds.remove(task.id)
        releaseEngineTaskMemory(task.id)
        // 保活收尾 + 结果通知（与内置下载器走同一条前台通知通道）
        if (engineKeepAliveIds.remove(task.id)) onTaskFinished()
        DownloadService.notifyResult(
            context, task.id, realName,
            success = true, promote = showSpeedProvider()
        )
        taskCallbacks.remove(task.id)?.let { cb -> runCatching { cb() } }
    }

    private fun releaseEngineTaskMemory(id: Long) {
        taskHeaders.remove(id)
        taskSizes.remove(id)
        taskFallbackUrls.remove(id)
    }

    /** 引擎任务暂停：异步转发给引擎，状态由同步循环回写 */
    private fun pauseEngineTask(id: Long, engineId: String) {
        _stats.update { it - id }
        // 用户主动暂停：保活立刻收尾，前台服务/WakeLock 不再为它保持
        if (engineKeepAliveIds.remove(id)) onTaskFinished()
        scope.launch {
            // 已完成/已失败的任务不能被「暂停」覆盖（与 pause() 同一原因，见 issue #245）
            val t = dao.get(id) ?: return@launch
            if (t.status == DownloadTaskEntity.STATUS_COMPLETED ||
                t.status == DownloadTaskEntity.STATUS_FAILED
            ) {
                return@launch
            }
            runCatching { withContext(Dispatchers.IO) { GopeedEngine.pauseTask(engineId) } }
                .onFailure { Log.e(TAG, "引擎暂停失败：id=$id ${it.message}", it) }
            dao.updateStatus(id, DownloadTaskEntity.STATUS_PAUSED)
        }
    }

    /** 引擎任务继续：转发 continue 并重新拉起同步 */
    private fun resumeEngineTask(id: Long, engineId: String) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { GopeedEngine.continueTask(engineId) } }
                .onFailure { Log.e(TAG, "引擎继续失败：id=$id ${it.message}", it) }
            // 本段运行起点重置：平均速度口径与内置下载器一致（最近一段运行）
            taskStartTimes[id] = System.currentTimeMillis()
            // 继续下载：重新拉起前台服务保活（暂停时刚刚收尾过）
            if (engineKeepAliveIds.add(id)) onTaskStarted(id)
            dao.updateStatus(id, DownloadTaskEntity.STATUS_DOWNLOADING)
            startEngineSync()
        }
    }

    /**
     * 重新下载：用原直链新建任务（任务卡长按菜单「重新下载」）。
     * 先做 Range 探测校验直链有效性：403/404/网络错误视为直链已过期，返回 false 由 UI 提示。
     * 磁力链接跳过探测——getTotalSize 是 HTTP Range 探测，喂它 magnet: 必然失败，
     * 会让「重新下载」永远提示直链失效；磁力直接重新入队，引擎不可用时由 enqueue 的拦截说明原因。
     */
    suspend fun redownload(id: Long): Boolean {
        val task = dao.get(id) ?: return false
        val headers = loadPersistedHeaders(id)
        if (!MagnetLink.isMagnet(task.url)) {
            val valid = runCatching { downloader.getTotalSize(task.url, headers) != null }.getOrDefault(false)
            if (!valid) return false
        }
        enqueue(task.url, task.fileName, headers, task.totalSize, task.platform)
        return true
    }

    /** 开始/恢复下载（断点续传） */
    fun start(id: Long, headers: Map<String, String> = emptyMap()) {
        // 引擎任务绝不能落到内置分片下载器（会重复下载同一个 URL）：转发 continue 即可
        taskEngineIds[id]?.let { engineId ->
            resumeEngineTask(id, engineId)
            return
        }
        // 恢复时未传 headers：沿用入队时保存的（Cookie/UA 对直链下载是必需的）
        val effectiveHeaders = headers.ifEmpty { taskHeaders[id] ?: emptyMap() }
        Log.d(TAG, "start: id=$id headers=${effectiveHeaders.keys}")
        DownloadDebugLog.record(id, "开始/恢复", "请求头=${effectiveHeaders.keys.joinToString(",").ifBlank { "-" }}")
        synchronized(jobsLock) {
            // 原子注册：检查 + 占位 + launch + complete 在同一锁内完成，
            // pause/remove 要么拿到已注册的 job，要么拿不到（视为未运行）
            val existing = activeJobs[id]
            if (existing != null) {
                // job 仍活跃（正在下载/收尾）：忽略本次 start，避免重复启动
                if (existing.isCompleted && existing.getCompleted().isActive) return
                // job 已结束但 finally 尚未清理（暂停后立即恢复的残留）：
                // 移除旧引用，继续注册新 job，保证"点开始"立即生效
                activeJobs.remove(id)
            }
            val deferred = CompletableDeferred<Job>()
            activeJobs[id] = deferred
            val job = scope.launch {
                try {
                    // 任务开始：有任务在下载时保持前台服务（避免切后台限速/进程被杀）
                    onTaskStarted(id)
                    // 任务级互斥：同一任务串行执行，暂停后立刻恢复不会并发写分片
                    taskLocks.getOrPut(id) { Mutex() }.withLock {
                        val restoredHeaders = if (effectiveHeaders.isNotEmpty()) {
                            effectiveHeaders
                        } else {
                            loadPersistedHeaders(id)
                        }
                        if (restoredHeaders.isNotEmpty()) taskHeaders[id] = restoredHeaders
                        runTaskWithRetry(id, restoredHeaders)
                    }
                } catch (e: CancellationException) {
                    // 主动暂停/删除：part 文件保留（或由 remove 清理）；状态已由调用方设置
                    _stats.update { it - id }
                } catch (e: Exception) {
                    _stats.update { it - id }
                    // 协程已被取消（暂停/删除）：不标记失败，避免覆盖 PAUSED 状态
                    if (isTaskActive()) {
                        val reason = e.message ?: e.javaClass.simpleName
                        Log.e(TAG, "task $id failed: $reason", e)
                        DownloadDebugLog.record(id, "失败", reason)
                        dao.updateStatus(id, DownloadTaskEntity.STATUS_FAILED)
                        dao.updateError(id, reason)
                        // 终态通知：失败同样先出流体云胶囊，随后转为可划掉的普通通知
                        DownloadService.notifyResult(
                            context, id, dao.get(id)?.fileName ?: AppStrings.get(R.string.ed_default_task_name),
                            success = false, error = reason, promote = showSpeedProvider()
                        )
                    } else {
                        Log.w(TAG, "task $id cancelled: ${e.message}")
                    }
                } finally {
                    // 任务结束（成功/失败/暂停/删除）：无任务时停止前台服务
                    onTaskFinished()
                    // 任务协程已结束，在飞表不会再更新：撤掉下载调试的登记（否则会留下一个空表占位）
                    activeChunkMaps.remove(id)
                    taskPartDigests.remove(id)
                    p2pResumeFailures.remove(id)
                    // 只移除自己注册的 deferred：
                    // 若暂停后立即恢复（新 job 已注册到同一 id），不能误删新任务的注册，
                    // 否则新任务将无法再被暂停/删除（后台继续下载）
                    synchronized(jobsLock) {
                        if (activeJobs[id] === deferred) activeJobs.remove(id)
                    }
                    // 注意：taskLocks 不在此清理 —— 若新任务已 getOrPut 拿到锁，
                    // 旧任务 finally 的 remove 会误删新任务的锁导致并发写分片
                }
            }
            // launch 是同步返回 Job 的，锁内 complete，pause/remove 的 await 立即返回
            deferred.complete(job)
        }
    }

    /** 任务开始/结束计数：控制前台服务生命周期（有任务在下载即保持前台） */
    private suspend fun onTaskStarted(id: Long) {
        if (activeTaskCount.getAndIncrement() == 0) {
            val name = runCatching { dao.get(id)?.fileName }.getOrNull()
                ?: AppStrings.get(R.string.ed_default_task_name)
            // 走引用计数版：内核包下载（KernelProvisioner）也在用同一条前台服务，谁都不能直接停
            DownloadService.acquire(context, name)
        }
        // 锁屏保持下载：开启时获取 PARTIAL_WAKE_LOCK（息屏维持 CPU/网络）
        acquireWakeLockIfNeeded()
    }

    private fun onTaskFinished() {
        if (activeTaskCount.decrementAndGet() <= 0) {
            activeTaskCount.set(0)
            DownloadService.release(context)
            releaseWakeLock()
        }
    }

    // ---------- 锁屏保持下载（WakeLock） ----------

    @Volatile
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    private fun acquireWakeLockIfNeeded() {
        if (!keepWhenLockedProvider()) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK, "yunx:download"
            ).apply { setReferenceCounted(false) }
        }
        wakeLock?.let { if (!it.isHeld) it.acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    /** 暂停下载（保留 part 文件与请求头） */
    fun pause(id: Long) {
        Log.d(TAG, "pause: id=$id")
        DiagnosticLog.event(DiagnosticLog.OPERATION, "download_pause", "id=$id")
        DownloadDebugLog.record(id, "暂停", "用户暂停，分片文件保留")
        // 引擎任务：额外通知引擎暂停；本地状态与清理继续走下面的原逻辑（引擎任务没有分片文件，两步互不干扰）
        taskEngineIds.remove(id)?.let { engineId -> pauseEngineTask(id, engineId) }
        // 立即中断该任务所有分片网络请求（不依赖协程取消传播，阻塞 IO 马上停止）
        downloader.cancelCalls(id)
        val deferred = synchronized(jobsLock) { activeJobs.remove(id) }
        _stats.update { it - id }
        scope.launch {
            // 等协程真正退出（确保没有半截写入）后，以磁盘 part/seg 真实大小为准回写进度：
            // 暂停瞬间最后一次 onBytes 可能被取消丢弃，DB 落后于磁盘 → 恢复时进度回跳
            cancelAndAwaitExit(id, deferred)
            val real = chunkDirOf(id).listFiles()
                ?.filter {
                    it.name.startsWith("part_") ||
                        (it.name.startsWith("seg_") && it.name.endsWith(".part"))
                }
                ?.sumOf { it.length() } ?: 0L
            val t = dao.get(id) ?: return@launch
            // ★ 已完成/已失败的任务不能被「暂停」覆盖：点击暂停时任务恰好刚收尾，旧逻辑会把
            //   COMPLETED 改写成 PAUSED。而删除对话框只在 COMPLETED 时才提供「同时删除本地文件」，
            //   用户删掉任务后已保存的文件留在下载目录，重新下载同名文件就会多出一份（issue #245）。
            if (t.status == DownloadTaskEntity.STATUS_COMPLETED ||
                t.status == DownloadTaskEntity.STATUS_FAILED
            ) {
                return@launch
            }
            if (real > t.downloadedSize) {
                dao.updateProgress(id, DownloadTaskEntity.STATUS_PAUSED, real, t.totalSize)
            } else {
                dao.updateStatus(id, DownloadTaskEntity.STATUS_PAUSED)
            }
        }
    }

    /**
     * 删除任务：取消下载 + 清 DB + 清 part 文件。
     * @param deleteLocal 同时删除已保存到本地的文件（savePath）
     */
    fun remove(id: Long, deleteLocal: Boolean = false) {
        Log.d(TAG, "remove: id=$id deleteLocal=$deleteLocal")
        DownloadDebugLog.record(id, "删除", "deleteLocal=$deleteLocal")
        DownloadDebugLog.drop(id)
        // 引擎任务：额外通知引擎删除；本地清理（DB 记录 + 已下载文件）继续走下面的原逻辑
        taskEngineIds.remove(id)?.let { engineId ->
            releaseEngineTaskMemory(id)
            // 用户删除：保活收尾（未完成的任务被删掉后，前台服务不该继续挂着）
            if (engineKeepAliveIds.remove(id)) onTaskFinished()
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { GopeedEngine.deleteTask(engineId) } }
                    .onFailure { Log.e(TAG, "引擎删除任务失败：id=$id ${it.message}", it) }
            }
        }
        // 立即中断该任务所有分片网络请求
        downloader.cancelCalls(id)
        _stats.update { it - id }
        taskHeaders.remove(id)
        taskFallbackUrls.remove(id)
        taskPartDigests.remove(id)
        // 删除任务同样触发清理回调（如删除网盘临时转存文件）：
        // 用户放弃下载时云盘里已转存的临时文件也应一并清理
        val cleanup = taskCallbacks.remove(id)
        taskLocks.remove(id)
        val deferred = synchronized(jobsLock) { activeJobs.remove(id) }
        scope.launch {
            // 若任务正在下载：取消并**有界**等待协程退出，
            // 确保没有后台残留下载、part 文件无 fd 占用（否则删了仍占空间）。
            // 超时也继续清理：写满磁盘时 MediaProvider/FUSE 操作可能长时间不返回，
            // 旧实现的无界等待会让「删除」看起来完全没反应（幽灵任务）。
            cancelAndAwaitExit(id, deferred)
            if (deleteLocal) {
                dao.get(id)?.savePath?.let {
                    val deleted = DownloadSaver.delete(context, it)
                    Log.d(TAG, "remove: id=$id 删除本地文件 ${if (deleted) "成功" else "失败/未找到"} ($it)")
                }
            }
            DiagnosticLog.dbOp("download_task", "delete", rowsOf = { -1 }) { dao.delete(id) }
            DiagnosticLog.event(
                DiagnosticLog.OPERATION, "download_remove",
                "id=$id deleteLocal=$deleteLocal"
            )
            chunkDirOf(id).deleteRecursively()
            // 旧版本遗留的私有合并副本（本版本已不再产生，见 finishDownload）；失败不阻断
            File(context.cacheDir, "merged_$id").delete()
            // 删除任务后清理云盘转存（与下载成功完成同语义）；失败不阻断
            cleanup?.let { runCatching { it() } }
        }
    }

    /**
     * 取消任务协程并等待其退出。
     * 阻塞式 IO（大文件写盘、MediaProvider 调用）不响应取消，无界等待会让暂停/删除按钮「点不动」，
     * 故等待设上限：超时后照常执行后续清理，残留协程会因分片目录被删而自行失败。
     */
    private suspend fun cancelAndAwaitExit(id: Long, deferred: CompletableDeferred<Job>?) {
        val job = deferred?.await() ?: return
        job.cancel()
        if (withTimeoutOrNull(JOB_EXIT_WAIT_MS) { job.join() } == null) {
            Log.w(TAG, "等待任务协程退出超时 id=$id（阻塞式 IO 未响应取消），继续清理")
        }
    }

    // ---------- 内部实现 ----------

    private fun encodeHeaders(headers: Map<String, String>): String {
        val json = JSONObject().apply { headers.forEach { (name, value) -> put(name, value) } }.toString()
        return credentialCipher.encrypt(json, "download.requestHeaders")
    }

    /**
     * 备选源（实验性 C2）落库：数组 JSON 整体按 `download.altSources` 处理 ——
     * 里面是各账号的直链与 Cookie（凭证已不再加密，见 [PlaintextCredentialCipher]）。
     * 空列表存空串，与「从未开启该功能」完全同形。
     */
    private fun encodeAltSources(sources: List<DownloadSource>): String {
        if (sources.isEmpty()) return ""
        val array = JSONArray()
        sources.forEach { source ->
            array.put(
                JSONObject().apply {
                    put("url", source.url)
                    put(
                        "headers",
                        JSONObject().apply { source.headers.forEach { (name, value) -> put(name, value) } }
                    )
                }
            )
        }
        return credentialCipher.encrypt(array.toString(), "download.altSources")
    }

    /**
     * 取回备选源。解析失败（密文损坏 / 换了密钥）时按**单源**处理而不是清任务：
     * 多源只是提速手段，丢了它照样能把文件下完，没必要因此让用户丢进度。
     */
    private suspend fun loadPersistedAltSources(id: Long): List<DownloadSource> {
        val stored = dao.get(id)?.altSourcesJson.orEmpty()
        if (stored.isBlank()) return emptyList()
        return runCatching {
            val text = credentialCipher.decrypt(stored, "download.altSources")
            val array = JSONArray(text)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val url = obj.optString("url")
                    if (url.isBlank()) continue
                    val headersJson = obj.optJSONObject("headers")
                    val headers = buildMap {
                        headersJson?.keys()?.forEach { name -> put(name, headersJson.getString(name)) }
                    }
                    add(DownloadSource(url, headers))
                }
            }
        }.getOrElse {
            Log.w(TAG, "loadPersistedAltSources: id=$id 解析失败，本次按单源下载")
            emptyList()
        }
    }

    private suspend fun loadPersistedHeaders(id: Long): Map<String, String> {
        val stored = dao.get(id)?.requestHeadersJson.orEmpty()
        if (stored.isBlank()) return emptyMap()
        return runCatching {
            val jsonText = credentialCipher.decrypt(stored, "download.requestHeaders")
            val json = JSONObject(jsonText)
            buildMap {
                json.keys().forEach { name -> put(name, json.getString(name)) }
            }.also {
                // 旧版本密文：读到即用明文回写覆盖，之后不再走解密路径
                if (credentialCipher.isEncrypted(stored)) {
                    dao.updateRequestHeaders(id, encodeHeaders(it))
                }
            }
        }.getOrElse {
            // ★ 解不开就**不要**把存的那份请求头覆盖成空表：那等于把「恢复下载」要用的 Cookie
            //   直接丢掉，又是一次「一次抖动 = 不可逆丢数据」。本次读不到就按空表返回，
            //   下次读取可能就正常了（真丢了下一次也读不出来，任务会以可见的下载错误暴露）。
            Log.w(TAG, "loadPersistedHeaders: id=$id 请求头解密失败，保留原值：${it.message}")
            emptyMap()
        }
    }

    /** 当前协程是否仍活跃（暂停/删除触发取消后为 false） */
    private suspend fun isTaskActive(): Boolean = coroutineContext[Job]?.isActive == true

    /** 等待并发许可：当前下载任务数 >= 上限时轮询等待（暂停/取消可退出等待） */
    private suspend fun awaitConcurrencySlot() {
        val max = concurrencyProvider().coerceAtLeast(1)
        while (isTaskActive() && activeDownloads.get() >= max) {
            delay(300)
        }
    }

    /**
     * 「再试一次也是同一个结果」的失败：不参与 [runTaskWithRetry] 的自动重试。
     *
     * 典型场景是 DASH 合轨失败：两轨都已经下完（4K 轨道几十上百 MB），合轨失败是确定性的
     * （编码不受支持 / 轨道不配套），重试只会把整个文件重下一遍 —— 用户看到的就是
     * 「下完了、进度归零、又开始下」。所以这类错误直接落成失败任务，把原因写清楚。
     */
    private class NonRetryableDownloadException(message: String) : Exception(message)

    /**
     * 执行任务并支持失败自动重试（断点续传，part 文件保留）。
     * 同时负责「最大同时下载任务数」并发许可的获取/释放。
     */
    private suspend fun runTaskWithRetry(id: Long, headers: Map<String, String>) {
        var attempts = 0
        val maxRetries = retryCountProvider().coerceIn(0, 10)
        while (true) {
            // 并发许可：排队等待，直到有空闲下载槽位（或任务被暂停/取消）
            awaitConcurrencySlot()
            if (!isTaskActive()) return
            activeDownloads.incrementAndGet()
            try {
                try {
                    runTask(id, headers)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NonRetryableDownloadException) {
                    Log.d(TAG, "runTaskWithRetry: id=$id 不重试（确定性失败）：${e.message}")
                    throw e
                } catch (e: Exception) {
                    attempts++
                    if (isTaskActive() && attempts <= maxRetries) {
                        Log.d(TAG, "runTaskWithRetry: id=$id 失败，自动重试 $attempts/$maxRetries：${e.message}")
                        DiagnosticLog.warn(
                            DiagnosticLog.DOWNLOAD, "task_retry",
                            "task=$id | attempt=$attempts/$maxRetries | err=${e.message}"
                        )
                        DownloadDebugLog.record(id, "重试", "第 $attempts/$maxRetries 次：${e.message}")
                        // 逐次递增延迟，避免失败风暴
                        delay(1200L * attempts)
                    } else {
                        throw e
                    }
                }
            } finally {
                activeDownloads.decrementAndGet()
            }
        }
    }

    private suspend fun runTask(id: Long, headers: Map<String, String>) {
        // 协程已被取消（暂停/删除）：直接退出，不写状态
        if (!isTaskActive()) return
        var task = dao.get(id) ?: return
        dao.updateStatus(id, DownloadTaskEntity.STATUS_DOWNLOADING)
        taskStartTimes[id] = System.currentTimeMillis()
        Log.d(TAG, "runTask: id=$id fileName=${task.fileName}")
        // 下载调试：记下开始时的网络/电源环境（网络类型、信号、省电模式），后面靠看门狗检测「是否切换网络」
        if (DownloadDebugLog.isEnabled()) {
            DownloadDebugLog.record(id, "网络环境", DownloadDebugLog.environmentSnapshot(context))
        }

        // 仅下载音频：下完整段视频后抽出音轨写成 .m4a（见 AudioExtractor），不走 Range 分片
        // ★ 必须排在合轨判断之前：DASH 任务也可能被要求「只要音频」，那时要下的是音轨而不是合轨
        if (task.audioOnly) {
            Log.d(TAG, "runTask: id=$id 仅音频 来源=${LogRedactor.url(task.url)}")
            audioOnlyDownload(id, task, headers)
            return
        }

        // DASH 分轨合轨（哔哩哔哩高清）：视频轨 + 音轨各自下载 → 合轨（DashMuxer），不走 Range 分片
        if (task.mergeAudioUrl.isNotBlank()) {
            Log.d(TAG, "runTask: id=$id DASH 分轨合轨 音轨=${LogRedactor.url(task.mergeAudioUrl)}")
            dashMergeDownload(id, task, headers)
            return
        }

        // 动图（Live Photo）：静图 + 动图资源各自下载 → 合成「动态照片」，同样不走 Range 分片
        if (task.motionUrl.isNotBlank()) {
            Log.d(TAG, "runTask: id=$id 动图合成 动图=${LogRedactor.url(task.motionUrl)}")
            motionPhotoDownload(id, task, headers)
            return
        }

        // HLS（m3u8 转码流，如 UC play）：不走 Range 分片，直接拉分片合并
        if (task.url.contains(".m3u8", true) || task.url.contains(".m3u", true)) {
            Log.d(TAG, "runTask: id=$id HLS 转码流下载 origin=${LogRedactor.url(task.url)}")
            hlsDownload(id, task, headers)
            return
        }

        // 百度 P2P 快照不是 HTTP URL，不能交给大小探测。
        // 失败分三种处理：
        // 1) 还没有任何分片 → 直接换成快照内置的明文 CDN，走通用分片下载；
        // 2) 已有分片、首次失败 → 交给 runTaskWithRetry 再试（避免一次节点抖动丢进度）；
        // 3) 已有分片、连续失败达到阈值 → 保留 part，改用**同一套分片计划**从 CDN 续传
        //    （Seed/fgid/密钥过期后重试只会一直失败，不能让用户删任务重下）。
        val p2pSpec = BaiduP2pSpec.decode(task.url)
        if (p2pSpec != null) {
            val p2pFallback = p2pSpec.cdnUrls.firstOrNull()
            // 用户关掉「下载重试」时第一次带进度失败就直接切 CDN，否则先用一次重试探抖动。
            val p2pCdnThreshold = if (retryCountProvider() > 0) 2 else 1
            // 上一次运行已经判定「改走 CDN 续传」时，直接跳过 Seed 控制面。
            var cdnOnly = (p2pResumeFailures[id] ?: 0) >= p2pCdnThreshold
            while (true) {
                try {
                    p2pDownload(id, task, p2pSpec, headers, cdnOnly)
                    p2pResumeFailures.remove(id)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (p2pFallback.isNullOrBlank()) throw e
                    val progressed = chunkDirOf(id).walkTopDown()
                        .filter { it.isFile && it.name.startsWith("part_") }
                        .sumOf { it.length() }
                    if (progressed <= 0L) {
                        Log.w(
                            TAG,
                            "runTask: id=$id P2P 初始化失败，回退 CDN：${e.message}"
                        )
                        DownloadDebugLog.record(
                            id, "P2P 回退 CDN",
                            "尚未产生分片，切换到 ${LogRedactor.url(p2pFallback)}：" +
                                (e.message ?: e.javaClass.simpleName)
                        )
                        DiagnosticLog.warn(
                            DiagnosticLog.DOWNLOAD, "baidu_p2p_cdn_fallback",
                            "task=$id | ${e.message}"
                        )
                        chunkDirOf(id).deleteRecursively()
                        taskPartDigests.remove(id)
                        p2pResumeFailures.remove(id)
                        task = task.copy(url = p2pFallback)
                        break
                    }
                    val failures = p2pResumeFailures.merge(id, 1, Int::plus) ?: 1
                    if (!cdnOnly && failures < p2pCdnThreshold) throw e
                    if (cdnOnly) throw e
                    cdnOnly = true
                    Log.w(
                        TAG,
                        "runTask: id=$id P2P 连续失败 $failures 次（已下载 $progressed 字节），" +
                            "保留分片改走 CDN 续传：${e.message}"
                    )
                    DownloadDebugLog.record(
                        id, "P2P 转 CDN 续传",
                        "失败 $failures 次后保留 $progressed 字节，改用 CDN 补齐：" +
                            (e.message ?: e.javaClass.simpleName)
                    )
                    DiagnosticLog.warn(
                        DiagnosticLog.DOWNLOAD, "baidu_p2p_resume_via_cdn",
                        "task=$id | failures=$failures | progressed=$progressed | ${e.message}"
                    )
                }
            }
        }

        // 总大小以服务器探测为准（Range0-0 的 Content-Range 是真实总大小），
        // 避免各平台传入的 size 与实际不符导致分片区间错误 → 文件截断/膨胀损坏
        // 镜像主 URL 探测失败且带回退直连时（GitHub 下载），整任务切到原始直连重下，避免镜像挂掉整任务失败
        val fallbackUrl = taskFallbackUrls[id]
        var probedSize = downloader.getTotalSize(task.url, headers)
        if (probedSize == null && !fallbackUrl.isNullOrBlank()) {
            Log.w(TAG, "runTask: id=$id 镜像主 URL 不可达，回退原始直连下载")
            task = task.copy(url = fallbackUrl)
            probedSize = downloader.getTotalSize(task.url, headers)
        }
        val total = probedSize
            ?: taskSizes[id]?.takeIf { it > 0 }
        if (total == null) {
            // 服务器不返回文件大小（Range/Content-Length 均缺失）：降级为流式下载（开放区间 Range）
            Log.w(TAG, "runTask: id=$id 无法获取总大小，降级流式下载 origin=${LogRedactor.url(task.url)}")
            DownloadDebugLog.record(id, "降级流式下载", "服务器未返回大小（Content-Length/Range 均缺失）")
            DiagnosticLog.warn(DiagnosticLog.DOWNLOAD, "task_stream_fallback", "task=$id | 服务器没给大小，降级流式下载")
            streamDownload(id, task, headers)
            return
        }
        Log.d(TAG, "getTotalSize: id=$id total=$total origin=${LogRedactor.url(task.url)}")
        DownloadDebugLog.record(id, "探测大小", "total=$total 已有进度=${task.downloadedSize}")
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "task_size_probed", taskId = id, status = "downloading", size = total,
            summary = "已有进度=${task.downloadedSize} url=${LogRedactor.url(task.url)}"
        )
        // ★ 钳制后再回写：库里可能残留旧版本写下的虚高进度（> total），别把它原样再写一遍
        dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, minOf(task.downloadedSize, total), total)
        // 取到大小后再次检查取消（暂停可能发生在 getTotalSize 期间）
        if (!isTaskActive()) return

        val threadCount = threadProvider(task.platform).coerceAtLeast(1)
        val chunkCount = chunkCountFor(total, threadCount)
        val chunkSize = ceil(total.toDouble() / chunkCount).toLong()
        val chunkDir = chunkDirOf(id).apply { mkdirs() }
        // 分片级校验：本次运行内记录每个分片下载时算出的摘要，合并时逐片重算比对（下面清空旧分片时会一并清掉）
        val partDigests = ConcurrentHashMap<String, String>()
        taskPartDigests[id] = partDigests
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "chunk_plan", taskId = id, status = "downloading", size = total,
            summary = "线程数=$threadCount 分片数=$chunkCount 分片大小=$chunkSize 已完成=${task.downloadedSize}"
        )
        // ★ 分片计划签名：part_$i 按索引命名，但区间由 chunkCount/total 推导。
        //   若跨会话改了线程数或服务器探测大小变化 → 旧 part 区间错位 → 续传膨胀/损坏。
        //   检测到计划不一致时整目录清空重下（旧 part 不可信）。
        val mainPoolCount = (chunkCount * 0.7).toInt().coerceIn(1, chunkCount) // 主池片数（70%）
        val elasticStart = mainPoolCount * chunkSize                          // 弹性区起始字节
        val planFile = File(chunkDir, "plan.txt")
        val plan = "chunks=$chunkCount total=$total main=$mainPoolCount"
        if (planFile.exists() && planFile.readText() != plan) {
            Log.w(TAG, "runTask: id=$id 分片计划变化（$plan），清空旧 part 重下")
            DownloadDebugLog.record(id, "断点失效", "分片计划变化（$plan），清空旧分片重下")
            chunkDir.deleteRecursively()
            chunkDir.mkdirs()
            partDigests.clear()   // 旧分片已删，摘要一并作废
        } else {
            // 计划一致（断点续传）：主池 part_i 与弹性区 seg_{start}_{end} 均按文件已有长度续传
            // （seg 文件名携带区间信息，downloadChunk 按长度续传，不再删除重下）
        }
        planFile.writeText(plan)
        // 有效并发：仅迅雷（CDN 对单文件并发 Range 有阈值，约 8 个，超过会降级 200 整文件）封顶安全上限；
        // 其他平台保持用户设置的线程数（满并发）
        val isXunlei = headers["User-Agent"]?.contains("xunlei", ignoreCase = true) == true ||
            task.url.contains("xunlei", ignoreCase = true)
        val effectiveWorkers = if (isXunlei) {
            min(threadCount, RANGE_WORKERS_CAP).coerceAtLeast(1)
        } else {
            threadCount.coerceAtLeast(1)
        }
        // ★ 实际 worker 再钳一道「全进程在飞上限」（设置页档位已同步收到 64，这里是兜底）：
        //   真实并行度受 Dispatchers.IO（默认 64）与内存预算约束，超出的 worker 只会排队等
        //   信号量、白白多占协程与排队 Call；钳掉后吞吐不变（分片盈余仍由任务池 + 弹性区提供）。
        //   注意：threadCount 仍原样传给 chunkCountFor —— plan.txt 签名不能变，否则断点续传失效。
        val actualWorkers = min(effectiveWorkers, MAX_INFLIGHT_CHUNKS)
        Log.d(TAG, "分片规划: id=$id chunks=$chunkCount main=$mainPoolCount elasticStart=$elasticStart " +
            "size=$chunkSize threads=$threadCount effectiveWorkers=$effectiveWorkers " +
            "actualWorkers=$actualWorkers inflightCap=$MAX_INFLIGHT_CHUNKS isXunlei=$isXunlei")
        DownloadDebugLog.record(
            id, "分片规划",
            "分片数=$chunkCount 主池=$mainPoolCount 弹性起点=$elasticStart 单片=$chunkSize " +
                "线程=$threadCount 有效并发=$effectiveWorkers 实际worker=$actualWorkers 迅雷=$isXunlei"
        )

        // ---------- 单文件多源分片（实验性 C2）----------
        // 同一个文件的多条直链分属不同账号，分片按序号轮流交给不同源（每条直链带着它自己账号的请求头）。
        // ★ 分片规划一个字节都不动（chunkCount / total / plan.txt 全不变）⇒ 与单源共用同一套断点续传：
        //   开关该功能只影响「哪条直链下哪一片」，分片区间与文件名不变，已有断点不会失效。
        // 未开启 / 平台不支持 / 只有一个账号时 sources 只有主源一项，行为与开启前完全一致。
        val altSources = taskAltSources[id] ?: loadPersistedAltSources(id).also {
            if (it.isNotEmpty()) taskAltSources[id] = it
        }
        val sources = buildList {
            add(DownloadSource(task.url, headers))
            altSources.forEach { source -> if (source.url.isNotBlank()) add(source) }
        }
        /** 某个字节偏移所在分片用哪个源：offset / chunkSize 就是分片序号，按序号轮转 */
        fun sourceOf(offset: Long): DownloadSource =
            if (sources.size == 1) sources[0] else sources[((offset / chunkSize) % sources.size).toInt()]
        if (sources.size > 1) {
            DownloadDebugLog.record(id, "多源分片", "源数=${sources.size}（含主源）分片按序号轮流使用")
        }

        // 注册实时统计：线程数 = 实际并发（受安全上限与内存预算约束）
        _stats.update { it + (id to DownloadStats(0L, -1L, actualWorkers)) }

        // 统计已有 part/seg 大小（断点续传起点）。
        // ★★ 必须按「当前计划」逐片校验，不能直接按磁盘长度求和（2026-10-23 修「下载卡百分百」）：
        //    旧 job 残留的分片可能与当前计划重叠（分片数/片大小改过就必然错位），
        //    求和会得到「比总大小还大」的进度 → 被钳到 100% → 界面永远卡 100% 但任务下不完。
        //    规则：主池第 i 片只认 part_i 且长度不超过该片区间长度；弹性区只认位于弹性起点
        //    （= mainPoolCount × chunkSize）之后的 seg，且长度不超过「到文件末尾」的剩余量。
        val downloaded = AtomicLong(0)
        (0 until mainPoolCount).forEach { i ->
            val begin = i * chunkSize
            val end = minOf(begin + chunkSize, total)
            val len = File(chunkDir, "part_$i").length()
            downloaded.addAndGet(len.coerceIn(0L, (end - begin).coerceAtLeast(0L)))
        }
        // 弹性区起点：主池覆盖 [0, mainPoolCount × chunkSize)，弹性 seg 只应落在这之后
        val segRegionStart = mainPoolCount.toLong() * chunkSize
        chunkDir.listFiles { f -> f.name.startsWith("seg_") && f.name.endsWith(".part") }
            ?.forEach { f ->
                val segStart = f.name.removePrefix("seg_").removeSuffix(".part").toLongOrNull()
                // 落在主池区间里的 seg 属于旧计划残留：不计入（否则与主池的 part 重复计数）
                if (segStart != null && segStart >= segRegionStart) {
                    downloaded.addAndGet(f.length().coerceIn(0L, (total - segStart).coerceAtLeast(0L)))
                }
            }
        // 双重保险：即使仍有竞态，显示也绝不越过总大小
        val init = minOf(downloaded.get(), total)
        downloaded.set(init)
        // ★★ 双向校正：原先只「变大时回写」，于是旧版本写下的虚高值（69.2GB > total 67.7GB，实测）
        //    永远留在库里，任务每次恢复都直接从 100% 起跳、再也下不完。现在只要与磁盘真实进度不一致就压回来。
        if (init != task.downloadedSize) {
            dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, init, total)
        }
        val lastPersistAt = AtomicLong(0L)
        val speedRecorder = SpeedRecorder()

        // ---------- 任务池（主池 70% 等分）+ 弹性区（30%，空闲线程中点劈分） ----------
        val results = arrayOfNulls<ChunkResult?>(mainPoolCount)
        val nextIdx = AtomicInteger(0)
        val fallback = AtomicBoolean(false)              // 任一分片检测到「服务器忽略 Range」→ 整任务回退单流
        val failReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val rangeIgnoredCount = AtomicInteger(0)         // RANGE_IGNORED 累计次数（偶发 200 容忍）

        // ★ 弹性区分配器（IDM 式动态分片）：按字节顺序发块、区间物理相邻，替代中点劈分（根治中后段掉速）。
        //   续传：不完整 seg 删除重下；完整 seg 前缀推进 nextStart（弹性区按序分配，完成块天然是字节前缀）。
        //   块大小随实时速度自适应并尾部收缩，保证全部连接忙到最后一块，消除"末尾只剩少数大块 → 拖尾特别慢"。
        val elasticAllocator = ElasticAllocator(total, elasticStart, actualWorkers, chunkSize)
        if (elasticStart < total) {
            // 不完整 seg 删除（重下）
            chunkDir.listFiles { f -> f.name.startsWith("seg_") && f.name.endsWith(".part") }?.forEach { f ->
                val name = f.name.removePrefix("seg_").removeSuffix(".part")
                val s = name.substringBefore('_').toLongOrNull() ?: return@forEach
                val e = name.substringAfter('_').toLongOrNull() ?: return@forEach
                if (f.length() < (e - s + 1)) f.delete()
            }
            // 推进到已完整前缀末尾（只前进，跳过已下载弹性块）
            val doneSegs = chunkDir.listFiles { f -> f.name.startsWith("seg_") && f.name.endsWith(".part") }
                ?.mapNotNull { f ->
                    val name = f.name.removePrefix("seg_").removeSuffix(".part")
                    val s = name.substringBefore('_').toLongOrNull() ?: return@mapNotNull null
                    val e = name.substringAfter('_').toLongOrNull() ?: return@mapNotNull null
                    if (f.length() >= (e - s + 1)) s to e else null
                }?.sortedBy { it.first } ?: emptyList()
            var resumeNext = elasticStart
            for ((s, e) in doneSegs) {
                if (s == resumeNext) resumeNext = e + 1 else break
            }
            elasticAllocator.skipTo(resumeNext)
        }
        val elasticResults = ConcurrentHashMap<String, ChunkResult>()
        // 在飞分片表（key = m<片号> / seg@<起点> / retry@<起点>）：仅供看门狗算瞬时速度与抢占判定
        val inflightChunks = ConcurrentHashMap<String, InflightChunk>()
        // 登记给「下载调试」按需读取（start 的 finally 里移除）；不在下载热路径上做任何额外工作
        activeChunkMaps[id] = inflightChunks

        val allOk = coroutineScope {
            // ★ worker 数已钳到 actualWorkers；在飞槽位由全进程共享的 inflightLimiter 控制
            //   （见字段注释：绝不手动 release，也不要改回「每任务一个信号量」）
            val workers = List(actualWorkers) { workerIndex ->
                async(chunkIoDispatcher) {
                    // 阶段 1：主池循环领取
                    while (true) {
                        if (fallback.get()) break
                        val i = nextIdx.getAndIncrement()
                        if (i >= mainPoolCount) break
                        // 错峰建连：首请求前按序号微延迟，平摊 TCP/TLS 突发（仅影响首请求，不影响稳态并发）
                        if (i > 0) delay(min(i.toLong(), STAGGER_CAP.toLong()) * STAGGER_MS)
                        inflightLimiter.withPermit {
                            if (fallback.get()) return@withPermit
                            val start = i * chunkSize
                            val end = min(start + chunkSize - 1, total - 1)
                            // 登记在飞分片（key=m<片号>）：看门狗据此算单路瞬时速度、判定慢连接抢占
                            val diagKey = "m${i + 1}"
                            val diag = InflightChunk(start, end - start + 1, workerIndex)
                            inflightChunks[diagKey] = diag
                            // 分片级校验：本片（含续传前缀）的摘要，写完即登记，合并时比对
                            val partFile = File(chunkDir, "part_$i")
                            val partDigest = newPartDigest(partFile)
                            // 多源分片：这一片交给哪个账号的直链（单源时恒为主源）
                            val src = sourceOf(start)
                            val res = try {
                                downloader.downloadChunk(
                                    taskId = id, url = src.url, start = start, end = end,
                                    partFile = partFile, headers = src.headers,
                                    // ★ chunkKey = 该片的起点：让「重连」/抢占能据此主动掐断这条连接
                                    chunkKey = diag.start.toString(),
                                    preempt = diag.preempt,
                                    contentDigest = partDigest
                                ) { bytes ->
                                    speedLimiter.awaitAllow(bytes)
                                    diag.bytes.addAndGet(bytes)   // 采样：供看门狗算瞬时速度
                                    // ★ 钳制到 total：任何竞态都不可能让显示超过总大小
                                    val new = minOf(downloaded.addAndGet(bytes), total)
                                    if (!isTaskActive()) return@downloadChunk
                                    speedRecorder.onBytes(new)?.let { speed ->
                                        // ★ 实时速度注入弹性分配器：块大小随真实吞吐自适应（IDM 式动态分片）
                                        elasticAllocator.recentSpeedBps = speed
                                        val remain = if (speed > 0) (total - new) * 1000 / speed else -1L
                                        _stats.update { it + (id to DownloadStats(speed, remain, actualWorkers)) }
                                    }
                                    notifyProgress(id, task.fileName, new, total)
                                    persistProgressIfDue(id, new, total, force = false, lastAt = lastPersistAt)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failReason.compareAndSet(
                                    null,
                                    AppStrings.get(
                                        R.string.ed_chunk_failed_detail,
                                        i + 1,
                                        mainPoolCount,
                                        e.message ?: e.javaClass.simpleName
                                    )
                                )
                                ChunkResult.FAILED
                            } finally {
                                inflightChunks.remove(diagKey)
                            }
                            // 只在成功时登记摘要：失败/忽略 Range 的片会在后续重试里重新算
                            if (res == ChunkResult.OK && partDigest != null) {
                                partDigests[partFile.name] = partDigest.digest().toHexDigest()
                            }
                            // 抢占后的结果：这条分片换过连接，最终是续传成功还是仍失败（含换连接后跑出的成绩）
                            if (diag.preemptCount > 0) {
                                DownloadDebugLog.record(
                                    id, "抢占结果",
                                    "分片=$diagKey worker#$workerIndex 结果=${res.name} " +
                                        // ★「本轮已收」= 这一轮 pass 从网络收到的字节，**不含**磁盘上已有的续传前缀；
                                    //   所以「已收=0B 结果=OK」表示这一片早就在磁盘上齐了，不是误判
                                    "本轮已收=${diagSize(diag.bytes.get())}/${diagSize(diag.size)} " +
                                        "用时=${diag.elapsedMs / 1000}s 共抢占${diag.preemptCount}次"
                                )
                            }
                            results[i] = res
                            when (res) {
                                ChunkResult.RANGE_IGNORED -> {
                                    // 偶发 200（CDN 限流中间态）不算真降级：前 N 次不触发回退，继续领新片；
                                    // 持续 RANGE_IGNORED 才回退单流
                                    val n = rangeIgnoredCount.incrementAndGet()
                                    Log.w(TAG, "runTask: id=$id 分片${i + 1} 检测到服务器忽略Range（累计 $n/$RANGE_IGNORED_TOLERANCE）")
                                    if (n >= RANGE_IGNORED_TOLERANCE) fallback.compareAndSet(false, true)
                                }
                                ChunkResult.FAILED -> failReason.compareAndSet(
                                    null,
                                    AppStrings.get(R.string.ed_chunk_download_failed, i + 1, mainPoolCount)
                                )
                                else -> {}
                            }
                        }
                    }
                    // 阶段 2：主池取空 → 弹性区按字节顺序领取 4MB 块（空闲线程逐个平滑转入，并发形态不突变）
                    while (!fallback.get()) {
                        val range = elasticAllocator.take() ?: break
                        val s = range.first
                        val e = range.last
                        val key = "${s}_${e}"
                        // 登记在飞弹性块（key=seg@<起点>）：看门狗据此算单路瞬时速度、判定慢连接抢占
                        val diagKey = "seg@$s"
                        val diag = InflightChunk(s, e - s + 1, workerIndex)
                        inflightChunks[diagKey] = diag
                        // 分片级校验：弹性块的摘要
                        val segFile = File(chunkDir, "seg_$key.part")
                        val segDigest = newPartDigest(segFile)
                        val res = try {
                            inflightLimiter.withPermit {
                                if (fallback.get()) return@withPermit ChunkResult.FAILED
                                // 多源分片：弹性块按它在文件里的偏移选源
                                val src = sourceOf(s)
                                downloader.downloadChunk(
                                    taskId = id, url = src.url, start = s, end = e,
                                    partFile = segFile, headers = src.headers,
                                    chunkKey = diag.start.toString(),
                                    preempt = diag.preempt,
                                    contentDigest = segDigest
                                ) { bytes ->
                                    speedLimiter.awaitAllow(bytes)
                                    diag.bytes.addAndGet(bytes)   // 采样：供看门狗算瞬时速度
                                    // ★ 钳制到 total：任何竞态都不可能让显示超过总大小
                                    val new = minOf(downloaded.addAndGet(bytes), total)
                                    if (!isTaskActive()) return@downloadChunk
                                    speedRecorder.onBytes(new)?.let { speed ->
                                        // ★ 实时速度注入弹性分配器：块大小随真实吞吐自适应（IDM 式动态分片）
                                        elasticAllocator.recentSpeedBps = speed
                                        val remain = if (speed > 0) (total - new) * 1000 / speed else -1L
                                        _stats.update { it + (id to DownloadStats(speed, remain, actualWorkers)) }
                                    }
                                    notifyProgress(id, task.fileName, new, total)
                                    persistProgressIfDue(id, new, total, force = false, lastAt = lastPersistAt)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ChunkResult.FAILED
                        } finally {
                            inflightChunks.remove(diagKey)
                        }
                        if (res == ChunkResult.OK && segDigest != null) {
                            partDigests[segFile.name] = segDigest.digest().toHexDigest()
                        }
                        // 抢占后的结果（弹性区）
                        if (diag.preemptCount > 0) {
                            DownloadDebugLog.record(
                                id, "抢占结果",
                                "分片=$diagKey worker#$workerIndex 结果=${res.name} " +
                                    // ★「本轮已收」= 这一轮 pass 从网络收到的字节，**不含**磁盘上已有的续传前缀；
                                    //   所以「已收=0B 结果=OK」表示这一片早就在磁盘上齐了，不是误判
                                    "本轮已收=${diagSize(diag.bytes.get())}/${diagSize(diag.size)} " +
                                    "用时=${diag.elapsedMs / 1000}s 共抢占${diag.preemptCount}次"
                            )
                        }
                        elasticResults[key] = res
                        when (res) {
                            ChunkResult.RANGE_IGNORED -> {
                                val n = rangeIgnoredCount.incrementAndGet()
                                Log.w(TAG, "runTask: id=$id 弹性区间 $key 检测到服务器忽略Range（累计 $n/$RANGE_IGNORED_TOLERANCE）")
                                if (n >= RANGE_IGNORED_TOLERANCE) fallback.compareAndSet(false, true)
                            }
                            ChunkResult.FAILED -> failReason.compareAndSet(
                                null,
                                AppStrings.get(R.string.ed_elastic_range_failed, s, e)
                            )
                            else -> {}
                        }
                    }
                }
            }
            // 看门狗：周期刷新每路瞬时速度，并判定是否把慢连接换掉（worker 全部跑完即停）
            val preemptJob = launch(Dispatchers.IO) {
                val runStartMs = System.currentTimeMillis()
                var lastNetSig = DownloadDebugLog.networkSignature(context)
                while (true) {
                    delay(PREEMPT_TICK_MS)
                    // ★ 慢连接抢占（永久逻辑，勿删）：先刷新瞬时速度，再以本任务的平均单连接速度为参照
                    sampleInflightChunks(inflightChunks)
                    preemptSlowChunks(id, downloaded.get(), System.currentTimeMillis() - runStartMs, actualWorkers, inflightChunks)
                    // 下载调试：网络特征串变化 = 换了网络（切 Wi-Fi/蜂窝、掉线重连、开关飞行模式），附完整环境
                    if (DownloadDebugLog.isEnabled()) {
                        val sig = DownloadDebugLog.networkSignature(context)
                        if (sig != lastNetSig) {
                            lastNetSig = sig
                            DownloadDebugLog.record(id, "网络变化", DownloadDebugLog.environmentSnapshot(context))
                        }
                    }
                }
            }
            workers.awaitAll()
            preemptJob.cancel()
            !fallback.get() && results.all { it == ChunkResult.OK } &&
                elasticResults.values.all { it == ChunkResult.OK }
        }

        // ---------- 三种结局 ----------
        if (fallback.get()) {
            // 服务器忽略 Range：回退单条整文件流（只下一次，不按分片重复下载整文件）
            Log.w(TAG, "runTask: id=$id 回退单流整文件下载（避免重复下载整文件）")
            singleStreamFallback(id, task, headers, total, chunkDir, failReason)
            return
        }
        if (!allOk) {
            // 失败区间并行重试：收集主池缺失片 + 弹性区失败区间，复用 worker 池并发补下
            val missing = buildList {
                for (i in 0 until mainPoolCount) {
                    val f = File(chunkDir, "part_$i")
                    val s = i * chunkSize
                    val e = min(s + chunkSize - 1, total - 1)
                    if (f.length() < (e - s + 1)) add(RetryRange(s, e, f))
                }
                elasticResults.forEach { (key, res) ->
                    if (res != ChunkResult.OK) {
                        val s = key.substringBefore('_').toLong()
                        val e = key.substringAfter('_').toLong()
                        add(RetryRange(s, e, File(chunkDir, "seg_$key.part")))
                    }
                }
            }
            Log.e(TAG, "runTask: id=$id 缺失区间 ${missing.size} 个 reason=${failReason.get()}，并行重试")
            val retryOk = if (missing.isEmpty()) true else coroutineScope {
                val retryIdx = AtomicInteger(0)
                val retryResults = arrayOfNulls<ChunkResult?>(missing.size)
                val retryWorkers = List(min(actualWorkers, missing.size)) { retryWorkerIndex ->
                    async(chunkIoDispatcher) {
                        while (true) {
                            if (!isTaskActive()) break
                            val pos = retryIdx.getAndIncrement()
                            if (pos >= missing.size) break
                            val m = missing[pos]
                            // 重试区间同样登记：重试期间的慢连接也会被看门狗采样、抢占
                            val diagKey = "retry@${m.start}"
                            val diag = InflightChunk(m.start, m.end - m.start + 1, retryWorkerIndex)
                            inflightChunks[diagKey] = diag
                            // 分片级校验：重试区间的摘要
                            val retryDigest = newPartDigest(m.file)
                            val res = try {
                                // ★ 重试同样走全进程在飞信号量：少这一处会让「主池 + 弹性区 + 重试」
                                //   三路并发叠加，正是 OOM 的成因之一
                                inflightLimiter.withPermit {
                                    // 重试区间按起始偏移选源：与首次下载落在同一个源上
                                    val src = sourceOf(m.start)
                                    downloader.downloadChunk(
                                        taskId = id, url = src.url, start = m.start, end = m.end,
                                        partFile = m.file, headers = src.headers,
                                        chunkKey = diag.start.toString(),
                                        preempt = diag.preempt,
                                        contentDigest = retryDigest
                                    ) { bytes ->
                                        speedLimiter.awaitAllow(bytes)
                                        diag.bytes.addAndGet(bytes)   // 采样：供看门狗算瞬时速度
                                        // ★ 钳制到 total：任何竞态都不可能让显示超过总大小
                                        val new = minOf(downloaded.addAndGet(bytes), total)
                                        if (!isTaskActive()) return@downloadChunk
                                        dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, new, total)
                                        notifyProgress(id, task.fileName, new, total)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                ChunkResult.FAILED
                            } finally {
                                inflightChunks.remove(diagKey)
                            }
                            if (res == ChunkResult.OK && retryDigest != null) {
                                partDigests[m.file.name] = retryDigest.digest().toHexDigest()
                            }
                            // 抢占后的结果（失败区间重试）
                            if (diag.preemptCount > 0) {
                                DownloadDebugLog.record(
                                    id, "抢占结果",
                                    "分片=$diagKey worker#$retryWorkerIndex 结果=${res.name} " +
                                        // ★「本轮已收」= 这一轮 pass 从网络收到的字节，**不含**磁盘上已有的续传前缀；
                                    //   所以「已收=0B 结果=OK」表示这一片早就在磁盘上齐了，不是误判
                                    "本轮已收=${diagSize(diag.bytes.get())}/${diagSize(diag.size)} " +
                                        "用时=${diag.elapsedMs / 1000}s 共抢占${diag.preemptCount}次"
                                )
                            }
                            retryResults[pos] = res
                            if (res != ChunkResult.OK) {
                                failReason.compareAndSet(
                                    null,
                                    AppStrings.get(R.string.ed_range_retry_failed, m.start, m.end)
                                )
                            }
                        }
                    }
                }
                retryWorkers.awaitAll()
                retryResults.all { it == ChunkResult.OK }
            }
            if (retryOk) {
                Log.d(TAG, "runTask: id=$id 重试补齐所有区间，开始合并")
                finishDownload(id, chunkDir, finalChunkFiles(chunkDir, mainPoolCount), task.fileName, total)
                return
            }
            // 重试仍失败：回退单流
            Log.w(TAG, "runTask: id=$id 分片重试失败，回退单流整文件下载")
            singleStreamFallback(id, task, headers, total, chunkDir, failReason)
            return
        }
        Log.d(TAG, "runTask: id=$id 所有区间完成，开始合并")
        finishDownload(id, chunkDir, finalChunkFiles(chunkDir, mainPoolCount), task.fileName, total)
    }

    /** 最终合并文件列表：主池 part_0..part_{n-1}（连续前半段）+ 弹性区 seg_{start}_{end} 按 start 排序（后半段） */
    private fun finalChunkFiles(chunkDir: File, mainPoolCount: Int): List<File> {
        val mainFiles = (0 until mainPoolCount).map { File(chunkDir, "part_$it") }
        val elasticFiles = chunkDir.listFiles { f ->
            f.name.startsWith("seg_") && f.name.endsWith(".part")
        }?.sortedBy { it.name.removePrefix("seg_").substringBefore('_').toLong() }
            ?: emptyList()
        return mainFiles + elasticFiles
    }

    /**
     * 回退：单条整文件流下载（服务器忽略 Range 时）。
     * 写入**独立**的 full_single.bin（从 0 开始），不复用 part_0，避免与已下分片错位/重复。
     */
    private suspend fun singleStreamFallback(
        id: Long,
        task: DownloadTaskEntity,
        headers: Map<String, String>,
        total: Long,
        chunkDir: File,
        failReason: java.util.concurrent.atomic.AtomicReference<String?>
    ) {
        val fullFile = File(chunkDir, "full_single.bin").apply { delete() } // 全新整文件，从 0 开始
        val fullDownloaded = AtomicLong(0)
        val fullLastAt = AtomicLong(0L)
        val ok = downloader.downloadFull(id, task.url, fullFile, headers, total) { bytes ->
            speedLimiter.awaitAllow(bytes)
            // ★ 钳制到 total：任何竞态都不可能让显示超过总大小
            val new = minOf(fullDownloaded.addAndGet(bytes), total)
            if (!isTaskActive()) return@downloadFull
            persistProgressIfDue(id, new, total, force = false, lastAt = fullLastAt)
            notifyProgress(id, task.fileName, new, total)
        }
        if (!ok) throw IllegalStateException(
            failReason.get() ?: AppStrings.get(R.string.ed_all_chunks_failed)
        )
        finishDownload(id, chunkDir, listOf(fullFile), task.fileName, total)
    }

    /** 流式降级下载：总大小未知时单分片开放区间下载（Range: bytes=from-），读到 EOF */
    private suspend fun streamDownload(id: Long, task: DownloadTaskEntity, headers: Map<String, String>) {
        if (!isTaskActive()) return
        dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, task.downloadedSize, 0)
        if (!isTaskActive()) return
        _stats.update { it + (id to DownloadStats(0L, -1L, 1)) }
        val chunkDir = chunkDirOf(id).apply { mkdirs() }
        val partFile = File(chunkDir, "part_0")
        val downloaded = AtomicLong(partFile.length())
        val streamLastAt = AtomicLong(0L)
        val ok = downloader.downloadChunk(
            taskId = id,
            url = task.url,
            start = 0,
            end = Long.MAX_VALUE,
            partFile = partFile,
            headers = headers
        ) { bytes ->
            speedLimiter.awaitAllow(bytes)
            val new = downloaded.addAndGet(bytes)
            if (!isTaskActive()) return@downloadChunk
            // 大小未知：只更新已下载量（total=0 表示未知）
            persistProgressIfDue(id, new, 0, force = false, lastAt = streamLastAt)
            // 前台通知进度（2 秒节流，total 未知时仅更新标题）
            notifyProgress(id, task.fileName, new, 0)
        }
        if (ok != ChunkResult.OK) {
            // Range 被 CDN 拒绝（416/403）或忽略（200 整文件）：回退为无 Range 完整 GET
            Log.w(TAG, "streamDownload: id=$id Range 失败，回退完整 GET 下载")
            downloaded.set(0)
            dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, 0, 0)
            val ok2 = downloader.downloadFull(
                taskId = id,
                url = task.url,
                partFile = partFile,
                headers = headers
            ) { bytes ->
                speedLimiter.awaitAllow(bytes)
                val new = downloaded.addAndGet(bytes)
                if (!isTaskActive()) return@downloadFull
                persistProgressIfDue(id, new, 0, force = false, lastAt = streamLastAt)
            }
            if (!ok2) throw IllegalStateException(AppStrings.get(R.string.ed_download_range_and_full_failed))
        }
        if (!isTaskActive()) return
        // ★ 总大小未知的流式下载：落盘字节数就是真实大小。回写 totalSize 再收尾，
        //   否则完成态会显示「0 B」，分组进度也永远没有分母 —— 表现就是整组看不到进度。
        val actualSize = partFile.length()
        dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, actualSize, actualSize)
        // verifySize=false：这里的 total 是「落盘后的实际字节数」，不是服务器声明的总大小，
        // 照常校验 written != total 会恒成立（见 PR 审核 B4）
        finishDownload(id, chunkDir, listOf(partFile), task.fileName, actualSize, verifySize = false)
    }

    /** HLS（m3u8 转码流，如 UC play）下载：拉取分片合并 → 保存 → 完成回调 */
    private suspend fun hlsDownload(id: Long, task: DownloadTaskEntity, headers: Map<String, String>) {
        if (!isTaskActive()) return
        _stats.update { it + (id to DownloadStats(0L, -1L, 1)) }
        val hlsFile = File(context.cacheDir, "hls_$id")
        hlsFile.delete()
        val downloaded = AtomicLong(0)
        val hlsLastAt = AtomicLong(0L)
        val ok = HlsDownloader.download(task.url, headers, hlsFile) { bytes ->
            speedLimiter.awaitAllow(bytes)
            val new = downloaded.addAndGet(bytes)
            persistProgressIfDue(id, new, 0, force = false, lastAt = hlsLastAt)
            notifyProgress(id, task.fileName, new, 0)
        }
        if (!isTaskActive()) return
        if (!ok) {
            hlsFile.delete()
            throw IllegalStateException(AppStrings.get(R.string.ed_hls_download_failed))
        }
        // Android 9- 保存前检查存储权限（动态申请，授权后继续；无权限则报错提示）
        if (!storagePermissionProvider()) {
            hlsFile.delete()
            throw IllegalStateException(AppStrings.get(R.string.ed_no_storage_permission))
        }
        val savedPath = withContext(Dispatchers.IO) {
            DownloadSaver.save(context, task.fileName, hlsFile, saveDirProvider())
        }
            ?: throw IllegalStateException(AppStrings.get(R.string.ed_save_to_download_dir_failed))
        // HLS 同样拿不到总大小：用落盘文件长度回写，否则完成态一直显示 0 B（与流式下载同一口径）
        val hlsTotal = hlsFile.length()
        dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, hlsTotal, hlsTotal)
        completeWithAvg(id, savedPath, hlsTotal)
        Log.d(TAG, "hlsDownload: id=$id 下载完成 savedPath=$savedPath size=${hlsFile.length()}")
        // 终态通知：完成后流体云先显示「下载完成」胶囊，随后转为可划掉的普通通知
        DownloadService.notifyResult(
            context, id, task.fileName, success = true, promote = showSpeedProvider()
        )
        taskCallbacks.remove(id)?.let { cb -> runCatching { cb() } }
        _stats.update { it - id }
        hlsFile.delete()
    }

    /**
     * DASH 分轨合轨下载（哔哩哔哩高清）：视频轨 + 音轨各自下载 → 合轨（DashMuxer）→ 保存 → 完成回调。
     *
     * ★ 为什么不用分片下载：合轨要求两轨都是完整文件，分片只会再叠一层临时文件、放大峰值占用与
     *   失败面；这两条轨道通常几十 MB，单连接流式下载足够。
     * ★ 全程只在 cache 下的临时目录里操作，**合轨成功且保存成功后**才清理；任何一步失败都抛错，
     *   由上层落成「带原因的失败任务」，绝不把半个文件当成品留在下载目录。
     */
    private suspend fun dashMergeDownload(id: Long, task: DownloadTaskEntity, headers: Map<String, String>) {
        if (!isTaskActive()) return
        _stats.update { it + (id to DownloadStats(0L, -1L, 1)) }
        val workDir = File(context.cacheDir, "dash_$id")
        workDir.deleteRecursively()
        if (!workDir.mkdirs()) throw IllegalStateException(AppStrings.get(R.string.ed_create_merge_temp_dir_failed))
        val videoFile = File(workDir, "video.m4s")
        val audioFile = File(workDir, "audio.m4s")
        val mergedFile = File(workDir, "merged.mp4")
        val progress = AtomicLong(0L)
        val lastAt = AtomicLong(0L)
        // ★ 两轨 Content-Length 累加作为任务总大小（2026-10-18：此前恒 0，进度条/速度都不显示）
        val totalBytes = AtomicLong(0L)
        val streamRecorder = SpeedRecorder()
        try {
            // 重启恢复时内存里没有音轨头，回查数据库（与主请求头同样的加密存储）
            val audioHeaders = taskMergeAudioHeaders[id] ?: loadPersistedMergeAudioHeaders(id)
            streamUrlToFile(task.url, headers, videoFile, id, task.fileName, progress, lastAt, totalBytes, streamRecorder)
            streamUrlToFile(task.mergeAudioUrl, audioHeaders, audioFile, id, task.fileName, progress, lastAt, totalBytes, streamRecorder)
            // ★ 合轨阶段上报「合并中 n%」：两轨下完进度条已经 100%，合轨还要逐样本重封装（几十秒），
            //   不报进度会停在 100% 像卡死。进度只走内存态 stats、不写 DB —— 进程被杀时合轨本就中断。
            var mergeLastPercent = -1
            var mergeLastAtMs = 0L
            fun reportDashMergeProgress(percent: Int) {
                val now = System.currentTimeMillis()
                if (percent == mergeLastPercent && now - mergeLastAtMs < mergeReportIntervalMs) return
                mergeLastPercent = percent
                mergeLastAtMs = now
                _stats.update { it + (id to DownloadStats(mergePercent = percent)) }
                // 诊断日志：回调很密，按 10% 采样（高频日志必须降频，见 DiagnosticLog 的限流说明）
                if (percent % 10 == 0) {
                    DiagnosticLog.log(
                        DiagnosticLog.DOWNLOAD, "merge_progress", taskId = id, status = "merging",
                        summary = "percent=$percent%"
                    )
                    DownloadDebugLog.record(id, "合并进度", "$percent%")
                }
                // 通知沿用下载中那条 2 秒节流（回调很密，别把系统通知刷爆）
                if (now - lastNotifyTs.get() >= notifyThrottleMs) {
                    lastNotifyTs.set(now)
                    DownloadService.update(context, task.fileName, percent, DownloadService.MERGE_TEXT, showSpeedProvider())
                }
            }
            // 同步合轨是 IO 密集（逐样本重封装），切 IO 线程跑，避免占满 Default 下载协程（同 finishDownload 的处理）
            reportDashMergeProgress(0)
            val muxOk = withContext(Dispatchers.IO) {
                DashMuxer.mux(videoFile, audioFile, mergedFile) { reportDashMergeProgress(it) }
            }
            if (!muxOk) {
                // 两轨都已下完，合轨失败是确定性的（编码/mime 不受支持、轨道不配套），
                // 重试等于整个文件重下一遍，直接落失败并保留原因
                throw NonRetryableDownloadException(AppStrings.get(R.string.ed_dash_mux_failed))
            }
            // Android 9- 保存前检查存储权限（动态申请，授权后继续；无权限则报错提示）
            if (!storagePermissionProvider()) {
                throw IllegalStateException(AppStrings.get(R.string.ed_no_storage_permission))
            }
            val savedPath = withContext(Dispatchers.IO) {
                DownloadSaver.save(context, task.fileName, mergedFile, saveDirProvider())
            } ?: throw IllegalStateException(AppStrings.get(R.string.ed_save_to_download_dir_failed))
            val total = mergedFile.length()
            completeWithAvg(id, savedPath, total)
            Log.d(TAG, "dashMergeDownload: id=$id 合轨完成 savedPath=$savedPath size=$total")
            DownloadService.notifyResult(
                context, id, task.fileName, success = true, promote = showSpeedProvider()
            )
            taskCallbacks.remove(id)?.let { cb -> runCatching { cb() } }
            _stats.update { it - id }
        } finally {
            // 成功、失败、取消一律清临时文件：几份完整轨道占的空间很可观
            workDir.deleteRecursively()
        }
    }

    /**
     * 仅下载音频：下完整段视频 → 抽出音轨写成 `.m4a`（见 [AudioExtractor]）→ 保存 → 完成回调。
     *
     * ★ 为什么必须下整段视频：单文件平台（抖音/快手/小红书/微博）只下发**一条整段直链**，
     *   音频样本在 mp4 里与视频样本交错存放，没有「只取音频」的请求方式；真要少下流量，只能靠
     *   平台自己给出独立音轨（哔哩哔哩 DASH 那种由解析层直接下音轨，不走这个任务）。
     * ★ 为什么产物统一 `.m4a`：[MediaMuxer] 只能写 MP4 容器，写不出 mp3；AAC 码流原样搬运，
     *   音质与视频里的完全一致，且手机、电脑播放器都认这个后缀。
     * ★ 与 [dashMergeDownload] 同样的取舍：**单连接流式下载**（不切片）、全程只在 cache 临时目录
     *   操作、成功保存后才清理；任何一步失败都抛错，由上层落成带原因的失败任务，绝不把半个文件
     *   当成品留在下载目录。
     */
    private suspend fun audioOnlyDownload(id: Long, task: DownloadTaskEntity, headers: Map<String, String>) {
        if (!isTaskActive()) return
        _stats.update { it + (id to DownloadStats(0L, -1L, 1)) }
        val workDir = File(context.cacheDir, "audio_$id")
        workDir.deleteRecursively()
        if (!workDir.mkdirs()) throw IllegalStateException(AppStrings.get(R.string.ed_create_audio_temp_dir_failed))
        val source = File(workDir, "source")
        val audioFile = File(workDir, "audio.m4a")
        val progress = AtomicLong(0L)
        val lastAt = AtomicLong(0L)
        val totalBytes = AtomicLong(0L)
        val streamRecorder = SpeedRecorder()
        try {
            if (task.url.contains(".m3u8", true) || task.url.contains(".m3u", true)) {
                // HLS（AcFun）：先把分片合成一个临时文件，再从它里面抽音轨
                val downloaded = AtomicLong(0L)
                val hlsLastAt = AtomicLong(0L)
                val hlsOk = HlsDownloader.download(task.url, headers, source) { bytes ->
                    speedLimiter.awaitAllow(bytes)
                    val new = downloaded.addAndGet(bytes)
                    persistProgressIfDue(id, new, 0, force = false, lastAt = hlsLastAt)
                    notifyProgress(id, task.fileName, new, 0)
                }
                if (!hlsOk) throw IllegalStateException(AppStrings.get(R.string.ed_hls_download_failed_audio))
            } else {
                streamUrlToFile(task.url, headers, source, id, task.fileName, progress, lastAt, totalBytes, streamRecorder)
            }
            // 抽取阶段单独报状态：此时下载进度已经是 100%，不说明的话用户看到的就是「下完了却不动」
            val extractLastAt = AtomicLong(0L)
            val extractOk = withContext(Dispatchers.IO) {
                AudioExtractor.extract(source, audioFile) { percent ->
                    val now = System.currentTimeMillis()
                    if (now - extractLastAt.get() >= notifyThrottleMs) {
                        extractLastAt.set(now)
                        DownloadService.update(
                            context, task.fileName, percent, DownloadService.AUDIO_TEXT, showSpeedProvider()
                        )
                    }
                }
            }
            if (!extractOk) {
                throw IllegalStateException(AppStrings.get(R.string.ed_no_audio_track))
            }
            // Android 9- 保存前检查存储权限（动态申请，授权后继续；无权限则报错提示）
            if (!storagePermissionProvider()) {
                throw IllegalStateException(AppStrings.get(R.string.ed_no_storage_permission))
            }
            val savedPath = withContext(Dispatchers.IO) {
                DownloadSaver.save(context, task.fileName, audioFile, saveDirProvider())
            } ?: throw IllegalStateException(AppStrings.get(R.string.ed_save_to_download_dir_failed))
            val total = audioFile.length()
            completeWithAvg(id, savedPath, total)
            Log.d(TAG, "audioOnlyDownload: id=$id 抽取完成 savedPath=$savedPath size=$total")
            DownloadService.notifyResult(
                context, id, task.fileName, success = true, promote = showSpeedProvider()
            )
            taskCallbacks.remove(id)?.let { cb -> runCatching { cb() } }
            _stats.update { it - id }
        } finally {
            // 成功、失败、取消一律清临时文件：源视频是完整文件，占的空间很可观
            workDir.deleteRecursively()
        }
    }

    /**
     * 动图（Live Photo）合成下载：静图 + 动图资源各自下载 → 合成一张「动态照片」→ 保存 → 完成回调。
     *
     * ★ 默认产物是**一个 `.jpg`**，内部是 Motion Photo 单文件（静图 + 尾部追加 MP4 + XMP）。
     *   iQOO Neo9S Pro+ 则保存为 JPG + MP4 双文件，两种结构均见 [MotionPhotoWriter]。
     * ★ 动图资源不是 mp4 时（微博的动图是 `.mov`）先 [DashMuxer.remuxToMp4] 换封装 —— 不重编码。
     * ★ 与 [dashMergeDownload] 同样的取舍：**单连接流式下载**（两段都不切片），全程只在 cache
     *   临时目录里操作、成功保存后才清理；任何一步失败都抛错，由上层落成带原因的失败任务，
     *   绝不把半个文件当成品留在下载目录。
     */
    private suspend fun motionPhotoDownload(id: Long, task: DownloadTaskEntity, headers: Map<String, String>) {
        if (!isTaskActive()) return
        _stats.update { it + (id to DownloadStats(0L, -1L, 1)) }
        val workDir = File(context.cacheDir, "motion_$id")
        workDir.deleteRecursively()
        if (!workDir.mkdirs()) throw IllegalStateException(AppStrings.get(R.string.ed_create_motion_temp_dir_failed))
        val stillFile = File(workDir, "still.img")
        val motionFile = File(workDir, "motion.bin")
        val remuxedFile = File(workDir, "motion.mp4")
        val mergedFile = File(workDir, "motion_photo.jpg")
        val vivoImageFile = File(workDir, "vivo_photo.jpg")
        val vivoVideoFile = File(workDir, "vivo_video.mp4")
        val progress = AtomicLong(0L)
        val lastAt = AtomicLong(0L)
        // 静图与动图两段的 Content-Length 累加作为任务总大小（与 DASH 合轨同一口径）
        val totalBytes = AtomicLong(0L)
        val streamRecorder = SpeedRecorder()
        try {
            streamUrlToFile(task.url, headers, stillFile, id, task.fileName, progress, lastAt, totalBytes, streamRecorder)
            streamUrlToFile(task.motionUrl, headers, motionFile, id, task.fileName, progress, lastAt, totalBytes, streamRecorder)
            // 动图资源在容器里声明为 video/mp4：微博给的是 .mov，先换封装；换封装失败则退回原文件再试
            val video = if (DashMuxer.remuxToMp4(motionFile, remuxedFile)) remuxedFile else motionFile
            val vivoPair = MotionPhotoWriter.usesVivoPairFormat()
            val done = if (vivoPair) {
                MotionPhotoWriter.writeVivoPair(stillFile, video, vivoImageFile, vivoVideoFile)
            } else {
                MotionPhotoWriter.write(stillFile, video, mergedFile)
            }
            if (!done) throw IllegalStateException(AppStrings.get(R.string.ed_motion_photo_failed))
            // Android 9- 保存前检查存储权限（与其它路径一致）
            if (!storagePermissionProvider()) {
                throw IllegalStateException(AppStrings.get(R.string.ed_no_storage_permission))
            }
            val savedPath: String
            val total: Long
            if (vivoPair) {
                val (imageName, videoName) = pairedMotionNames(task.fileName)
                val pair = withContext(Dispatchers.IO) {
                    DownloadSaver.savePair(
                        context,
                        imageName,
                        vivoImageFile,
                        videoName,
                        vivoVideoFile,
                        saveDirProvider()
                    )
                } ?: throw IllegalStateException(AppStrings.get(R.string.ed_save_to_download_dir_failed))
                savedPath = "${pair.first}\n${pair.second}"
                total = vivoImageFile.length() + vivoVideoFile.length()
            } else {
                savedPath = withContext(Dispatchers.IO) {
                    DownloadSaver.save(context, task.fileName, mergedFile, saveDirProvider())
                } ?: throw IllegalStateException(AppStrings.get(R.string.ed_save_to_download_dir_failed))
                total = mergedFile.length()
            }
            completeWithAvg(id, savedPath, total)
            Log.d(TAG, "motionPhotoDownload: id=$id 动图合成完成 savedPath=$savedPath size=$total")
            DownloadService.notifyResult(
                context, id, task.fileName, success = true, promote = showSpeedProvider()
            )
            taskCallbacks.remove(id)?.let { cb -> runCatching { cb() } }
            _stats.update { it - id }
        } finally {
            // 成功、失败、取消一律清临时文件
            workDir.deleteRecursively()
        }
    }

    private fun pairedMotionNames(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val stamp = System.currentTimeMillis()
        return "${base}_$stamp.jpg" to "${base}_${stamp}.mp4"
    }

    /**
     * 把整段响应流式写入文件，并按写入量上报进度（DASH 合轨的两条轨道、动图合成的静图与动图各调一次）。
     *
     * ★ 断点续传（2026-10-18）：B 站 CDN 中途断流（unexpected end of stream）时，
     *   此前整个 DASH 任务重跑（workDir 清空、两轨重下），浪费流量且看着像卡住。
     *   现在断流后带 `Range: bytes=<已写>-` 从断点继续写，最多重试 [MAX_STREAM_RETRIES] 次；
     *   超过或服务器不支持 Range（返回 200 全量）才抛错交给上层整任务重跑兜底。
     *
     * ★ 进度上报：此前 total 恒传 0，DB 里 totalSize=0 → 下载页进度条永远 0%、
     *   `_stats` 从不更新 → 速度恒 0，界面看起来像「下载不动」，即使数据在下。
     *   现在从响应头读 Content-Length 累加为 [totalBytes]（两轨之和），速度走 [SpeedRecorder] 采样，
     *   UI/通知都能看到真实速度与百分比。
     *
     * 任务被取消/暂停时直接抛 [CancellationException] 结束下载（临时目录由调用方 finally 清理）。
     */
    private suspend fun streamUrlToFile(
        url: String,
        headers: Map<String, String>,
        target: File,
        id: Long,
        fileName: String,
        progress: AtomicLong,
        lastAt: AtomicLong,
        totalBytes: AtomicLong,
        speedRecorder: SpeedRecorder
    ) = withContext(Dispatchers.IO) {
        var attempt = 0
        while (true) {
            // 已写字节作为断点：从头下载不带 Range；续传才带，服务器应回 206
            val offset = target.length()
            val headerBuilder = okhttp3.Headers.Builder()
            headers.forEach { (name, value) -> if (value.isNotBlank()) headerBuilder.add(name, value) }
            if (offset > 0) headerBuilder.add("Range", "bytes=$offset-")
            val request = Request.Builder().url(url).headers(headerBuilder.build()).build()
            try {
                HttpClients.downloadClient().newCall(request).execute().use { response ->
                    // 续传时服务器若忽略 Range 返回 200 全量，append 会重复写入 → 视为不支持续传，抛错兜底
                    if (offset > 0 && response.code != 206) {
                        throw IllegalStateException(
                            AppStrings.get(
                                R.string.ed_audio_track_resume_failed,
                                response.code,
                                LogRedactor.url(url)
                            )
                        )
                    }
                    if (!response.isSuccessful) {
                        throw IllegalStateException(
                            AppStrings.get(R.string.ed_audio_track_download_failed, response.code, LogRedactor.url(url))
                        )
                    }
                    val body = response.body ?: throw IllegalStateException(AppStrings.get(R.string.ed_audio_track_empty))
                    // 只有从头下载（offset==0）才把本轨完整长度累加进总大小；续传的 Content-Length 只是剩余部分
                    val declared = body.contentLength()
                    if (offset == 0L && declared > 0) totalBytes.addAndGet(declared)
                    DiagnosticLog.log(
                        DiagnosticLog.DOWNLOAD, "stream_start", taskId = id, status = "downloading",
                        summary = "code=${response.code} 断点=${diagSize(offset)} " +
                            "本轨长度=${if (declared > 0) diagSize(declared) else "未知"} " +
                            "累计=${diagSize(totalBytes.get())} url=${LogRedactor.url(url)}"
                    )
                    body.byteStream().use { input ->
                        // append = 断点续传时从文件末尾接着写（offset>0）；从头下载正常覆盖
                        FileOutputStream(target, offset > 0).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (!isTaskActive()) throw CancellationException("任务已取消")
                                val read = input.read(buffer)
                                if (read <= 0) break
                                speedLimiter.awaitAllow(read.toLong())
                                out.write(buffer, 0, read)
                                val new = progress.addAndGet(read.toLong())
                                val total = totalBytes.get()
                                // 速度采样进 _stats：UI 与通知栏都能显示实时速度（此前恒 0，看着像卡死）
                                speedRecorder.onBytes(new)?.let { speed ->
                                    val remain = if (speed > 0 && total > 0) (total - new) * 1000 / speed else -1L
                                    _stats.update { it + (id to DownloadStats(speed, remain, 1)) }
                                }
                                persistProgressIfDue(id, new, total, force = false, lastAt = lastAt)
                                notifyProgress(id, fileName, new, total)
                            }
                        }
                    }
                    DiagnosticLog.log(
                        DiagnosticLog.DOWNLOAD, "stream_finish", taskId = id, status = "downloading",
                        summary = "本轨完成=${diagSize(target.length())} 累计=${diagSize(progress.get())} url=${LogRedactor.url(url)}"
                    )
                }
                return@withContext
            } catch (e: IOException) {
                attempt++
                if (attempt >= MAX_STREAM_RETRIES || !isTaskActive()) throw e
                DiagnosticLog.warn(
                    DiagnosticLog.DOWNLOAD, "stream_retry",
                    "task=$id | 断流续传 $attempt/$MAX_STREAM_RETRIES：${e.message} 已写=${diagSize(target.length())}"
                )
                DownloadDebugLog.record(id, "断流续传", "第 $attempt/$MAX_STREAM_RETRIES 次：${e.message}")
                delay(1200L * attempt)
            }
        }
    }

    /** 从库里读回合轨任务的音轨请求头（重启恢复用）；解不开就返回空表并**保留原值** */
    private suspend fun loadPersistedMergeAudioHeaders(id: Long): Map<String, String> =
        withContext(Dispatchers.IO) {
            val stored = dao.get(id)?.mergeAudioHeadersJson.orEmpty()
            if (stored.isBlank()) return@withContext emptyMap()
            runCatching {
                val json = JSONObject(credentialCipher.decrypt(stored, "download.mergeAudioHeaders"))
                buildMap {
                    json.keys().asSequence().forEach { key ->
                        json.optString(key).takeIf { it.isNotBlank() }?.let { put(key, it) }
                    }
                }
            }.getOrElse {
                Log.w(TAG, "loadPersistedMergeAudioHeaders: id=$id 音轨请求头解密失败，保留原值：${it.message}")
                emptyMap()
            }
        }

    /**
     * 百度 P2P 任务：按 1 MiB 原生分片下载，再把完整 part 交给通用合并/保存流程。
     *
     * 并发上限固定 8：POP 节点的单文件承载能力没有 CDN 那样的公开阈值，
     * 8 路能明显缩短建连等待，又不会把节点打挂后触发整段回退。
     */
    private suspend fun p2pDownload(
        id: Long,
        task: DownloadTaskEntity,
        spec: BaiduP2pSpec,
        headers: Map<String, String>,
        /** true = 跳过 Seed 控制面，直接按同一套分片计划从 locatedownload 明文 CDN 续传。 */
        cdnOnly: Boolean = false
    ) {
        if (!isTaskActive()) return
        var useCdn = cdnOnly
        val total = spec.fileSize
        if (total <= 0L) throw IllegalStateException("百度 P2P 文件大小非法：$total")
        val range = BaiduConstants.P2P_RANGE_SIZE.toLong()
        val totalRanges = ((total + range - 1) / range).toInt()
        // 并发数可由设置页覆盖；仍受平台线程数与总片数约束。
        val configuredWorkers = settings.baiduP2pWorkers.coerceAtLeast(1)
        val workers = min(
            threadProvider(task.platform).coerceAtLeast(1),
            configuredWorkers
        ).coerceAtMost(totalRanges).coerceAtLeast(1)
        val rawChunk = (total + workers - 1) / workers
        val chunkSize = ((rawChunk + range - 1) / range) * range
        val chunkCount = ((total + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        val actualWorkers = min(workers, chunkCount)
        val chunkDir = chunkDirOf(id).apply { mkdirs() }
        val plan = "p2p chunks=$chunkCount total=$total fgid=${spec.fgid.take(16)}"
        val planFile = File(chunkDir, "plan.txt")
        if (planFile.exists() && planFile.readText() != plan) {
            Log.w(TAG, "p2pDownload: id=$id P2P 分片计划变化，清空旧 part")
            chunkDir.deleteRecursively()
            chunkDir.mkdirs()
            // 旧分片已作废：失败计数与「CDN 续传」判定一并复位。
            p2pResumeFailures.remove(id)
            useCdn = false
        }
        planFile.writeText(plan)

        val parts = (0 until chunkCount).map { i ->
            val start = i.toLong() * chunkSize
            val end = minOf(start + chunkSize, total) - 1
            val expected = end - start + 1
            File(chunkDir, "part_$i").also { part ->
                val length = part.length()
                if (length > expected) {
                    java.io.RandomAccessFile(part, "rw").use { it.setLength(expected) }
                } else if (length < expected && length % range != 0L) {
                    // 只可能是上次进程死在 append 中间；完整 1 MiB 块之前的数据才可信。
                    java.io.RandomAccessFile(part, "rw").use { it.setLength(length - length % range) }
                }
            }
        }
        val partDigests = ConcurrentHashMap<String, String>()
        taskPartDigests[id] = partDigests
        val downloaded = AtomicLong(0L)
        parts.forEachIndexed { i, part ->
            val start = i.toLong() * chunkSize
            val end = minOf(start + chunkSize, total) - 1
            downloaded.addAndGet(part.length().coerceIn(0L, end - start + 1))
        }
        val initial = minOf(downloaded.get(), total)
        downloaded.set(initial)
        dao.updateProgress(id, DownloadTaskEntity.STATUS_DOWNLOADING, initial, total)
        _stats.update { it + (id to DownloadStats(0L, -1L, actualWorkers)) }
        val lastPersistAt = AtomicLong(0L)
        val speedRecorder = SpeedRecorder()
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "baidu_p2p_plan", taskId = id, status = "downloading", size = total,
            summary = "workers=$actualWorkers chunkSize=$chunkSize chunks=$chunkCount 已有=$initial"
        )

        val downloaderP2p = BaiduP2pDownloader(
            slowNodeWindowMillis = settings.baiduP2pSlowSeconds * 1000L,
            slowNodeMinBytesPerSecond = settings.baiduP2pSlowKbps * 1024L,
            slowNodeMinRemainBytes = settings.baiduP2pMinRemainKb * 1024L
        )
        val cookie = headers.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value
            .orEmpty()
        val session = if (useCdn) {
            Log.w(TAG, "p2pDownload: id=$id 跳过 Seed，改用 CDN 按原分片计划续传")
            null
        } else {
            // ★ 不能在这里清失败计数：计数按「连续失败」跨 runTaskWithRetry 的重试累计，
            //   否则每次准备成功都把计数清零，永远到不了切换 CDN 的阈值。
            downloaderP2p.prepare(spec, cookie)
        }
        val onProgress: suspend (Long) -> Unit = { delta ->
            speedLimiter.awaitAllow(delta)
            val new = minOf(downloaded.addAndGet(delta), total)
            val speed = speedRecorder.onBytes(new)
            if (speed != null) {
                val remain = if (speed > 0L) (total - new) * 1000 / speed else -1L
                _stats.update {
                    it + (id to DownloadStats(speed, remain, actualWorkers))
                }
            }
            persistProgressIfDue(id, new, total, force = false, lastAt = lastPersistAt)
            notifyProgress(id, task.fileName, new, total)
        }
        coroutineScope {
            parts.mapIndexed { index, part ->
                async(DownloadManager.chunkIoDispatcher) {
                    val start = index.toLong() * chunkSize
                    val end = minOf(start + chunkSize, total) - 1
                    if (session != null) {
                        downloaderP2p.downloadRange(
                            spec = spec,
                            session = session,
                            start = start,
                            endInclusive = end,
                            partFile = part,
                            onBytes = onProgress
                        )
                    } else {
                        downloaderP2p.downloadCdnRange(
                            spec = spec,
                            cookie = cookie,
                            start = start,
                            endInclusive = end,
                            partFile = part,
                            onBytes = onProgress
                        )
                    }
                }
            }.awaitAll()
        }
        if (!isTaskActive()) return
        parts.forEachIndexed { index, part ->
            val start = index.toLong() * chunkSize
            val end = minOf(start + chunkSize, total) - 1
            val expected = end - start + 1
            if (part.length() != expected) {
                throw IllegalStateException(
                    AppStrings.get(
                        R.string.ed_baidu_p2p_chunk_size,
                        index + 1,
                        chunkCount,
                        expected,
                        part.length()
                    )
                )
            }
        }
        persistProgressIfDue(id, total, total, force = true, lastAt = lastPersistAt)
        finishDownload(id, chunkDir, parts, task.fileName, total)
    }

    /**
     * 分片流式合并 → **直接写入最终保存位置** → 完成后清空分片目录。
     *
     * ★ 旧实现先合并到私有缓存 `merged_$id` 再复制到公共目录，峰值占用 3 份
     *   （分片 + 合并副本 + 公共副本），6GB 级文件即便预留 2.4 倍空间也会 ENOSPC；
     *   现改为边合并边删分片（见 [ChunkDownloader.mergeChunksToStream]），峰值 ≈ 1 份。
     * ★ 完整性校验：分片非空 + 写入字节 == total，任一不符即 abort 半成品并抛错，绝不保存损坏文件。
     * ★ 失败/取消一律 abort：MediaStore 的 IS_PENDING 半成品在「下载」里看不见，却真实占空间。
     */
    private suspend fun finishDownload(
        id: Long,
        chunkDir: File,
        chunkFiles: List<File>,
        fileName: String,
        total: Long,
        /**
         * 是否用 [total] 做「合并后字节数」一致性校验。
         *
         * ★ 必须为 false 的场景：总大小**未知**的流式下载 —— 那里传进来的 total 是「落盘后的实际字节数」，
         *   而合并写出的字节数必然等于它，`written != total` 恒不成立，等于把这道防损坏检查废掉。
         *   分片下载 / 单流回退这类「服务器给过大小」的路径保持默认 true。
         */
        verifySize: Boolean = true
    ) {
        if (!isTaskActive()) return
        // 分片级校验：下载时记录的分片摘要（合并时逐片重算比对；流式/单流/HLS 路径没有记录，跳过校验）
        val expectedDigests = taskPartDigests[id].orEmpty()
        // 1) 分片完整性
        for (part in chunkFiles) {
            if (!part.exists() || part.length() <= 0) {
                Log.e(TAG, "finishDownload: id=$id 分片缺失/为空 $part")
                throw IllegalStateException(AppStrings.get(R.string.ed_chunk_missing))
            }
        }
        // 下载调试：合并顺序 + 完整性与大小校验（校验口径 = 每片非空 + 每片字节数之和，见下方 written == total）
        if (DownloadDebugLog.isEnabled()) {
            val orderText = chunkFiles.take(8).joinToString(",") { "${it.name}=${it.length()}B" } +
                if (chunkFiles.size > 8) "…共${chunkFiles.size}片" else ""
            DownloadDebugLog.record(
                id, "分片校验",
                "合并=${chunkFiles.size}片 非空=通过 摘要=已记录${expectedDigests.size}片（合并时逐片比对） 顺序=$orderText " +
                    "字节合计=${chunkFiles.sumOf { it.length() }} 预期=${if (total > 0) total else "未知"}"
            )
        }
        // 2) Android 9- 保存前检查存储权限（动态申请，授权后继续；无权限则报错提示）
        if (!storagePermissionProvider()) {
            throw IllegalStateException(AppStrings.get(R.string.ed_no_storage_permission))
        }
        // 3) 流式写入最终位置（自定义目录经 SAF；默认目录走 MediaStore/传统路径）
        // ★ 同步阻塞写入必须切 IO 线程：任务跑在 Dispatchers.Default（CPU 池），
        //   大文件写盘若占满 Default 线程会让整个下载器协程饿死（"100% 卡死保存不了"）
        // 合并阶段单独上报进度（界面/通知显示「合并中 n%」）：大文件合并要几十秒，
        // 一直停在 100% 不动会让用户以为卡死。进度只走内存态 stats、不写 DB ——
        // 进程被杀时合并本就中断，库里不需要再多一个会卡住的状态。
        val mergeTotal = if (total > 0) total else chunkFiles.sumOf { it.length() }
        var mergeLastPercent = -1
        var mergeLastAtMs = 0L
        fun reportMergeProgress(done: Long) {
            if (mergeTotal <= 0) return
            val percent = (done * 100 / mergeTotal).toInt().coerceIn(0, 100)
            val now = System.currentTimeMillis()
            if (percent == mergeLastPercent && now - mergeLastAtMs < mergeReportIntervalMs) return
            mergeLastPercent = percent
            mergeLastAtMs = now
            _stats.update { it + (id to DownloadStats(mergePercent = percent)) }
            // 诊断日志：合并回调很密，按 10% 采样（高频日志必须降频，见 DiagnosticLog 的限流说明）
            if (percent % 10 == 0) {
                DiagnosticLog.log(
                    DiagnosticLog.DOWNLOAD, "merge_progress", taskId = id, status = "merging",
                    size = done, summary = "percent=$percent%"
                )
                DownloadDebugLog.record(id, "合并进度", "$percent% 已合并=$done/$mergeTotal")
            }
            // 通知沿用下载中那条 2 秒节流（合并回调很密，别把系统通知刷爆）
            if (now - lastNotifyTs.get() >= notifyThrottleMs) {
                lastNotifyTs.set(now)
                DownloadService.update(
                    context, fileName, percent, DownloadService.MERGE_TEXT, showSpeedProvider()
                )
            }
        }
        DiagnosticLog.log(
            DiagnosticLog.DOWNLOAD, "merge_start", taskId = id, status = "merging", size = mergeTotal,
            summary = "分片数=${chunkFiles.size} 目标=$fileName"
        )
        DownloadDebugLog.record(id, "开始合并", "分片数=${chunkFiles.size} 目标=$fileName 合计=$mergeTotal")
        reportMergeProgress(0L)
        // 全量 SHA-256（设置项，默认关）：合并这一遍本来就在读所有字节，顺带算掉即可，不额外读盘。
        // ★ 只在「下载调试」开着时才算：摘要只写进调试日志，调试关着算它没有任何去处（设置页也把该开关藏了）
        val fullShaEnabled = settings.downloadDebug && settings.fullFileSha256
        withContext(Dispatchers.IO) {
            // ★ 扩展名以真实文件头为准：微信等平台的格式参数常与真实字节不符（.jpg 实际是 PNG/WebP），
            //   保存前按魔数纠正，并把纠正后的名字回写数据库，界面上看到的才是能打开的文件名。
            val finalName = MediaTypeSniffer.correctImageName(chunkFiles.firstOrNull(), fileName)
            if (finalName != fileName) {
                runCatching { dao.updateFileName(id, finalName) }
                DownloadDebugLog.record(id, "扩展名纠正", "原名=$fileName → $finalName（按文件头）")
            }
            val dest = DownloadSaver.openDestination(context, finalName, saveDirProvider())
                ?: throw IllegalStateException(AppStrings.get(R.string.ed_create_target_failed))
            var committed = false
            try {
                val out = dest.open() ?: throw IllegalStateException(AppStrings.get(R.string.ed_open_target_failed))
                val fullDigest = if (fullShaEnabled) MessageDigest.getInstance("SHA-256") else null
                val sink = if (fullDigest != null) DigestOutputStream(out, fullDigest) else out
                val written = sink.use {
                    downloader.mergeChunksToStream(chunkFiles, it, ::reportMergeProgress) { part, hex ->
                        // ★ 分片级校验：重算该片摘要，与下载时记录的对不上 ⇒ 内容级损坏，拒绝保存
                        val expected = expectedDigests[part.name]
                        if (expected != null && expected != hex) {
                            Log.e(TAG, "finishDownload: id=$id 分片校验失败 ${part.name} 期望=$expected 实际=$hex")
                            DownloadDebugLog.record(
                                id, "分片校验失败",
                                "${part.name} 内容与下载时不一致（期望 $expected 实际 $hex）"
                            )
                            throw IllegalStateException(
                                AppStrings.get(R.string.ed_chunk_digest_failed, part.name)
                            )
                        }
                    }
                }
                if (fullDigest != null) {
                    DownloadDebugLog.record(
                        id, "全量校验",
                        "SHA-256=${fullDigest.digest().toHexDigest()} 共 $written 字节"
                    )
                }
                if (verifySize && total > 0 && written != total) {
                    DownloadDebugLog.record(
                        id, "校验失败",
                        "期望 $total 字节，实际 $written 字节（拒绝保存损坏文件）"
                    )
                    throw IllegalStateException(AppStrings.get(R.string.ed_size_check_failed, total, written))
                }
                dest.commit()
                committed = true
                // ★ 文件已 commit 落盘，后续记账必须不可取消：若此时点「暂停」，协程取消会让
                //   completeWithAvg 来不及写 savePath，任务停在 PAUSED 且库里没有本地文件路径 ——
                //   删除任务时无法连带删文件，重新下载同名文件就会多出一份（issue #245）。
                withContext(NonCancellable) {
                    completeWithAvg(id, dest.path, total)
                    Log.d(TAG, "finishDownload: id=$id 下载完成 savedPath=${dest.path} size=$total")
                    DiagnosticLog.log(
                        DiagnosticLog.DOWNLOAD, "task_complete", taskId = id, status = "completed", size = total,
                        summary = "合并完成 path=${dest.path} 分片数=${chunkFiles.size}"
                    )
                    // 终态通知：完成后流体云先显示「下载完成」胶囊，随后转为可划掉的普通通知
                    DownloadService.notifyResult(
                        context, id, fileName, success = true, promote = showSpeedProvider()
                    )
                    taskCallbacks.remove(id)?.let { cb ->
                        runCatching { cb() }
                    }
                    _stats.update { it - id }
                    chunkDir.deleteRecursively()
                    DownloadDebugLog.record(
                        id, "清理临时文件",
                        "分片已随合并边写边删；删除分片目录 ${chunkDir.name}（${chunkFiles.size} 片）"
                    )
                }
            } catch (e: Exception) {
                // 失败（含 ENOSPC）/取消：删掉半成品，否则残留数据会一直占空间，重试时空间只减不增。
                // ★ 已 commit 的文件是完整的，绝不能 abort（后续记账出错时也不该删用户文件）。
                if (!committed) {
                    dest.abort()
                    DownloadDebugLog.record(
                        id, "合并失败",
                        "${e.message ?: e.javaClass.simpleName}（已删除半成品，分片保留可重试）"
                    )
                }
                throw e
            }
        }
    }

    /**
     * 速度采样器：取近 [WINDOW_MS] 秒滑动窗口的平均速度，平滑多线程下载的速度波动。
     * 多线程并发下瞬时速率波动大，短窗口估算剩余时长会剧烈跳动；
     * 改用 5 秒窗口均值后，剩余时长更稳定可靠。
     */
    private class SpeedRecorder {
        private data class Sample(val timeMs: Long, val bytes: Long)

        private val samples = ArrayDeque<Sample>()
        private var lastEmit = 0L

        @Synchronized
        fun onBytes(total: Long): Long? {
            val now = System.currentTimeMillis()
            samples.addLast(Sample(now, total))
            // 剔除窗口外的旧样本，但始终保留至少 2 个（下载起步阶段窗口尚短）
            while (samples.size > 2 && now - samples.first().timeMs > WINDOW_MS) {
                samples.removeFirst()
            }
            // 250ms 发射一次，避免高频刷新 UI/通知
            if (now - lastEmit < 250) return null
            val first = samples.first()
            val elapsed = now - first.timeMs
            val speed = if (elapsed > 0) {
                ((total - first.bytes) * 1000 / elapsed).coerceAtLeast(0)
            } else 0L
            lastEmit = now
            return speed
        }

        private companion object {
            const val WINDOW_MS = 5000L
        }
    }

    /** 全局限速器（令牌桶）：所有任务合计不超过 speedLimitProvider 的字节/秒；0 = 不限速 */
    private inner class SpeedLimiter {
        @Volatile
        private var tokens = 0L
        @Volatile
        private var lastRefillNanos = System.nanoTime()

        @Synchronized
        private fun refill(limit: Long) {
            val now = System.nanoTime()
            val elapsedSec = ((now - lastRefillNanos).coerceAtLeast(0) / 1_000_000_000.0)
            lastRefillNanos = now
            tokens = minOf(limit, tokens + (elapsedSec * limit).toLong())
        }

        /** 消耗 bytes 字节额度；不足则挂起等待（限速生效） */
        suspend fun awaitAllow(bytes: Long) {
            val limit = speedLimitProvider().coerceAtLeast(0L)
            if (limit <= 0L) return
            while (true) {
                val waitMs = synchronized(this) {
                    refill(limit)
                    if (bytes <= tokens) {
                        tokens -= bytes
                        return
                    }
                    ((bytes - tokens) * 1000 / limit).coerceIn(1L, 200L)
                }
                // 锁外挂起等待，避免持锁阻塞其他任务
                delay(waitMs)
            }
        }
    }

    /** 下载临时文件缓存根目录：外部缓存（/storage/emulated/0/Android/data/com.yunx.app/cache），
     *  与最终保存目录解耦，系统可自动清理；外部存储不可用时回退内部缓存目录。 */
    private fun cacheBase(): File = context.externalCacheDir ?: context.cacheDir

    /** 分片临时文件目录：cacheBase()/download_tmp/$id */
    private fun chunkDirOf(id: Long): File = File(cacheBase(), "download_tmp/$id")

    /** 分片数规划（任务池模型）：分片数 = 线程数 × 8，远多于并发线程数。
     *  worker 循环领取盈余块，任一分片慢时其他线程继续领新片，根治"尾部并发塌缩"；
     *  保留 256KB 单片下限（小文件也能切出数倍于线程数的盈余片，同时避免过多小片）与 512 封顶。 */
    private fun chunkCountFor(total: Long, threads: Int): Int {
        if (total <= 0) return 1
        // ★ 单片下限 1MB → 256KB：1MB 会把小文件（如 33.7MB）的分片数夹到 ≈ 线程数，失去盈余；
        //   低单连接速率（如夸克 10KB/s）下每个 1MB 重片耗时约 100s，尾部极易空转。
        //   降到 256KB 后同样文件能切出 4~8 倍于线程数的片，工作窃取把尾部空转压到最后一个 256KB。
        //   大文件仍受 want / 512 封顶约束，单片自然变大，吞吐不受影响。
        val minChunkBytes = 256 * 1024L
        val bySize = when {
            total < 5 * 1024 * 1024 -> 1          // < 5MB 不分片
            total < 50 * 1024 * 1024 -> 8         // < 50MB
            total < 500 * 1024 * 1024 -> 32       // < 500MB
            else -> 64                            // ≥ 500MB 基础值
        }
        // 任务池：每线程平均领 8 片，天然抗慢片拖尾（比 1:1 映射多 8 倍盈余）
        val want = maxOf(bySize, threads * 8)
        return minOf(want, (total / minChunkBytes).toInt().coerceAtLeast(1), 512)
    }

    companion object {
        /**
         * 读缓冲预算占最大堆的比例：取 1/8（256MB 堆 → 32MB 预算）。
         * 原来是 1/16：下载客户端改用 HTTP/1.1 之后，每路在飞只占一份 64KB 读缓冲
         * （不再有 HTTP/2 那条 16MB 每流窗口），同样的堆预算可以安全地多放一倍路数。
         */
        private const val BUFFER_BUDGET_DIVISOR = 8

        /** 在飞分片下限：低于 8 路会让慢 CDN 明显掉速 */
        private const val INFLIGHT_MIN = 8

        /**
         * 在飞分片硬上限：512（与设置页最高档位一致 ⇒ 用户选 512 就是真的 512 路）。
         * 为什么敢放到 512：每路在飞 ≈ 一条 HTTP/1.1 连接 + 一个分片文件句柄（约 2 个 FD），
         * 512 路 ≈ 1100 个 FD —— 本机实测进程 FD 软限是 32768（`/proc/self/limits`），远未用满。
         * 内存侧 512 × 64KB 读缓冲 = 32MB，正好是 256MB 堆的 1/8（[BUFFER_BUDGET_DIVISOR] 的预算）。
         * 仍然要注意：线程是**按需创建**的（没人用 512 档位就不会有那么多线程），
         * 但路数越高越可能撞上 CDN 对同 IP 的连接数上限，表现为 429/连接重置
         * （日志里 `尝试N IO异常`），那时该往下调档位，而不是继续加。
         */
        private const val INFLIGHT_MAX = 512

        /**
         * 按堆预算推导「全进程在飞分片上限」：maxHeap / 8 / 单路读缓冲大小，夹在 [8, 512]。
         * 纯函数（无副作用），便于单测覆盖边界（见 InflightChunkBudgetTest）。
         */
        internal fun inflightChunksFor(maxHeapBytes: Long, bufferSize: Int = BUFFER_SIZE): Int =
            (maxHeapBytes / BUFFER_BUDGET_DIVISOR / bufferSize.coerceAtLeast(1))
                .toInt()
                .coerceIn(INFLIGHT_MIN, INFLIGHT_MAX)

        /**
         * 全进程在飞分片上限（进程启动时按最大堆算一次）。
         * 由 `inflightLimiter` 用作信号量容量：无论用户怎么调线程数、同时开几个任务，
         * 同时在飞的下载请求数都不会超过它 —— 这是 OOM（见 log/oom）的根治手段。
         */
        val MAX_INFLIGHT_CHUNKS: Int = inflightChunksFor(Runtime.getRuntime().maxMemory())

        /**
         * 分片阻塞 IO 的专用线程池（进程级），worker 与 [ChunkDownloader] 内部的 `withContext` 都跑在它上面。
         *
         * 为什么不能直接用 `Dispatchers.IO`：它的并行度被钉在 `max(64, 核数)`，超出的 worker 只能在队列里
         * 干等 —— 于是「设置里 256/512 线程」永远只跑得出 64 路。线程**按需创建**（最多 [MAX_INFLIGHT_CHUNKS]
         * 条）、空闲 30 秒回收，只有真用到大并发时才会存在那么多线程。
         * 必须 core = max 而不是 core = 0 + 无界队列：后者在 ThreadPoolExecutor 里只会养出 1 个 worker。
         */
        /** 分片 IO 线程池本体：保留引用是为了让「下载调试」能读到队列长度 / 活跃线程数等运行时状态 */
        private val chunkIoExecutor = ThreadPoolExecutor(
            MAX_INFLIGHT_CHUNKS,
            MAX_INFLIGHT_CHUNKS,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue<Runnable>()
        ) { r -> Thread(r, "yunx-chunk-io").apply { isDaemon = true } }
            .apply { allowCoreThreadTimeOut(true) }

        internal val chunkIoDispatcher: CoroutineDispatcher = chunkIoExecutor.asCoroutineDispatcher()
    }
}
