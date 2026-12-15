package com.example.myapplication12.core

/**
 * 播放器报错后的处置决定（纯逻辑，JVM 单测直接覆盖）。
 *
 * 现场 BUG（用户日志 12:11）：
 * ```
 * 12:11:23.667 新建播放器 第18代
 * 12:11:23.715 MediaPlayer 错误 what=-38 extra=0 → 第1/3 次重连
 * 12:11:24.021 prepared+started dur=205.0s     ← 同一个播放器自己就绪并开始播放
 * ```
 * 同一个播放器先报 -38、再正常就绪起播 ⇒ 这类错误是**假警报**（ROM 在 prepare 期间的瞬时错误）。
 * 旧逻辑一报错立刻 `releasePlayer()` + 重建，重建又触发下一次假警报 → “报错→重建”每 0.7~0.9 秒一轮，
 * 每轮都把进度清 0 → 用户看到“一直跳回最开始播放，再暂停，再跳回去”。
 *
 * 所以处置必须是：**先看播放有没有真的停下来，只有确认停了才重连。**
 */
enum class ErrorVerdict {
    /** 进度已经往前走 → 假警报，继续播，什么都不做 */
    RECOVERED,

    /** 用户/远端已经要求暂停 → 不要因为假警报把暂停顶掉 */
    IGNORE_PAUSED,

    /** 还在 prepare → 再等一个窗口（假警报基本都在这个窗口里自愈） */
    WAIT_MORE,

    /** 确认停了 → 用重连预算重连（预算用尽则停止并提示） */
    RESTART,
}

object PlayerErrorPolicy {

    /** 进度推进超过这么多秒，就认定“真的在播”，不再理会那次报错 */
    const val RECOVERED_PROGRESS_SEC = 0.5

    /**
     * @param errorAtPos 报错那一刻的进度
     * @param currentPos 现在的进度
     * @param prepared 播放器是否已就绪
     * @param wantPlay 是否仍处于“想播放”的状态（用户/远端没有要求暂停）
     * @param deferredOnce 是否已经为“还在 prepare”多等过一个窗口
     */
    fun verdict(
        errorAtPos: Double,
        currentPos: Double,
        prepared: Boolean,
        wantPlay: Boolean,
        deferredOnce: Boolean,
    ): ErrorVerdict {
        if (currentPos > errorAtPos + RECOVERED_PROGRESS_SEC) return ErrorVerdict.RECOVERED
        if (!wantPlay) return ErrorVerdict.IGNORE_PAUSED
        if (!prepared && !deferredOnce) return ErrorVerdict.WAIT_MORE
        return ErrorVerdict.RESTART
    }
}
