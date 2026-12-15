package com.example.myapplication12.core

/**
 * 原地重连预算：**一次播放请求内**最多允许重连 [maxRestarts] 次，
 * 只有“真正稳定播放满 [stableMs]”才恢复预算。（纯逻辑，JVM 单测直接覆盖）
 *
 * 为什么需要它（现场 BUG：切换歌曲之后一直跳回最开始播放，再暂停，再跳回去）：
 *
 * 原来的判定是“连续错误计数 ≤ 2 就重连”，但 `onPrepared` 成功时会把计数清零。
 * 于是只要出现“**报错 → 重连 → 就绪 → 再次报错**”这种循环，计数每次都停在 1，
 * 闸门永远触发不了 —— 日志里同一首歌反复 `prepared+started`、每次都是「第1次」，
 * 而每次重连都会把进度清 0，界面看起来就是“一直跳回开头 + 暂停”。
 *
 * 现在把“成功一次”和“稳定播放”区分开：`onPrepared` 不再清零，只在
 * 持续播放满 [stableMs] 之后由 [onProgress] 恢复预算；用尽即停并提示用户。
 */
class RestartBudget(
    private val maxRestarts: Int = 3,
    private val stableMs: Long = 15_000L,
) {

    /** 本次已用掉的重连次数 */
    var usedCount: Int = 0
        private set

    /** 本次“开始播放”的时刻（负数 = 当前没有在播放） */
    private var startedAt: Long = -1L

    /** 用户/上层显式要求播某一首：预算重新给足 */
    fun reset() {
        usedCount = 0
        startedAt = -1L
    }

    /** 播放真正开始（onPrepared→start / resume 成功）时调用 */
    fun onPlayStarted(now: Long) {
        startedAt = now
    }

    /** 播放停止/暂停时调用：稳定计时作废 */
    fun onPlayStopped() {
        startedAt = -1L
    }

    /**
     * 播放推进时调用（心跳里）。
     *
     * @return true 表示“刚刚因为稳定播放而恢复了预算”（调用方可以打一行日志）
     */
    fun onProgress(now: Long): Boolean {
        if (startedAt < 0L) return false
        if (now - startedAt < stableMs) return false
        val restored = usedCount > 0
        usedCount = 0
        startedAt = now // 滑动窗口：往后每 stableMs 检查一次
        return restored
    }

    /** 申请一次重连；返回 false 表示预算用尽，调用方应停止并提示用户 */
    fun tryConsume(): Boolean {
        if (usedCount >= maxRestarts) return false
        usedCount++
        return true
    }
}
