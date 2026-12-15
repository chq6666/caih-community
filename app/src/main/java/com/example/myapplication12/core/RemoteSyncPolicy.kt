package com.example.myapplication12.core

/**
 * 一起听：远端播放状态的“意图解释”策略（纯逻辑，JVM 单测可直接覆盖）。
 *
 * ## 为什么需要它（这次修的 BUG 的根因）
 *
 * 网页端（index.html）只在**用户操作后的固定时刻采样一次**播放状态：
 *   · 点播放/暂停、上一曲/下一曲 → 250ms 后采样一次
 *   · playSong()（点歌 / 切歌）  → 600ms 后采样一次
 * 采样值是 Howler 的 `sound.playing()`。而 Howler 2.2.3 里：
 *   · `Sound` 构造时 `_paused = true`，`playing()` 返回的正是 `!_paused`；
 *   · 音频还没 load 完时 `play()` **只是把播放排进队列**（`if ("loaded" !== state) { queue.push(...); return }`），
 *     `_paused` 要等真正开始播才变 false；
 *   · 此时 `sound.seek()` 也还是 0。
 * 一首几 MB 的 mp3 走网络流，600ms 内几乎不可能 load 完，于是网页在“正要开始播放”的时候
 * 发出去的却是：
 *
 *     {"type":"sync","state":{"playlistId":"music","index":12,"time":0,"playing":false,"rate":1}}
 *
 * 而网页**没有**在真正开始播放（Howler 的 onplay）时补发一条，所以这个错误状态会一直留在房间里。
 *
 * APP 原来对这条状态照单全收：`playSongAt(index, 0, autoplay = false)`
 * → 歌加载出来了却一直暂停，或者干脆没开始 —— 正是“网页开始播放了，APP 却自动暂停了 /
 * 不是没加载出来，就是加载出来的那一秒就暂停了”。
 *
 * ## 判定规则（可被单测钉死）
 *
 * | 远端状态 | 判定 | 依据 |
 * |---|---|---|
 * | `playing = true` | [Decision.PLAY] | 对端确实在放，可信 |
 * | `playing = false` 且**序号与本机不同** | [Decision.IGNORE_OTHER_SONG_PAUSE] | 暂停是对端那首歌的事，不能因此把用户刚点的歌丢掉 |
 * | `playing = false` 且 `time ≥ 1s` | [Decision.PAUSE] | 没播过就不可能有进度，所以这是**真的暂停** |
 * | `playing = false` 且 `time < 1s` | [Decision.PLAY] | 对端还没有任何播放进度 ⇒ 判定为“正在加载/刚开始”，不能当成暂停 |
 * | 同上，但本地已经在这首歌上放到 1 秒以后 | [Decision.IGNORE_LOAD_ECHO] | 这条只是对端跟随我们时的加载回声：既不暂停，也不重头再来 |
 *
 * 进度对齐另外有一条：[shouldSeek] **不把本地回退到“零进度”**（对端 `time<1s` 只是它还没播出来），
 * 否则两边会互相把对方拉回 0，表现就是“一直跳回最开始播放，再暂停，再跳回去”。
 *
 * 注意 `NO_PROGRESS_SEC` 与对齐容差 `SEEK_TOLERANCE_SEC`（1.2s）是配套的：
 * 本地进度 < 1s 时按播放处理也不会触发多余的 seek，不会出现“刚开头就跳回去”。
 */
object RemoteSyncPolicy {

    /** 低于这个进度就认为对端“一次都还没播出来”，它的 `playing=false` 不可信（阈值 1 秒） */
    const val NO_PROGRESS_SEC = 1.0

    /** 本地在这首歌上已经放到这里之后，对端“无进度的暂停样本”只当跟随回声，忽略 */
    const val LOCAL_ECHO_SEC = 1.0

    /** 进度对齐容差：|本地 - 目标| 小于它就当已经对齐，不去 seek（与网页一致） */
    const val SEEK_TOLERANCE_SEC = 1.2

    enum class Decision {
        /** 对端要放：`playing=true`，或“还在加载”的暂停样本 → 需要加载/继续播放 */
        PLAY,

        /** 对端真的暂停了（它有过播放进度，而且说的就是本机这首歌） */
        PAUSE,

        /** 对端跟随我们时发出的加载回声：本地已在播这首歌，忽略这条，不暂停也不重来 */
        IGNORE_LOAD_ECHO,

