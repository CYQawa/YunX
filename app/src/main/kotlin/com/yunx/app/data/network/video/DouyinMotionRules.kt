package com.yunx.app.data.network.video

/**
 * 动图（实况图）资源与图片的配对规则。
 *
 * 抽成纯函数是为了能单测：这块逻辑同时接「数据源给的动图」和「DOM 兜底的动图」两路，
 * 一旦配错，表现只是「下出来的 .jpg 不会动」——没有异常、日志里也看不出错，只能靠用例兜住。
 */
internal object DouyinMotionRules {

    /**
     * 把 DOM 兜底拿到的视频地址合进 [motions]（结果与图片下标一一对应）。
     *
     * ★ 只接受「单图 + 单视频」：多图轮播时页面只挂着当前这一张的播放器，拿它去配任意一张
     *   都会张冠李戴 —— 宁可这组图都没有动图，也不要下出一张错配的动态照片。
     * ★ 数据源已经给了动图时一律以数据源为准，DOM 只做「数据源一条都没有」时的兜底。
     */
    fun mergeDomMotions(images: Int, motions: List<String>, domMotions: List<String>): List<String> {
        if (images <= 0) return emptyList()
        val padded = padTo(motions, images)
        if (padded.any { it.isNotBlank() }) return padded
        val fallback = domMotions.filter { it.isNotBlank() }
        return if (images == 1 && fallback.size == 1) listOf(fallback[0]) else padded
    }

    /** 把列表补齐/截断到 [size]，保证与图片下标对齐（缺的补空串） */
    fun padTo(values: List<String>, size: Int): List<String> {
        if (size <= 0) return emptyList()
        return (0 until size).map { values.getOrNull(it).orEmpty() }
    }
}
