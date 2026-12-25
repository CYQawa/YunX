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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import com.yunx.app.MainActivity
import com.yunx.app.R
import com.yunx.app.util.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 下载前台服务：下载进行中保持前台运行。
 * 前台服务让系统将应用视为「前台」，避免 Doze/后台省电限速、防止进程被杀，
 * 从而保证切后台后下载速度不受影响。
 * 生命周期由 DownloadManager 驱动：任务开始 → start()，全部结束 → stop()。
 *
 * ★ 同一时间只有**一条**前台通知，但保活的来源不止 DownloadManager 一家
 * （内核包下载 `KernelProvisioner` 也借它，见 Agent.md §3.34）。所以服务的起停必须走
 * [acquire]/[release] 这对**引用计数**接口：谁先来谁拉起，最后一个走的才关掉。
 * 直接调 [start]/[stop] 会出现「内核下完把用户正在跑的下载的保活一起关掉」这种事。
 */
class DownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE)
                    ?: AppStrings.get(R.string.ed_notif_downloading_default)
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
                val speed = intent?.getStringExtra(EXTRA_SPEED) ?: ""
                val showSpeed = intent?.getBooleanExtra(EXTRA_SHOW_SPEED, true) ?: true
                startAsForeground(title, progress, speed, showSpeed)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun startAsForeground(title: String, progress: Int, speed: String, showSpeed: Boolean) {
        ensureChannel(this)
        val notification = buildNotification(title, progress, speed, showSpeed)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(title: String, progress: Int, speed: String, showSpeed: Boolean): Notification {
        val contentIntent = openDownloadTabIntent(this)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val hasSpeed = showSpeed && speed.isNotBlank()
        builder
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            // 完整通知显示下载速度；合并/抽音轨阶段单独提示（都要跑几秒到几十秒）；简化模式仅提示下载中
            .setContentText(
                if (speed == MERGE_TEXT) AppStrings.get(R.string.ed_notif_merging)
                else if (speed == AUDIO_TEXT) AppStrings.get(R.string.ed_notif_extracting)
                else if (hasSpeed) AppStrings.get(R.string.ed_notif_speed, speed)
                else AppStrings.get(R.string.ed_notif_background)
            )
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        // Android 16 流体云（实时更新）：胶囊与展开态左侧大图标都取「圆形应用图标」。
        // ProgressStyle 的「追踪图标」就是 setLargeIcon 指定的图；不设置时系统会回落到方形应用图标，
        // 于是胶囊里是一个方块、展开后左侧大图标位置为空 —— 这两个症状都由这一处修复。
        if (Build.VERSION.SDK_INT >= 36) {
            circularAppIcon(this)?.let { builder.setLargeIcon(it) }
        }
        // 仅「完整通知」模式显示进度条；简化模式隐藏进度条
        if (showSpeed && progress in 0..100) {
            builder.setProgress(100, progress, false)
        }
        // Android 16 实时更新（Live Updates）：OPPO ColorOS 16 流体云采用该规范，
        // 应用无需接入 OPPO 私有 SDK，按此实现即可在状态栏胶囊 / 卡片 / 锁屏 / 息屏展示下载进度。
        if (showSpeed && Build.VERSION.SDK_INT >= 36) {
            // ① 样式必须为 ProgressStyle / BigTextStyle 等标准样式之一（ProgressStyle 可呈现进度条）
            val style = Notification.ProgressStyle().setStyledByProgress(true)
            if (progress in 0..100) {
                // 单段进度条：段长用千分比（1000）而非文件字节数，避免大文件字节数超出 Int 上限
                style.setProgressSegments(listOf(Notification.ProgressStyle.Segment(PROGRESS_SCALE)))
                style.setProgress((progress * PROGRESS_SCALE / 100).coerceIn(0, PROGRESS_SCALE))
            } else {
                // 总大小未知（流式 / HLS 下载）：不确定态进度条
                style.setProgressIndeterminate(true)
            }
            builder.setStyle(style)
        }
        val notification = builder.build()
        if (showSpeed && Build.VERSION.SDK_INT >= 36) {
            // ② 请求提升为「进行中」通知（等价于 API 36.1 的 Notification.Builder.setRequestPromotedOngoing(true)）
            notification.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            // ③ 状态栏胶囊的简短文案（等价于 Notification.Builder.setShortCriticalText(...)）
            notification.extras.putCharSequence(
                EXTRA_SHORT_CRITICAL_TEXT,
                if (progress in 0..100) "$progress%" else AppStrings.get(R.string.ed_notif_status_downloading)
            )
        }
        return notification
    }

    companion object {
        private const val CHANNEL_ID = "yunx_download"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.yunx.app.action.STOP_DOWNLOAD"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_SPEED = "speed"
        private const val EXTRA_SHOW_SPEED = "show_speed"

        /** 进度条总刻度（千分比）：段长不用文件字节数，避免大文件字节数超出 Int 上限而溢出 */
        private const val PROGRESS_SCALE = 1000

        /** 通知大图标的边长（dp）：系统会按胶囊 / 卡片尺寸自行缩放 */
        private const val LARGE_ICON_DP = 64

        /** 圆形应用图标缓存（进程内唯一）：通知高频刷新，避免反复解码 + 裁剪 */
        @Volatile
        private var cachedLargeIcon: Bitmap? = null

        /**
         * 合并阶段速度栏占位文案：DownloadManager 合并分片时把它当作 speed 传进来，
         * 通知正文因此显示「正在合并分片」，而不是「下载速度 合并中」。
         */
        const val MERGE_TEXT = "合并中"

        /**
         * 抽音轨阶段速度栏占位文案：DownloadManager 把视频下完、用 AudioExtractor 抽音轨时把它
         * 当作 speed 传进来，通知正文因此显示「正在提取音频」，而不是「下载速度 提取中」。
         */
        const val AUDIO_TEXT = "提取中"

        /** 请求提升为「进行中」通知的 extras 键（与 Notification.EXTRA_REQUEST_PROMOTED_ONGOING 同值） */
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

        /** 状态栏胶囊简短文案的 extras 键（与 Notification.EXTRA_SHORT_CRITICAL_TEXT 同值） */
        private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

        /** 下载结果（完成/失败）通知 ID 基数：每个任务一条，避免并发任务互相覆盖 */
        private const val RESULT_ID_BASE = 2000

        /** 结果胶囊停留时长（毫秒）：让流体云有终态曝光，随后转为可划掉的普通通知 */
        private const val RESULT_LINGER_MS = 3000L

        /** 结果胶囊兜底自动取消时长（毫秒）：进程若在停留期内被杀，也不会留下无法划掉的 ongoing 通知 */
        private const val RESULT_LINGER_TIMEOUT_MS = 10_000L

        /** 结果通知派发用作用域：与服务生命周期无关（服务在任务结束时已停止） */
        private val resultScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /**
         * 点击通知打开应用并**直接落在「下载」Tab**的 PendingIntent。
         *
         * 实况通知（流体云）点开的场景就是「看下载进度」，落在解析页还得多点一次底部导航；
         * 所以带上 `MainActivity.EXTRA_OPEN_TAB = download`，由 MainActivity → MainScreen 切页。
         * `FLAG_ACTIVITY_SINGLE_TOP` 让应用已在前台时走 onNewIntent（而不是再起一个 Activity 实例）。
         */
        private fun openDownloadTabIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_DOWNLOAD)
                // ★ 这里用的是 Service 的 Context：从非 Activity Context 启动 Activity 必须带 NEW_TASK，
                //   否则部分 ROM（如 HyperOS）会静默丢弃点击、应用完全拉不起来（issue #310）。
                //   MainActivity 是 singleTask：带 CLEAR_TOP 时已在前台会复用实例并走 onNewIntent 切 Tab。
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, AppStrings.get(R.string.ed_notif_channel_name), NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
        }

        /**
         * 圆形应用图标，用作通知大图标。
         *
         * ★ 不能用 [R.drawable.icon]：那是 748×748 的整张 App 图标，左侧中部带一块不透明白底，
         *   居中裁方再套圆后会在圆的左缘留下一条白弧（issue #310）。
         * ★ 改用自适应图标的前景层 [R.drawable.ic_launcher_new_foreground]（图形居中、四周透明、
         *   自带安全区留白），画在白色圆底上并按圆形裁剪 —— 与桌面图标观感一致，边缘干净。
         *
         * 结果进程内缓存：通知每 2 秒刷新一次，不能每次刷新都重新解码 + 裁剪。
         * 解码时 `inScaled = false`：前景图放在 `drawable-nodpi/`，按默认密度解码会在高 DPI 设备上被放大。
         */
        private fun circularAppIcon(context: Context): Bitmap? {
            cachedLargeIcon?.let { return it }
            return runCatching {
                val opts = BitmapFactory.Options().apply { inScaled = false }
                val foreground = BitmapFactory.decodeResource(
                    context.resources, R.drawable.ic_launcher_new_foreground, opts
                ) ?: return@runCatching null
                val size = (LARGE_ICON_DP * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(output)
                val dst = RectF(0f, 0f, size.toFloat(), size.toFloat())
                // 圆形裁剪：前景层按整张画布铺满，多出来的方形边缘由圆裁掉
                canvas.clipPath(Path().apply { addOval(dst, Path.Direction.CW) })
                // 圆底与自适应图标的 background 一致（纯白），前景里的白卡片与它无缝衔接
                canvas.drawColor(0xFFFFFFFF.toInt())
                canvas.drawBitmap(
                    foreground, null, dst,
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                )
                output.also { cachedLargeIcon = it }
            }.getOrNull()
        }

        /**
         * 下载结束（完成/失败）：先在流体云保留一段终态胶囊，随后转为可划掉的普通通知。
         * 由 DownloadManager 在任务终态时调用；不依赖服务存活（此时服务可能已随最后一个任务停止）。
         *
         * @param promote 是否参与流体云（跟随「完整通知」模式，与下载中的提升保持一致）
         */
        fun notifyResult(
            context: Context,
            taskId: Long,
            fileName: String,
            success: Boolean,
            error: String = "",
            promote: Boolean = true
        ) {
            val appContext = context.applicationContext
            ensureChannel(appContext)
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val id = (RESULT_ID_BASE + taskId).toInt()
            if (!promote || Build.VERSION.SDK_INT < 36) {
                // 简化通知模式或系统不支持实时更新：直接给可划掉的普通结果通知
                nm.notify(id, buildResultNotification(appContext, fileName, success, error, linger = false))
                return
            }
            // 终态胶囊：实时更新要求 ongoing，故停留期内保持 ongoing（另有超时兜底）
            nm.notify(id, buildResultNotification(appContext, fileName, success, error, linger = true))
            resultScope.launch {
                delay(RESULT_LINGER_MS)
                // 转为普通通知：可划掉、点击打开应用；流体云胶囊随之收起
                nm.notify(id, buildResultNotification(appContext, fileName, success, error, linger = false))
            }
        }

        /** 构建下载结果通知：linger=true 为流体云终态胶囊（ongoing + 请求提升），false 为可划掉的普通通知 */
        private fun buildResultNotification(
            context: Context,
            fileName: String,
            success: Boolean,
            error: String,
            linger: Boolean
        ): Notification {
            val contentIntent = openDownloadTabIntent(context)
            val title = if (success) AppStrings.get(R.string.ed_notif_completed)
            else AppStrings.get(R.string.ed_notif_failed)
            val text = if (success) fileName
            else if (error.isBlank()) fileName
            else AppStrings.get(R.string.ed_notif_text_error, fileName, error)
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            builder
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle(title)
                .setContentText(text)
                // 实时更新必须是标准样式之一：结果通知用 BigTextStyle
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setOnlyAlertOnce(true)
            // 与下载中的通知同一口径：流体云胶囊 / 展开态左侧都用圆形应用图标
            if (Build.VERSION.SDK_INT >= 36) {
                circularAppIcon(context)?.let { builder.setLargeIcon(it) }
            }
            if (linger) {
                builder.setOngoing(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setTimeoutAfter(RESULT_LINGER_TIMEOUT_MS)
                }
            } else {
                builder.setOngoing(false).setAutoCancel(true)
            }
            val notification = builder.build()
            if (linger && Build.VERSION.SDK_INT >= 36) {
                notification.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                notification.extras.putCharSequence(
                    EXTRA_SHORT_CRITICAL_TEXT,
                    if (success) AppStrings.get(R.string.ed_notif_short_done)
                    else AppStrings.get(R.string.ed_notif_short_failed)
                )
            }
            return notification
        }

        /** 下载任务开始时调用（服务不存在则创建前台服务） */
        fun start(context: Context, title: String, progress: Int = 0) {
            start(context, title, progress, "", true)
        }

        /** 更新/启动前台通知（标题/进度/速度变化；调用方节流） */
        fun update(context: Context, title: String, progress: Int, speed: String, showSpeed: Boolean) {
            start(context, title, progress, speed, showSpeed)
        }

        private fun start(context: Context, title: String, progress: Int, speed: String, showSpeed: Boolean) {
            val intent = Intent(context, DownloadService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_PROGRESS, progress)
                .putExtra(EXTRA_SPEED, speed)
                .putExtra(EXTRA_SHOW_SPEED, showSpeed)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** 全部任务结束：停止前台服务（stopService 无后台启动限制，安全） */
        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }

        /** 引用计数（跨来源共享：内置下载器的任务 + 内核包下载） */
        private val keepAliveUsers = AtomicInteger(0)

        /**
         * 申请保活：**第一个**申请者才真正拉起前台服务（后续的只加计数，不动通知）。
         * 与 [release] 必须配对，调用方自己保证（DownloadManager 用它的任务计数配对，
         * KernelProvisioner 用自己的 try/finally 配对）。
         */
        fun acquire(context: Context, title: String) {
            if (keepAliveUsers.incrementAndGet() == 1) start(context, title)
        }

        /** 释放保活：最后一个走的才关掉服务，避免把别人的保活一起关掉 */
        fun release(context: Context) {
            if (keepAliveUsers.decrementAndGet() <= 0) {
                keepAliveUsers.set(0)
                stop(context)
            }
        }
    }
}