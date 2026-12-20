package com.music.spotui.data.preferences

import android.content.Context
import com.music.spotui.data.entity.SongsModel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent snapshot of the user's Spotify library (playlists, saved albums,
 * followed artists), seeded whenever Api already fetches that data. Backup v3
 * exports this snapshot so a restore can re-follow/save everything by its real
 * Spotify id, even on a different account. Playlist track lists are added when
 * a playlist is opened, so owned playlists can also be recreated locally.
 */
data class SpotifyPlaylistSnapshot(
    val id: String,
    val name: String,
    val owner: String,
    val ownerId: String,
    val coverUri: String,
    val owned: Boolean,
    val songs: List<SongsModel> = emptyList(),
)

data class SavedAlbumSnapshot(
    val id: String,
    val name: String,
    val artists: String,
    val coverUri: String,
)

data class FollowedArtistSnapshot(
    val id: String,
    val name: String,
    val coverUri: String,
)

object LibrarySnapshotPref {
    private const val PREF = "LibrarySnapshot"
    private const val KEY_PLAYLISTS = "spotifyPlaylists"
    private const val KEY_ALBUMS = "savedAlbums"
    private const val KEY_ARTISTS = "followedArtists"
    private const val KEY_REDOWNLOAD = "redownloadSongs"
    private const val KEY_LOCAL_FILES = "localFilesMetadata"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ── Spotify playlists ──

