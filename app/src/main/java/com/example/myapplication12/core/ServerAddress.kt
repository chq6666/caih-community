package com.example.myapplication12.core

import java.net.URI

/** Base URL shared by media, HTTP APIs, links and the room socket. */
object ServerAddress {
    fun parse(raw: String): String? {
        val text = raw.trim()
        if (text.isBlank() || text.length > 512 || text.contains('\\')) return null
        val input = if ("://" in text) text else "http://$text"
        val uri = runCatching { URI(input).parseServerAuthority() }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in setOf("http", "https") || uri.userInfo != null || uri.rawFragment != null ||
            uri.rawQuery != null || uri.rawAuthority?.endsWith(':') != false) return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val path = uri.rawPath.orEmpty().trimEnd('/')
        if (path.contains("//") || path.split('/').any { it == "." || it == ".." } ||
            !path.matches(Regex("[a-zA-Z0-9/_~.-]*"))) return null
        val port = when (uri.port) {
            -1 -> ""
            80 -> if (scheme == "http") "" else ":80"
            443 -> if (scheme == "https") "" else ":443"
            else -> ":${uri.port}"
        }
        val formattedHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
        return "$scheme://$formattedHost$port$path"
    }

    fun socket(base: String): String = if (base.isBlank()) "" else
        (if (base.startsWith("https:")) "wss://" else "ws://") + base.substringAfter("://") + "/listen"
}
