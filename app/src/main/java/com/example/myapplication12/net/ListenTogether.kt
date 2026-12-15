package com.example.myapplication12.net

import android.os.SystemClock
import androidx.compose.runtime.*
import com.example.myapplication12.core.*
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

/** One room, one socket generation. Only explicit controls may change who sends clock samples. */
object ListenTogether {
    var roomId by mutableStateOf<String?>(null)
        private set
    var userId by mutableStateOf("")
        private set
    var hostId by mutableStateOf<String?>(null)
        private set
    var controller by mutableStateOf<String?>(null)
        private set
    val isHost get() = hostId == userId
    val isController get() = controller == userId
    var connecting by mutableStateOf(false)
        private set
    var connected by mutableStateOf(false)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var modern by mutableStateOf(false)
        private set
    var latency by mutableStateOf(0L)
        private set
    var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        private set
    var unread by mutableIntStateOf(0)
        private set
    var viewingChat = false
        private set
    val users = mutableStateListOf<LtUser>()

    var stateProvider: (() -> RemoteState?)? = null
    var readyForPulse: (() -> Boolean)? = null
    var onRemoteState: ((RemoteState) -> Unit)? = null
    var onToast: ((String) -> Unit)? = null
    var onJoined: (() -> Unit)? = null
    var onRoomClosed: (() -> Unit)? = null
    private var session = UUID.randomUUID().toString()
    private var client: WebSocketClient? = null
    private var generation = 0
    private var nextRetry = 0
    private var suppressUntil = 0L
    private var pushToken = 0
    private var revision = 0L
    private var lastPong = 0L
    private var commandPending = false
    private var awaitingCommand = false
    private var clock = RoomClock()
    private var requestedRoom: String? = null

    fun setLocalUserId(id: String) { userId = id.trim().take(20) }

    fun connectAndJoin(room: String?, id: String?) {
        if (connecting || roomId != null) return
        setLocalUserId(id.orEmpty())
        requestedRoom = room?.trim()?.uppercase()
        nextRetry = 0
        connect()
    }

    fun retry() {
        if (!connecting) connect()
    }

    private fun connect() {
        val ticket = ++generation
        client?.closeAsync()
        connected = false
        commandPending = false
        connecting = true
        lastError = null
        val request = JSONObject().put("type", "join").put("session", session)
            .put("userId", userId).put("roomId", roomId ?: requestedRoom.orEmpty()).toString()
        val listener = object : WebSocketClient.Listener {
            override fun onOpen() {
                MainThread.post {
                    if (generation != ticket) return@post
                    write(request)
                    MainThread.postDelayed(10000) {
                        if (ticket == generation && !connected) lost("加入房间超时")
                    }
                }
            }
            override fun onText(text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                MainThread.post { if (generation == ticket) handle(json) }
            }
            override fun onClosed(code: Int, reason: String) {
                MainThread.post { if (generation == ticket) lost("连接已断开") }
            }
            override fun onFailure(error: Throwable) {
                MainThread.post { if (generation == ticket) lost("暂时无法连接房间") }
            }
        }
        val current = WebSocketClient(Config.WS_URL, listener)
        client = current
        Thread({ current.connect() }, "lt-connect").apply { isDaemon = true }.start()
    }

    private fun lost(reason: String) {
        val ticket = ++generation
        client?.abort()
        client = null
        connected = false
        connecting = false
        lastError = reason
        if (roomId == null) return
        val backoff = (800L shl nextRetry.coerceAtMost(4)) + Random.nextLong(350)
        nextRetry++
        MainThread.postDelayed(backoff) {
            if (ticket == generation && roomId != null) connect()
        }
    }

    fun leave() {
        ++generation
        ++pushToken
        commandPending = false
        client?.closeAsync()
        client = null
        connecting = false
        connected = false
        roomId = null
        requestedRoom = null
        session = UUID.randomUUID().toString()
        awaitingCommand = false
        controller = null
        hostId = null
        modern = false
        users.clear()
        messages = emptyList()
        unread = 0
        lastError = null
        suppressUntil = 0L
        onRoomClosed?.invoke()
    }

