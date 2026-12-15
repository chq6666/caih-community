package com.example.myapplication12

import com.example.myapplication12.core.ShuffleOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * 随机播放“洗牌序列”的回归测试。
 *
 * 被测的 BUG：随机播放感觉不随机 —— 原来每按一次下一曲就独立抽签
 * （只排除当前这首），A→B→A 短期来回跳、小歌单里同一首反复出现。
 */
class ShuffleOrderTest {

    /** 用固定种子的随机源，把“洗牌序列”真实地走 next 走很多轮，统计行为 */
    private fun nextChain(order: ShuffleOrder, count: Int, current: Int, steps: Int): List<Int> {
        val result = ArrayList<Int>(steps)
        repeat(steps) {
            val ni = order.nextAfter(current)
            result.add(ni)
            order.syncTo(ni)
        }
        return result
    }

    @Test
    fun `one full cycle contains every song exactly once`() {
        val order = ShuffleOrder(Random(42))
        // 打开随机（anchorFirst=true）：当前歌在序列开头，一轮 = 序列其余全部
        order.rebuild(20, anchor = 5, anchorFirst = true)
        assertEquals(0, order.position)

        val played = ArrayList<Int>()
        var current = 5
        repeat(19) {
            current = order.nextAfter(current)
            played.add(current)
        }
        assertEquals("一轮之内除当前歌外每首恰好出现一次", (0 until 20).filter { it != 5 }.toSet(), played.toSet())
        assertEquals("一轮之内绝不重复", 19, played.toSet().size)
    }

    @Test
    fun `next never returns the song being left`() {
        val order = ShuffleOrder(Random(7))
        order.rebuild(10, anchor = 3, anchorFirst = false)
        var current = 3
        // 走满 3 轮（含两次重新洗牌的衔接处）
        repeat(30) {
            val ni = order.nextAfter(current)
            assertTrue(
                "下一曲永远不能就是当前这首（current=$current next=$ni 第${it}步）",
                ni != current,
            )
            current = ni
            order.syncTo(current)
        }
    }

    @Test
    fun `no short term bounce back within a cycle`() {
        val order = ShuffleOrder(Random(99))
        order.rebuild(12, anchor = 0, anchorFirst = true)
        var current = 0
        val seen = HashSet<Int>()
        repeat(11) {
            val ni = order.nextAfter(current)
            assertTrue(
                "一轮之内不能走回头路（$ni 又回到了放过的歌）",
                seen.add(ni),
            )
            assertTrue(ni != current)
            current = ni
        }
        assertEquals("一轮走完应覆盖除锚点外的全部歌曲", (1 until 12).toSet(), seen)
    }

    @Test
    fun `prev retraces the songs next just went through`() {
        val order = ShuffleOrder(Random(1))
        // anchorFirst=true 保证从序列开头走 4 步，不会撞到循环末尾的重新洗牌
        order.rebuild(8, anchor = 2, anchorFirst = true)

        // next 走 4 步，记录路径
        val path = ArrayList<Int>()
        var current = 2
        repeat(4) {
            current = order.nextAfter(current)
            path.add(current)
        }

        // prev 应该退回刚放过的歌：D→C→B→A，最后一步退回锚点（当前歌本身不算在路径里）
        val back = ArrayList<Int>()
        repeat(4) {
            current = order.prevFrom()
            back.add(current)
        }
        assertEquals(
            "上一曲沿洗牌序列原路回退",
            listOf(path[2], path[1], path[0], 2),
            back,
        )
        // 回退到出发点后再 next，应重新走出同样的第一步
        assertEquals("回退后位置应回到锚点", path[0], order.nextAfter(current))
    }

    @Test
    fun `anchor first puts current song at head so next immediately changes song`() {
        val order = ShuffleOrder(Random(5))
        order.rebuild(9, anchor = 4, anchorFirst = true)
        assertEquals("打开随机时当前歌应在序列开头", 0, order.position)

        val ni = order.nextAfter(4)
        assertTrue("下一首立即换一首没放过的", ni != 4)
    }

    @Test
    fun `rebuild at cycle end never starts with the song just finished`() {
        val order = ShuffleOrder(Random(123))
        order.rebuild(6, anchor = 0, anchorFirst = false)
        // 恰好走完一轮，触发衔接处的重新洗牌
        var current = 0
        repeat(6) {
            current = order.nextAfter(current)
            order.syncTo(current)
        }
        // 第 7 步：重新洗牌后的第一首
        val ni = order.nextAfter(current)
        assertTrue("新一轮的第一首不能是刚放完的 $current", ni != current)
    }

    @Test
    fun `single song playlist replays itself`() {
        val order = ShuffleOrder(Random(2))
        order.rebuild(1, anchor = 0, anchorFirst = true)
        assertEquals(0, order.nextAfter(0))
        assertEquals(0, order.prevFrom())
    }

    @Test
    fun `playlist change invalidates the order`() {
        val order = ShuffleOrder(Random(3))
        order.rebuild(10, anchor = 1, anchorFirst = false)
        assertTrue(order.isReadyFor(10))
        order.reset()
        assertFalse("歌单变了必须重新洗牌", order.isReadyFor(10))
        order.rebuild(4, anchor = 0, anchorFirst = false)
        assertTrue(order.isReadyFor(4))
    }

    /**
     * 与旧行为对比：旧的“每按一次独立抽签”在 5 首歌里走 4 步，
     * 走回头路（A→B→A）的概率很高；新实现一轮之内每首恰好一次。
     */
    @Test
    fun `shuffled sequence never revisits a song before the cycle completes`() {
        val order = ShuffleOrder(Random(2024))
        order.rebuild(5, anchor = 2, anchorFirst = true)
        var current = 2
        val seen = HashSet<Int>()
        repeat(4) {
            current = order.nextAfter(current)
            assertTrue("第 $it 步出现重复：$current", seen.add(current))
        }
        assertEquals("一轮走完覆盖除锚点外的全部歌曲", (0 until 5).filter { it != 2 }.toSet(), seen)
    }
}
