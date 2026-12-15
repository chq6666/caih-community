package com.example.myapplication12

import com.example.myapplication12.core.RestartBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放器“原地重连预算”的回归测试。
 *
 * 现场 BUG：切换歌曲之后一直暂停 + 一直跳回最开始播放。
 * 根因是 `onPrepared` 成功就把错误计数清零，“最多重试 2 次”的闸门永远触发不了：
 * 日志里同一首歌反复 `prepared+started`、每次错误都是「第1次」，于是无限重连、
 * 每次重连都把进度清 0 —— 看起来就是“一直跳回开头、再暂停、再跳回去”。
 *
 * 这里把“成功一次”和“稳定播放”分开钉死：只有持续播放满 [RestartBudget] 的 stableMs
 * 才恢复预算，用尽就必须停（调用方会提示用户），不允许无限循环。
 */
class RestartBudgetTest {

    @Test
    fun `budget stops the endless error retry loop`() {
        val budget = RestartBudget(maxRestarts = 3, stableMs = 15_000)
        val start = 1_000L

        // 模拟现场那种循环：报错 → 重连 → 就绪（但只播了 0.5 秒）→ 又报错 …
        var restored = false
        repeat(3) { round ->
            budget.onPlayStarted(start + round * 500L) // 就绪后开始播放
            // 只稳定播了 0.5 秒就再次报错：不应恢复预算
            assertFalse("没稳定播放够就不该恢复预算", budget.onProgress(start + round * 500L + 500L))
            assertTrue("第 ${round + 1} 次重连应当被允许", budget.tryConsume())
        }
        assertEquals(3, budget.usedCount)

        // 第四次：预算用尽，必须停下（调用方改成提示用户），不再无限重连
        budget.onPlayStarted(start + 2_000L)
        assertFalse(budget.onProgress(start + 2_500L))
        assertFalse("预算用尽后不允许再重连", budget.tryConsume())
        assertFalse(restored)
    }

    @Test
    fun `stable playback restores the budget`() {
        val budget = RestartBudget(maxRestarts = 3, stableMs = 15_000)
        budget.onPlayStarted(1_000L)
        assertTrue(budget.tryConsume())
        assertTrue(budget.tryConsume())
        assertEquals(2, budget.usedCount)

        // 稳定播放满 15 秒 → 预算恢复
        assertTrue("稳定播放够久应当恢复预算", budget.onProgress(1_000L + 15_000L))
        assertEquals(0, budget.usedCount)
        assertTrue(budget.tryConsume())
    }

    @Test
    fun `paused or idle playback never restores the budget`() {
        val budget = RestartBudget(maxRestarts = 1, stableMs = 15_000)
        budget.onPlayStarted(1_000L)
        budget.onPlayStopped() // 用户按了暂停
        assertFalse("没在播放就不该恢复预算", budget.onProgress(61_000L))
        assertTrue(budget.tryConsume())
        assertFalse("只有一次预算", budget.tryConsume())
    }

    @Test
    fun `new play request gets a fresh budget`() {
        val budget = RestartBudget(maxRestarts = 1, stableMs = 15_000)
        budget.onPlayStarted(1_000L)
        assertTrue(budget.tryConsume())
        assertFalse(budget.tryConsume())

        budget.reset() // 用户又点了一首歌
        assertEquals(0, budget.usedCount)
        assertTrue("新的一次播放请求应重新给足预算", budget.tryConsume())
    }
}
