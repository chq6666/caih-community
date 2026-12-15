package com.example.myapplication12.core

import java.util.Collections
import java.util.Random

/**
 * 随机播放的“洗牌序列”（纯逻辑，JVM 单测可直接覆盖）。
 *
 * ## 为什么要用它（这次修的 BUG 的根因）
 *
 * 原来的随机是**每按一次独立抽签**：
 * ```
 * do { candidate = random(0..n-1) } while (candidate == currentIndex)
 * ```
 * 它只保证“下一首不是当前这首”，于是：
 *   · A → B → A 这样**短期来回跳**完全可能（n 首歌里抽中刚放过的那首的概率是 1/(n-1)）；
 *   · 小歌单里同一首反复出现，整轮听下来很多歌一次都没轮到 —— 用户感受就是“随机不随机”。
 *
 * 现在把整个歌单**洗成一条固定的随机序列**：沿序列前进，**走完一整轮才重新洗牌**。
 * 一轮之内每首歌恰好出现一次、绝不重复；重新洗时还保证新一轮的第一首不是刚放完的
 * 那首（循环衔接处也不回跳）。
 *
 * 上一曲同样沿序列回退（可以原路退回刚放过的歌），到序列开头就绕到末尾 ——
 * 与非随机模式“首尾相接”的语义保持一致。
 */
class ShuffleOrder(private val random: Random = Random()) {

    private var order: IntArray = IntArray(0)

    /** 当前歌在序列中的位置；序列未建立时为 -1 */
    var position: Int = -1
        private set

    /** 作废当前序列（歌单被替换 / 关闭随机时调用） */
    fun reset() {
        order = IntArray(0)
        position = -1
    }

    /** 序列是否正好覆盖 count 首歌（歌单变了或被 reset 过则返回 false） */
    fun isReadyFor(count: Int): Boolean = order.size == count

    /**
     * 建立新的随机序列。
     *
     * @param anchor 当前正停在的那首歌（洗完后 [position] 指向它）
     * @param anchorFirst true = 把 anchor 放到序列**开头**（刚打开随机：下一首立即换新歌）；
     *                    false = anchor 停在随机位置，但新一轮的**第一首**不能是 anchor
     *                    （走完一轮重新洗牌时用，衔接处不重复）
     */
    fun rebuild(count: Int, anchor: Int, anchorFirst: Boolean) {
        if (count <= 0) {
            reset()
            return
        }
        val list = (0 until count).toMutableList()
        if (count > 1) Collections.shuffle(list, random)
        if (count > 1) {
            if (anchorFirst && anchor in 0 until count) {
                list.remove(anchor)
                list.add(0, anchor)
            } else if (!anchorFirst && list.first() == anchor) {
                // 新一轮的第一首不要正好是刚放完的这首：随便和后面一个换位置
                val swap = 1 + random.nextInt(count - 1)
                val tmp = list[0]
                list[0] = list[swap]
                list[swap] = tmp
            }
        }
        order = list.toIntArray()
        position = if (anchor in order) order.indexOf(anchor) else 0
    }

    /** 让 [position] 重新对准 index（歌单未变时恒能找到；找不到由调用方先 rebuild） */
    fun syncTo(index: Int) {
        val i = order.indexOf(index)
        if (i >= 0) position = i
    }

    /** Never draw or advance the shuffle order for a network hint. */
    fun peekNext(): Int? = if (position >= 0) order.getOrNull(position + 1) else null

    /**
     * 下一首：沿序列前进；走到末尾就重新洗牌开新一轮，
     * 并保证新一轮的第一首 ≠ 刚放完的 current（衔接处不回跳）。
     * 调用方需保证 [isReadyFor] 成立（歌单大小没变）。
     */
    fun nextAfter(current: Int): Int {
        if (order.isEmpty()) return current
        return if (position in 0 until order.size - 1) {
            position++
            order[position]
        } else {
            rebuild(order.size, current, anchorFirst = false)
            position = 0
            order[0]
        }
    }

    /**
     * 上一首：沿序列原路回退；已经在序列开头就绕到末尾（与非随机模式的首尾相接一致）。
     * 调用方需保证 [isReadyFor] 成立。
     */
    fun prevFrom(): Int {
        if (order.isEmpty()) return -1
        return if (position > 0) {
            position--
            order[position]
        } else {
            position = order.size - 1
            order[position]
        }
    }
}