    fun setViewingChat(open: Boolean) {
        viewingChat = open
        if (open) unread = 0
    }

    fun sendChat(raw: String): Boolean {
        val text = raw.trim()
        if (roomId == null || !modern || text.isEmpty() || text.length > 300) return false
        if (messages.count { it.id == 0L } >= 20) {
            onToast?.invoke("待发送消息已满，请等待网络恢复")
            return false
        }
        val item = ChatMessage(0, UUID.randomUUID().toString(), userId, text, System.currentTimeMillis())
        messages = ChatTimeline.merge(messages, item)
        if (connected) sendItem(item)
        return true
    }

    fun retryChat(item: ChatMessage) {
        if (item.id != 0L || !item.failed || !messages.contains(item)) return
        val pending = item.copy(failed = false)
        messages = ChatTimeline.merge(messages, pending)
        if (connected) sendItem(pending)
    }

    private fun sendItem(item: ChatMessage) {
        write(JSONObject().put("type", "chat").put("clientId", item.clientId).put("text", item.text).toString())
    }

    private fun acceptChat(data: JSONObject, history: Boolean) {
        val item = ChatMessage(data.optLong("id"), data.optString("clientId"), data.optString("userId"),
            data.optString("text"), data.optLong("ts"))
        if (item.id <= 0 || item.text.isBlank() || messages.any { it.id == item.id }) return
        messages = ChatTimeline.merge(messages, item)
        if (!history && !viewingChat && item.user != userId) unread++
    }

    private fun write(payload: String) {
        val socket = client ?: return
        socket.sendAsync(payload) { ok ->
            if (!ok) MainThread.post { if (client === socket) lost("网络中断，正在重连") }
        }
    }

    fun suppressSync(ms: Long) { suppressUntil = SystemClock.elapsedRealtime() + ms }

    fun pushStateSoon(force: Boolean = false) {
        if (!connected) return
        commandPending = true
        val token = ++pushToken
        val ticket = generation
        MainThread.postDelayed(120) {
            if (ticket == generation && token == pushToken) {
                commandPending = false
                pushStateNow(force)
            }
        }
    }

    fun pushStateNow(force: Boolean = false, pulse: Boolean = false) {
        if (!connected || roomId == null) return
        if (!force && (suppressUntil > SystemClock.elapsedRealtime() || (modern && !isController))) return
        if (pulse && (!modern || commandPending || awaitingCommand || readyForPulse?.invoke() != true)) return
        val s = stateProvider?.invoke() ?: return
        if (s.playlistId == null || s.index < 0 || (pulse && !s.playing)) return
        val state = JSONObject().put("playlistId", s.playlistId).put("song", s.song)
            .put("index", s.index).put("time", s.time).put("playing", s.playing)
            .put("rate", s.rate.toDouble()).put("explicit", true).put("loading", s.loading)
        if (modern && !pulse) awaitingCommand = true
        write(JSONObject().put("type", "sync").put("state", state).put("pulse", pulse)
            .put("base", revision).put("transitMs", (latency / 2).coerceAtMost(1000)).toString())
    }

    fun targetTime(state: RemoteState) =
        clock.target(state, SystemClock.elapsedRealtime(), System.currentTimeMillis())