        /**
         * 对端暂停的是**另一首歌**（序号和本机不一样）→ 与本机正在放的东西无关，忽略。
         *
         * 这是“切换歌曲之后一直暂停”的一个真凶：用户刚点了新歌，对端还停在旧歌上暂停着，
         * 它那条 `playing=false`（往往还带着旧歌的进度）如果照单全收，本机就会放弃用户刚点的歌、
         * 跳回旧歌并停住。暂停是一条传输指令，不是“请你也切到我这首歌”的指令。
         */
        IGNORE_OTHER_SONG_PAUSE,
    }

    /** 本地播放器此刻的情况（只取判定需要的字段，方便单测） */
    data class Local(
        val index: Int,
        val isPlaying: Boolean,
        val positionSec: Double,
    )

    fun decide(state: RemoteState, local: Local): Decision {
        if (state.playing) return Decision.PLAY
        if (state.explicit) return Decision.PAUSE

        // 对端一点播放进度都没有（网页在音频 load 完之前采样到的就是 time=0）：
        // 这说明它在“开始/正在加载”，不能当成暂停 —— 这正是“网页一播 APP 就停”的根因。
        if (state.time < NO_PROGRESS_SEC) {
            if (state.index == local.index && local.isPlaying && local.positionSec >= LOCAL_ECHO_SEC) {
                // 本机已经在放同一首，而且放到 1s 之后了 → 这只是对端跟随我们的加载回声
                return Decision.IGNORE_LOAD_ECHO
            }
            return Decision.PLAY
        }

        // 带播放进度（time ≥ 1s）：对端确实播过，现在停住了 —— 这才是真的暂停。
        // 但它停的是**另一首歌**（序号和本机不一样）时不能照做：
        // 用户刚点了新歌，对端还停在旧歌上，照做就会丢掉用户刚点的歌、跳回去停住。
        if (state.index != local.index) return Decision.IGNORE_OTHER_SONG_PAUSE
        return Decision.PAUSE
    }

    /**
     * 该不该按远端进度对齐（seek）。
     *
     * 除了容差，还多一条**不许回退到“零进度”**：
     * 对端 `time < 1s` 只说明它还没播出来（网页在加载期采样的就是 0），
     * 这不是“把本地拖回开头”的指令。照做的话两边会互相把对方拉回 0，
     * 表现就是“一直跳回最开始播放，再暂停，再跳回去”。
     * 往前对齐（对端在我们后面才开始、但已播了一会儿）以及正常的拖进度都不受影响。
     */
    fun shouldSeek(targetTime: Double, localPositionSec: Double): Boolean {
        if (Math.abs(targetTime - localPositionSec) <= SEEK_TOLERANCE_SEC) return false
        if (targetTime < NO_PROGRESS_SEC && targetTime < localPositionSec) return false
        return true
    }

    data class Alignment(val seek: Boolean = false, val speedFactor: Float = 1f)

    fun alignment(
        state: RemoteState, target: Double, local: Double, running: Boolean, buffering: Boolean,
        sinceSeekMs: Long, rttMs: Long,
    ): Alignment {
        val drift = target - local
        val gap = kotlin.math.abs(drift)
        if (!state.explicit) return Alignment(seek = shouldSeek(target, local))
        if (state.pulse && (buffering || sinceSeekMs < 4000)) return Alignment()
        if (!state.playing || !running) return Alignment(seek = gap > 0.18)
        val tolerance = 0.15 + rttMs.coerceIn(0L, 1200L) / 4000.0
        if (gap <= tolerance) return Alignment()
        if (gap >= (if (state.pulse) 1.5 else 0.65)) return Alignment(seek = true)
        // Temporary speed only, no pitch change or modification of the shared rate.
        return Alignment(speedFactor = (1.0 + (drift / 7.0).coerceIn(-0.025, 0.025)).toFloat())
    }

    /** 给诊断日志用的一句话解释 */
    fun explain(state: RemoteState, local: Local, decision: Decision): String = when (decision) {
        Decision.PLAY -> if (state.playing) {
            "对端在播放"
        } else {
            "对端 playing=false 但没有任何播放进度（time=${"%.1f".format(state.time)}s）" +
                "→ 判定为对端正在加载，按播放处理"
        }

        Decision.PAUSE ->
            "对端已暂停（time=${"%.1f".format(state.time)}s 说明它确实播过）"

        Decision.IGNORE_LOAD_ECHO ->
            "本机已在 #${local.index} 放到 ${"%.1f".format(local.positionSec)}s，" +
                "对端这条是跟随时的加载回声 → 忽略"

        Decision.IGNORE_OTHER_SONG_PAUSE ->
            "对端暂停的是 #${state.index}，本机在 #${local.index} → 与本机播放无关，忽略"
    }
}
