package com.example.myapplication12.core

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/** UI 状态只在主线程写，避免 Compose 快照状态被后台线程随意改动 */
object MainThread {
    private val handler = Handler(Looper.getMainLooper())

    val isMain: Boolean get() = Looper.myLooper() == Looper.getMainLooper()

    fun post(block: () -> Unit) {
        if (isMain) block() else {
            val session = Config.session
            handler.post { if (session === Config.session) block() }
        }
    }

    fun postDelayed(delayMs: Long, block: () -> Unit) {
        val session = Config.session
        handler.postDelayed({ if (session === Config.session) block() }, delayMs)
    }

    fun remove(callback: Runnable) = handler.removeCallbacks(callback)

    fun postDelayed(callback: Runnable, delayMs: Long) = handler.postDelayed(callback, delayMs)
}

/** 网络/解析统一丢到后台线程池，等价于网页里的异步 fetch */
object Worker {
    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "app-worker").apply { isDaemon = true }
    }

    fun run(block: () -> Unit) {
        val session = Config.session
        pool.execute {
            try {
                Config.runFor(session, block)
            } catch (_: Throwable) {
            }
        }
    }
}