    private fun heartbeat(ticket: Int, initial: Boolean) {
        if (ticket != generation || !connected) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPong > 18500) return lost("网络响应超时")
        write(JSONObject().put("type", "ping").put("sent", now).toString())
        if (!initial && modern && isController) pushStateNow(pulse = true)
        MainThread.postDelayed(6000) { heartbeat(ticket, false) }
    }

    private fun roster(msg: JSONObject) {
        hostId = msg.optString("hostId")
        controller = msg.optString("controller", hostId.orEmpty())
        val members = msg.optJSONArray("users") ?: return
        users.clear()
        for (i in 0 until members.length()) {
            val u = members.optJSONObject(i) ?: continue
            users += LtUser(u.optString("id"), u.optBoolean("isHost"))
        }
    }

    private fun handle(msg: JSONObject) {
        when (msg.optString("type")) {
            "joined" -> {
                val reconnect = roomId != null
                roomId = msg.optString("roomId")
                userId = msg.optString("userId")
                messages = messages.map { if (it.id == 0L) it.copy(user = userId) else it }
                lastError = null
                connected = true
                connecting = false
                nextRetry = 0
                awaitingCommand = false
                revision = 0
                latency = 0
                modern = msg.optInt("protocol") >= 2
                lastPong = SystemClock.elapsedRealtime()
                clock = RoomClock().also { it.anchor(msg.optLong("serverTime"), lastPong) }
                roster(msg)
                onJoined?.invoke()
                msg.optJSONArray("history")?.let { list ->
                    for (i in 0 until list.length()) list.optJSONObject(i)?.let { acceptChat(it, !reconnect) }
                }
                messages.filter { it.id == 0L && !it.failed }.forEach(::sendItem)
                val state = msg.optJSONObject("state")
                if (state != null) applyState(state, joining = true)
                else if (isHost && stateProvider?.invoke()?.playing == true) pushStateNow(force = true)
                if (!reconnect) onToast?.invoke(if (isHost) "房间已创建" else "已加入房间 $roomId")
                heartbeat(generation, true)
            }
            "users" -> {
                val count = users.size
                roster(msg)
                if (!modern && users.size > count && stateProvider?.invoke()?.playing == true) pushStateNow(true)
            }
            "host-changed" -> hostId = msg.optString("hostId")
            "synced" -> {
                revision = maxOf(revision, msg.optLong("revision"))
                awaitingCommand = false
                controller = msg.optString("controller")
                if (msg.optBoolean("loading")) pushStateNow(pulse = true)
            }
            "sync" -> {
                if (roomId == null || !connected) return
                val data = msg.optJSONObject("state") ?: return
                if (data.optLong("revision") in 1L..revision) return
                if ((commandPending || awaitingCommand) && data.optBoolean("pulse")) return
                controller = msg.optString("controller", controller.orEmpty())
                applyState(data)
            }
            "chat" -> if (connected) acceptChat(msg, false)
            "chat-error" -> {
                messages = messages.map {
                    if (it.id == 0L && it.clientId == msg.optString("clientId")) it.copy(failed = true) else it
                }
                onToast?.invoke(msg.optString("message"))
            }
            "pong" -> {
                lastPong = SystemClock.elapsedRealtime()
                clock.sample(msg.optLong("sent"), lastPong, msg.optLong("serverTime"))
                latency = clock.rttMs
            }
            "error" -> {
                val message = msg.optString("message", "无法加入房间")
                leave()
                lastError = message
                onToast?.invoke(message)
            }
        }
    }

    private fun applyState(data: JSONObject, joining: Boolean = false) {
        if (data.length() == 0) return
        revision = data.optLong("revision")
        val state = RemoteState(
            playlistId = data.optString("playlistId").takeIf { it.isNotBlank() && it != "null" },
            index = data.optInt("index"),
            time = data.optDouble("time", 0.0).takeIf { it.isFinite() }?.coerceIn(0.0, 86400.0) ?: 0.0,
            playing = data.optBoolean("playing"),
            rate = data.optDouble("rate", 1.0).toFloat().takeIf { it in 0.5f..2f } ?: 1f,
            ts = data.optLong("ts", System.currentTimeMillis()),
            explicit = data.optBoolean("explicit"), pulse = !joining && data.optBoolean("pulse"),
            revision = revision, song = data.optString("song"), loading = data.optBoolean("loading"),
        )
        onRemoteState?.invoke(state)
    }
}
