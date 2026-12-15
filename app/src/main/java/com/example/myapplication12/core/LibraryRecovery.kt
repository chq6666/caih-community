package com.example.myapplication12.core

/** The index and the songs in a directory are independent requests. An index has no track data. */
internal object LibraryRecovery {
    fun sameAccess(a: Playlist, b: Playlist) = a.id == b.id && a.owner == b.owner &&
        a.kind == b.kind && a.isPublic == b.isPublic && a.urlQuery == b.urlQuery

    fun merge(fresh: List<Playlist>, previous: List<Playlist>, authoritative: Boolean): List<Playlist> {
        val byId = previous.associateBy { it.id }
        val result = fresh.map { next ->
            val old = byId[next.id]
            if (next.songs.isNotEmpty() || old == null || !sameAccess(old, next)) next
            else next.copy(songs = old.songs)
        }
        if (authoritative) return result
        // A failed /playlists request followed by a successful legacy probe only covers music*.
        val seen = result.mapTo(HashSet()) { it.id }
        return result + previous.filterNot { it.id in seen }
    }

    fun offline(history: List<Playlist>, audio: List<Playlist>): List<Playlist> {
        val byId = audio.associateBy { it.id }
        val seen = history.mapTo(HashSet()) { it.id }
        return history.map { previous ->
            val recovered = byId[previous.id]
            if (previous.songs.isEmpty() && recovered != null && recovered.urlQuery == previous.urlQuery)
                previous.copy(songs = recovered.songs)
            else previous
        } + audio.filterNot { it.id in seen }
    }
}
