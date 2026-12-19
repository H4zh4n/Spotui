package com.music.spotui.data.preferences

import android.content.Context
import com.music.spotui.data.entity.SongsModel
import org.json.JSONObject

fun addLikedSongId(context: Context, songId: String) {
    val sharedPreferences = context.getSharedPreferences("LikedSongs", Context.MODE_PRIVATE)
    val editor = sharedPreferences.edit()
    editor.putString(songId, songId)
    editor.apply()
}

fun removeLikedSongId(context: Context, songId: String) {
    val sharedPreferences = context.getSharedPreferences("LikedSongs", Context.MODE_PRIVATE)
    val editor = sharedPreferences.edit()
    editor.remove(songId)
    editor.apply()
    context.getSharedPreferences(LIKED_SONG_CACHE_PREF, Context.MODE_PRIVATE)
        .edit().remove(songId).apply()
}

fun isSongLiked(context: Context, songId: String): Boolean {
    val sharedPreferences = context.getSharedPreferences("LikedSongs", Context.MODE_PRIVATE)
    return sharedPreferences.contains(songId)
}

fun getLikedSongIds(context: Context): Set<Int> {
    val sharedPreferences = context.getSharedPreferences("LikedSongs", Context.MODE_PRIVATE)
    return sharedPreferences.all.keys.map { it.toInt() }.toSet()
}

fun getSongsByIds(songIds: Set<Int>, songs: List<SongsModel>): List<SongsModel> {
    return songs.filter { song -> song.id in songIds }
}
private const val LIKED_SONG_CACHE_PREF = "LikedSongCache"

/** Full song object as stored in the liked-song cache and in backup v2. */
fun SongsModel.toLikedSongJson(): JSONObject = JSONObject().apply {
    put("id", id)
    put("title", title)
    put("album", album)
    put("singer", singer)
    put("coverUri", coverUri)
    put("url", url)
    put("spotifyTrackId", spotifyTrackId)
    put("explicit", explicit)
    put("durationMs", durationMs)
    put("artistIds", artistIds)
}

fun parseLikedSongJson(o: JSONObject): SongsModel? = runCatching {
    SongsModel(
        id = o.getInt("id"),
        title = o.getString("title"),
        album = o.optString("album"),
        singer = o.getString("singer"),
        coverUri = o.optString("coverUri"),
        url = o.getString("url"),
        spotifyTrackId = o.optString("spotifyTrackId"),
        explicit = o.optBoolean("explicit", false),
        durationMs = o.optInt("durationMs", 0),
        artistIds = o.optString("artistIds", ""),
    )
}.getOrNull()

/** Marks [song] liked and caches its full object so backups can export it. */
fun saveLikedSong(context: Context, song: SongsModel) {
    addLikedSongId(context, song.id.toString())
    context.getSharedPreferences(LIKED_SONG_CACHE_PREF, Context.MODE_PRIVATE)
        .edit().putString(song.id.toString(), song.toLikedSongJson().toString()).apply()
}

fun saveLikedSongs(context: Context, songs: List<SongsModel>) {
    songs.forEach { addLikedSongId(context, it.id.toString()) }
    val editor = context.getSharedPreferences(LIKED_SONG_CACHE_PREF, Context.MODE_PRIVATE).edit()
    songs.forEach { editor.putString(it.id.toString(), it.toLikedSongJson().toString()) }
    editor.apply()
}

/** Cached full objects for liked songs, keyed by local song id. */
fun getLikedSongCache(context: Context): Map<Int, SongsModel> {
    val prefs = context.getSharedPreferences(LIKED_SONG_CACHE_PREF, Context.MODE_PRIVATE)
    return prefs.all.entries.mapNotNull { (key, value) ->
        val id = key.toIntOrNull() ?: return@mapNotNull null
        val song = (value as? String)?.let { runCatching { parseLikedSongJson(JSONObject(it)) }.getOrNull() }
            ?: return@mapNotNull null
        id to song
    }.toMap()
}