    private fun SpotifyPlaylistSnapshot.toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("owner", owner)
        put("ownerId", ownerId)
        put("coverUri", coverUri)
        put("owned", owned)
        val songArray = JSONArray()
        songs.forEach { songArray.put(it.toJsonObject()) }
        put("songs", songArray)
    }

    private fun parsePlaylistSnapshot(o: JSONObject): SpotifyPlaylistSnapshot? = runCatching {
        val id = o.optString("id")
        if (id.isBlank()) return@runCatching null
        val songArray = o.optJSONArray("songs") ?: JSONArray()
        val songs = mutableListOf<SongsModel>()
        for (i in 0 until songArray.length()) {
            parseSongFromObj(songArray.getJSONObject(i))?.let { songs.add(it) }
        }
        SpotifyPlaylistSnapshot(
            id = id,
            name = o.optString("name"),
            owner = o.optString("owner"),
            ownerId = o.optString("ownerId"),
            coverUri = o.optString("coverUri"),
            owned = o.optBoolean("owned", false),
            songs = songs,
        )
    }.getOrNull()

    fun getSpotifyPlaylists(context: Context): List<SpotifyPlaylistSnapshot> {
        val raw = prefs(context).getString(KEY_PLAYLISTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { parsePlaylistSnapshot(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    private fun saveSpotifyPlaylists(context: Context, playlists: List<SpotifyPlaylistSnapshot>) {
        val arr = JSONArray()
        playlists.forEach { arr.put(it.toJsonObject()) }
        prefs(context).edit().putString(KEY_PLAYLISTS, arr.toString()).apply()
    }

    /** Seed playlist metadata from the library fetch, keeping any track snapshot. */
    fun saveSpotifyPlaylistMetadata(context: Context, playlists: List<SpotifyPlaylistSnapshot>) {
        if (playlists.isEmpty()) return
        val existing = getSpotifyPlaylists(context).associateBy { it.id }
        val merged = playlists.map { fresh ->
            val old = existing[fresh.id]
            if (old != null && fresh.songs.isEmpty()) fresh.copy(songs = old.songs) else fresh
        }
        // Keep snapshots the latest fetch did not return (e.g. restored entries
        // not yet re-followed) instead of dropping them from the next backup.
        val freshIds = merged.mapTo(HashSet()) { it.id }
        saveSpotifyPlaylists(context, merged + existing.values.filter { it.id !in freshIds })
    }

    /** Add/replace the track snapshot for one playlist when it is opened. */
    fun saveSpotifyPlaylistSongs(context: Context, playlistId: String, songs: List<SongsModel>) {
        if (playlistId.isBlank()) return
        val existing = getSpotifyPlaylists(context).toMutableList()
        val index = existing.indexOfFirst { it.id == playlistId }
        if (index >= 0) {
            existing[index] = existing[index].copy(songs = songs)
        } else {
            existing.add(
                SpotifyPlaylistSnapshot(
                    id = playlistId, name = "", owner = "", ownerId = "",
                    coverUri = songs.firstOrNull()?.coverUri ?: "", owned = false,
                    songs = songs,
                )
            )
        }
        saveSpotifyPlaylists(context, existing)
    }

    /** Merge restored playlists into the snapshot, de-duplicating by Spotify id. */
    fun mergeSpotifyPlaylists(context: Context, restored: List<SpotifyPlaylistSnapshot>) {
        if (restored.isEmpty()) return
        val existing = getSpotifyPlaylists(context).associateBy { it.id }.toMutableMap()
        restored.forEach { entry ->
            val old = existing[entry.id]
            existing[entry.id] = when {
                old == null -> entry
                entry.songs.isEmpty() && old.songs.isNotEmpty() -> entry.copy(songs = old.songs)
                entry.name.isBlank() && old.name.isNotBlank() ->
                    old.copy(songs = entry.songs.ifEmpty { old.songs })
                else -> entry
            }
        }
        saveSpotifyPlaylists(context, existing.values.toList())
    }

    // ── Saved albums ──

    private fun SavedAlbumSnapshot.toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("artists", artists)
        put("coverUri", coverUri)
    }

    private fun parseAlbumSnapshot(o: JSONObject): SavedAlbumSnapshot? = runCatching {
        val id = o.optString("id")
        if (id.isBlank()) return@runCatching null
        SavedAlbumSnapshot(
            id = id,
            name = o.optString("name"),
            artists = o.optString("artists"),
            coverUri = o.optString("coverUri"),
        )
    }.getOrNull()

    fun getSavedAlbums(context: Context): List<SavedAlbumSnapshot> {
        val raw = prefs(context).getString(KEY_ALBUMS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { parseAlbumSnapshot(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    private fun saveSavedAlbums(context: Context, albums: List<SavedAlbumSnapshot>) {
        val arr = JSONArray()
        albums.forEach { arr.put(it.toJsonObject()) }
        prefs(context).edit().putString(KEY_ALBUMS, arr.toString()).apply()
    }

    fun saveSavedAlbumMetadata(context: Context, albums: List<SavedAlbumSnapshot>) {
        if (albums.isEmpty()) return
        val freshIds = albums.mapTo(HashSet()) { it.id }
        val kept = getSavedAlbums(context).filter { it.id !in freshIds }
        saveSavedAlbums(context, albums + kept)
    }

    fun mergeSavedAlbums(context: Context, restored: List<SavedAlbumSnapshot>) {
        if (restored.isEmpty()) return
        val existing = getSavedAlbums(context).associateBy { it.id }.toMutableMap()
        restored.forEach { existing[it.id] = it }
        saveSavedAlbums(context, existing.values.toList())
    }

    // ── Followed artists ──

    private fun FollowedArtistSnapshot.toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("coverUri", coverUri)
    }

    private fun parseArtistSnapshot(o: JSONObject): FollowedArtistSnapshot? = runCatching {
        val id = o.optString("id")
        if (id.isBlank()) return@runCatching null
        FollowedArtistSnapshot(
            id = id,
            name = o.optString("name"),
            coverUri = o.optString("coverUri"),
        )
    }.getOrNull()

    fun getFollowedArtists(context: Context): List<FollowedArtistSnapshot> {
        val raw = prefs(context).getString(KEY_ARTISTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { parseArtistSnapshot(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    private fun saveFollowedArtists(context: Context, artists: List<FollowedArtistSnapshot>) {
        val arr = JSONArray()
        artists.forEach { arr.put(it.toJsonObject()) }
        prefs(context).edit().putString(KEY_ARTISTS, arr.toString()).apply()
    }

    fun saveFollowedArtistMetadata(context: Context, artists: List<FollowedArtistSnapshot>) {
        if (artists.isEmpty()) return
        val freshIds = artists.mapTo(HashSet()) { it.id }
        val kept = getFollowedArtists(context).filter { it.id !in freshIds }
        saveFollowedArtists(context, artists + kept)
    }

    fun mergeFollowedArtists(context: Context, restored: List<FollowedArtistSnapshot>) {
        if (restored.isEmpty()) return
        val existing = getFollowedArtists(context).associateBy { it.id }.toMutableMap()
        restored.forEach { existing[it.id] = it }
        saveFollowedArtists(context, existing.values.toList())
    }

    // ── Re-download list (restored downloads; audio itself is not in a backup) ──

    fun getRedownloadSongs(context: Context): List<SongsModel> {
        val raw = prefs(context).getString(KEY_REDOWNLOAD, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { parseSongFromObj(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    fun mergeRedownloadSongs(context: Context, songs: List<SongsModel>) {
        if (songs.isEmpty()) return
        val merged = (getRedownloadSongs(context) + songs).distinctBy { it.id }
        val arr = JSONArray()
        merged.forEach { arr.put(it.toJsonObject()) }
        prefs(context).edit().putString(KEY_REDOWNLOAD, arr.toString()).apply()
    }

    // ── Local-file metadata (re-import list; content URIs are device-specific) ──

    fun getLocalFilesMetadata(context: Context): List<LocalTrack> {
        val raw = prefs(context).getString(KEY_LOCAL_FILES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                LocalTrack(
                    id = o.optInt("id"),
                    uri = "",
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    album = o.optString("album"),
                    durationMs = o.optInt("durationMs"),
                    coverUri = o.optString("coverUri"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun mergeLocalFilesMetadata(context: Context, tracks: List<LocalTrack>) {
        if (tracks.isEmpty()) return
        val merged = (getLocalFilesMetadata(context) + tracks)
            .distinctBy { "${it.title.lowercase()}|${it.artist.lowercase()}|${it.durationMs}" }
        val arr = JSONArray()
        merged.forEach { track ->
            arr.put(JSONObject().apply {
                put("id", track.id)
                put("title", track.title)
                put("artist", track.artist)
                put("album", track.album)
                put("durationMs", track.durationMs)
                put("coverUri", track.coverUri)
                put("reimportNeeded", true)
            })
        }
        prefs(context).edit().putString(KEY_LOCAL_FILES, arr.toString()).apply()
    }
}
