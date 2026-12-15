package com.example.myapplication12.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 播放诊断日志。
 *
 * 存在的意义：BUG「后台/锁屏回来后音乐停止」如果看代码路径解释不了，就必须有现场记录。
 * 这里把关键事件（进程启动、Activity 生命周期、前台服务启停、音频焦点变化、
 * 播放器 prepare/error/completion、卡死自愈、每一次 pause 的调用来源）写进
 * `Android/data/<包名>/files/playback-diag.log`，APP 内也能直接查看/复制。
 *
 * 只记事件、不记进度，所以开销可以忽略。
 */
object Diag {

    private const val MAX_BYTES = 256 * 1024
    private const val MAX_MEMORY_LINES = 500
    private const val TAG = "caih"

    private val lock = Any()
    private val memory = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private var logFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile != null) return
            val dir = try {
                context.getExternalFilesDir(null)
            } catch (_: Throwable) {
                null
            } ?: context.filesDir
            logFile = File(dir, "playback-diag.log")
        }
        log("APP", "==== 进程启动 pid=${android.os.Process.myPid()} ====")
    }

    fun log(tag: String, message: String) {
        val line = "${timeFormat.format(Date())} [$tag] $message"
        Log.d(TAG, line)
        val file: File?
        synchronized(lock) {
            memory.addLast(line)
            while (memory.size > MAX_MEMORY_LINES) memory.removeFirst()
            file = logFile
        }
        val f = file ?: return
        try {
            synchronized(lock) {
                if (f.length() > MAX_BYTES) f.writeText("")
                f.appendText(line + "\n")
            }
        } catch (_: Throwable) {
        }
    }

    /** APP 内查看用：最近若干行 */
    fun tail(maxLines: Int = 400): String = synchronized(lock) {
        memory.toList().takeLast(maxLines).joinToString("\n")
    }

    fun clear() {
        synchronized(lock) {
            memory.clear()
            try {
                logFile?.writeText("")
            } catch (_: Throwable) {
            }
        }
        log("APP", "日志已清空")
    }

    fun filePath(): String? = logFile?.absolutePath

    /** 读整个文件（给“复制全部日志”用；文件被截断过所以不会太大） */
    fun readFile(): String {
        val f = logFile ?: return tail()
        return try {
            if (f.exists()) f.readText() else tail()
        } catch (_: Throwable) {
            tail()
        }
    }
}
