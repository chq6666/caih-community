package com.example.myapplication12.core

/** Server serials order confirmed messages. Keep pending and failed sends below them across reconnects. */
object ChatTimeline {
    fun merge(current: List<ChatMessage>, incoming: ChatMessage): List<ChatMessage> {
        val rest = current.filterNot {
            (incoming.id > 0 && it.id == incoming.id) ||
                (it.clientId == incoming.clientId && it.user == incoming.user)
        }
        val items = rest + incoming
        return items.filter { it.id > 0 }.sortedBy { it.id }.takeLast(100) +
            items.filter { it.id == 0L }.takeLast(20)
    }
}
