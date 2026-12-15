package com.example.myapplication12

import com.example.myapplication12.core.ErrorVerdict
import com.example.myapplication12.core.PlayerErrorPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 播放器报错处置的回归测试 —— 针对用户日志里那条“同一播放器先报 -38、再正常起播”的假警报。
 *
 * 关键断言：**进度已经在走的情况下，绝不能重连**（重连就是“跳回最开始 + 暂停”的来源）。
 */
class PlayerErrorPolicyTest {

    /** 现场那条 -38：创建后 48ms 报错，300ms 后同一个播放器 prepared+started */
    @Test
    fun `spurious error that recovers must not restart`() {
        val verdict = PlayerErrorPolicy.verdict(
            errorAtPos = 0.0,
            currentPos = 1.4, // 观察窗口里进度已经往前走了
            prepared = true,
            wantPlay = true,
            deferredOnce = false,
        )
        assertEquals(ErrorVerdict.RECOVERED, verdict)
    }

    /** 报错后进度一动不动、播放器就绪却没在播 → 这才是真挂了，允许重连 */
    @Test
    fun `error with frozen progress is a real failure`() {
        val verdict = PlayerErrorPolicy.verdict(
            errorAtPos = 12.0,
            currentPos = 12.0,
            prepared = true,
            wantPlay = true,
            deferredOnce = false,
        )
        assertEquals(ErrorVerdict.RESTART, verdict)
    }

    /** 报错时还在 prepare：先多等一个窗口（假警报基本都在这段时间里自愈） */
    @Test
    fun `still preparing gets one more window`() {
        val first = PlayerErrorPolicy.verdict(0.0, 0.0, prepared = false, wantPlay = true, deferredOnce = false)
        assertEquals(ErrorVerdict.WAIT_MORE, first)

        val second = PlayerErrorPolicy.verdict(0.0, 0.0, prepared = false, wantPlay = true, deferredOnce = true)
        assertEquals("等过一次还不就绪 → 才允许重连", ErrorVerdict.RESTART, second)
    }

    /** 用户/远端已经按了暂停：不能被假警报把暂停顶掉 */
    @Test
    fun `paused state wins over error handling`() {
        val verdict = PlayerErrorPolicy.verdict(
            errorAtPos = 30.0,
            currentPos = 30.0,
            prepared = true,
            wantPlay = false,
            deferredOnce = false,
        )
        assertEquals(ErrorVerdict.IGNORE_PAUSED, verdict)
    }
}
