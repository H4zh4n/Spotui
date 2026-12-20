package com.music.spotui.util

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.metrolist.spotify.Spotify
import com.music.spotui.data.api.Api
import com.music.spotui.data.api.SpotifySync
import com.music.spotui.data.api.SpotifyTokenProvider
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.BackupPref
import com.music.spotui.data.preferences.FollowedArtistSnapshot
import com.music.spotui.data.preferences.HistoryEntry
import com.music.spotui.data.preferences.LibrarySnapshotPref
import com.music.spotui.data.preferences.LocalTrack
import com.music.spotui.data.preferences.OfflineCollectionsPref
import com.music.spotui.data.preferences.SavedAlbumSnapshot
import com.music.spotui.data.preferences.SpotifyPlaylistSnapshot
import com.music.spotui.data.preferences.addFollowedArtist
import com.music.spotui.data.preferences.addLikedAlbumId
import com.music.spotui.data.preferences.LocalPlaylist
import com.music.spotui.data.preferences.LocalPlaylistPref
import com.music.spotui.data.preferences.StreamQuality
import com.music.spotui.data.preferences.addLikedSongId
import com.music.spotui.data.preferences.getCellularQuality
import com.music.spotui.data.preferences.getCrossfadeMs
import com.music.spotui.data.preferences.getDownloadedSongs
import com.music.spotui.data.preferences.getFollowedArtistNames
import com.music.spotui.data.preferences.getDownloadQuality
import com.music.spotui.data.preferences.getLikedSongCache
import com.music.spotui.data.preferences.getLikedSongIds
import com.music.spotui.data.preferences.getListeningHistory
import com.music.spotui.data.preferences.getLocalTracks
import com.music.spotui.data.preferences.getUpdateRepoUrl
import com.music.spotui.data.preferences.getWifiQuality
import com.music.spotui.data.preferences.isAutoPlayEnabled
import com.music.spotui.data.preferences.isCrossfadeDjMode
import com.music.spotui.data.preferences.isLibraryGridView
import com.music.spotui.data.preferences.isVideoFallbackEnabled
import com.music.spotui.data.preferences.mergeListeningHistory
import com.music.spotui.data.preferences.parseSongFromObj
import com.music.spotui.data.preferences.saveLikedSong
import com.music.spotui.data.preferences.setAutoPlayEnabled
import com.music.spotui.data.preferences.setCellularQuality
import com.music.spotui.data.preferences.setCrossfadeDjMode
import com.music.spotui.data.preferences.setCrossfadeMs
import com.music.spotui.data.preferences.setDownloadQuality
import com.music.spotui.data.preferences.setLibraryGridView
import com.music.spotui.data.preferences.setUpdateRepoUrl
import com.music.spotui.data.preferences.setVideoFallbackEnabled
import com.music.spotui.data.preferences.setWifiQuality
import com.music.spotui.data.preferences.toJsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BackupHelper {
    private const val TAG = "BackupHelper"
    private const val AUTO_BACKUP_FILENAME = "spotui_autobackup.json"

    fun createBackupJson(context: Context): String {
        val root = JSONObject().apply {
            put("app", "spotui")
            put("version", 3)
            put("type", "spotui_backup")
            put("timestamp", System.currentTimeMillis())

            val data = JSONObject().apply {
                // 1. Local Playlists
                val playlistsArray = JSONArray()
                LocalPlaylistPref.getLocalPlaylists(context).forEach { pl ->
                    val plObj = JSONObject().apply {
                        put("id", pl.id)
                        put("name", pl.name)
                        put("coverUri", pl.coverUri)
                        put("createdAt", pl.createdAt)
                        val songsArray = JSONArray()
                        pl.songs.forEach { song ->
                            songsArray.put(JSONObject().apply {
                                put("id", song.id)
                                put("title", song.title)
                                put("album", song.album)
                                put("singer", song.singer)
                                put("coverUri", song.coverUri)
                                put("url", song.url)
                                put("spotifyTrackId", song.spotifyTrackId)
                                put("explicit", song.explicit)
                                put("durationMs", song.durationMs)
                                put("artistIds", song.artistIds)
                            })
                        }
                        put("songs", songsArray)
                    }
                    playlistsArray.put(plObj)
                }
                put("localPlaylists", playlistsArray)

                // 2. Liked Songs: full objects when cached, bare id otherwise
                // so nothing is lost for songs liked before the cache existed.
                val likedArray = JSONArray()
                val likedCache = getLikedSongCache(context)
                getLikedSongIds(context).forEach { id ->
                    val cached = likedCache[id]
                    if (cached != null) likedArray.put(cached.toJsonObject())
                    else likedArray.put(id)
                }
                put("likedSongs", likedArray)

                // 3. Spotify library snapshot (backup v3): playlists, saved
                // albums and followed artists by real Spotify id, seeded when
                // Api fetches the library. Playlist track lists are included
                // for playlists that have been opened.
                val spotifyPlaylistsArray = JSONArray()
                LibrarySnapshotPref.getSpotifyPlaylists(context).forEach { pl ->
                    spotifyPlaylistsArray.put(JSONObject().apply {
                        put("id", pl.id)
                        put("name", pl.name)
                        put("owner", pl.owner)
                        put("ownerId", pl.ownerId)
                        put("coverUri", pl.coverUri)
                        put("owned", pl.owned)
                        val songsArray = JSONArray()
                        pl.songs.forEach { songsArray.put(it.toJsonObject()) }
                        put("songs", songsArray)
                    })
                }
                put("spotifyPlaylists", spotifyPlaylistsArray)

                val savedAlbumsArray = JSONArray()
                LibrarySnapshotPref.getSavedAlbums(context).forEach { album ->
                    savedAlbumsArray.put(JSONObject().apply {
                        put("id", album.id)
                        put("name", album.name)
                        put("artists", album.artists)
                        put("coverUri", album.coverUri)
                    })
                }
                put("savedAlbums", savedAlbumsArray)

                val followedArtistsArray = JSONArray()
                val followedSnapshot = LibrarySnapshotPref.getFollowedArtists(context)
                val followedIds = followedSnapshot.mapTo(HashSet()) { it.id }
                followedSnapshot.forEach { artist ->
                    followedArtistsArray.put(JSONObject().apply {
                        put("id", artist.id)
                        put("name", artist.name)
                        put("coverUri", artist.coverUri)
                    })
                }
                // Artists followed from inside Spotui before the snapshot existed.
                getFollowedArtistNames(context).forEach { (id, name) ->
                    if (id !in followedIds) {
                        followedArtistsArray.put(JSONObject().apply {
                            put("id", id)
                            put("name", name)
                            put("coverUri", "")
                        })
                    }
                }
                put("followedArtists", followedArtistsArray)

                // 4. Downloads: song list only, never file paths or audio.
                // Restore keeps these as a re-download list.
                val downloadedArray = JSONArray()
                getDownloadedSongs(context).forEach { downloadedArray.put(it.toJsonObject()) }
                put("downloadedSongs", downloadedArray)

                val offlineArray = JSONArray()
                OfflineCollectionsPref.getAllOfflineCollections(context).forEach { col ->
                    offlineArray.put(JSONObject().apply {
                        put("id", col.id)
                        put("name", col.name)
                        put("coverUri", col.coverUri)
                        put("artists", col.artists)
                        put("isPlaylist", col.isPlaylist)
                        val songsArray = JSONArray()
                        col.songs.forEach { songsArray.put(it.toJsonObject()) }
                        put("songs", songsArray)
                    })
                }
                put("offlineCollections", offlineArray)

                // 5. Listening history (local stats log).
                val historyArray = JSONArray()
                getListeningHistory(context).forEach { entry ->
                    historyArray.put(JSONObject().apply {
                        put("ts", entry.ts)
                        put("songId", entry.songId)
                        put("title", entry.title)
                        put("singer", entry.singer)
                        put("album", entry.album)
                        put("image", entry.image)
                        put("url", entry.url)
                    })
                }
                put("listeningHistory", historyArray)

                // 6. Local files: metadata only. Content URIs and permissions
                // are device-specific, so restore is a re-import list.
                val localFilesArray = JSONArray()
                getLocalTracks(context).forEach { track ->
                    localFilesArray.put(JSONObject().apply {
                        put("id", track.id)
                        put("title", track.title)
                        put("artist", track.artist)
                        put("album", track.album)
                        put("durationMs", track.durationMs)
                        put("coverUri", track.coverUri)
                        put("reimportNeeded", true)
                    })
                }
                put("localFiles", localFilesArray)

                // 7. Settings
                val settingsObj = JSONObject().apply {
                    put("wifiQuality", getWifiQuality(context).name)
                    put("cellularQuality", getCellularQuality(context).name)
                    put("downloadQuality", getDownloadQuality(context).name)
                    put("crossfadeMs", getCrossfadeMs(context))
                    put("crossfadeDjMode", isCrossfadeDjMode(context))
                    put("videoFallback", isVideoFallbackEnabled(context))
                    put("autoPlay", isAutoPlayEnabled(context))
                    put("libraryGridView", isLibraryGridView(context))
                    put("updateRepoUrl", getUpdateRepoUrl(context))
                }
                put("settings", settingsObj)
            }
            put("data", data)
        }
        return root.toString(2)
    }

    /**
     * Validates if [jsonString] is a genuine Spotui backup file.
     * Returns the root [JSONObject] if valid, or null if invalid.
     */
    fun validateBackupJson(jsonString: String): JSONObject? {
        return runCatching {
            val root = JSONObject(jsonString)
            val app = root.optString("app")
            val type = root.optString("type")
            val version = root.optInt("version", -1)
            if (app == "spotui" && type == "spotui_backup" && version >= 1 && root.has("data")) {
                root
            } else {
                null
            }
        }.getOrNull()
    }

    fun writeBackupToDirectory(context: Context, filename: String, jsonString: String): Boolean {
        val dirUriStr = BackupPref.getDirectoryUri(context) ?: return false
        return runCatching {
            val treeUri = Uri.parse(dirUriStr)
            val dir = DocumentFile.fromTreeUri(context, treeUri) ?: return false
            if (!dir.canWrite()) {
                Log.w(TAG, "Cannot write to directory: $dirUriStr")
                return false
            }

            var file = dir.findFile(filename)
            if (file == null) {
                file = dir.createFile("application/json", filename)
            }
            if (file == null) return false

            context.contentResolver.openOutputStream(file.uri, "wt")?.use { os ->
                os.write(jsonString.toByteArray(Charsets.UTF_8))
                os.flush()
            }
            true
        }.getOrElse {
            Log.e(TAG, "Failed writing backup to directory", it)
            false
        }
    }

    suspend fun performAutoBackup(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (!BackupPref.isAutoBackupEnabled(context)) return@withContext false
        val dirUriStr = BackupPref.getDirectoryUri(context) ?: return@withContext false
        val json = createBackupJson(context)
        val success = writeBackupToDirectory(context, AUTO_BACKUP_FILENAME, json)
        if (success) {
            Log.d(TAG, "Auto-backup performed successfully")
        }
        success
    }

    suspend fun performManualBackup(context: Context): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val dirUriStr = BackupPref.getDirectoryUri(context)
        if (dirUriStr.isNullOrBlank()) {
            return@withContext Pair(false, "Please select a backup folder first")
        }
        val timestampStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val filename = "spotui_backup_$timestampStr.json"
        val json = createBackupJson(context)

        val successManual = writeBackupToDirectory(context, filename, json)
        performAutoBackup(context)

        if (successManual) {
            val folderName = getFolderDisplayName(context, dirUriStr)
            Pair(true, "Backup saved as $filename in $folderName")
        } else {
            Pair(false, "Failed to write backup file to selected directory")
        }
    }

    suspend fun restoreFromFileUri(context: Context, fileUri: Uri): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val jsonString = runCatching {
            context.contentResolver.openInputStream(fileUri)?.use { stream ->
                stream.bufferedReader(Charsets.UTF_8).readText()
            }
        }.getOrNull()

        if (jsonString.isNullOrBlank()) {
            return@withContext Pair(false, "Could not read selected file")
        }

        val root = validateBackupJson(jsonString)
            ?: return@withContext Pair(false, "Invalid backup file: Not a valid Spotui backup")

        runCatching {
            val data = root.getJSONObject("data")
            var restoredPlaylists = 0
            var restoredLiked = 0
            var restoredLibrary = 0

            // 1. Restore Local Playlists
            if (data.has("localPlaylists")) {
                val arr = data.getJSONArray("localPlaylists")
                for (i in 0 until arr.length()) {
                    val plObj = arr.getJSONObject(i)
                    val songsArr = plObj.getJSONArray("songs")
                    val songs = mutableListOf<SongsModel>()
                    for (j in 0 until songsArr.length()) {
                        val s = songsArr.getJSONObject(j)
                        songs.add(SongsModel(
                            id = s.getInt("id"),
                            title = s.getString("title"),
                            album = s.optString("album"),
                            singer = s.getString("singer"),
                            coverUri = s.optString("coverUri"),
                            url = s.getString("url"),
                            spotifyTrackId = s.optString("spotifyTrackId"),
                            explicit = s.optBoolean("explicit", false),
                            durationMs = s.optInt("durationMs", 0),
                            artistIds = s.optString("artistIds", ""),
                        ))
                    }
                    val pl = LocalPlaylist(
                        id = plObj.getString("id"),
                        name = plObj.getString("name"),
                        coverUri = plObj.optString("coverUri"),
                        songs = songs,
                        createdAt = plObj.optLong("createdAt", System.currentTimeMillis())
                    )
                    LocalPlaylistPref.savePlaylist(context, pl)
                    restoredPlaylists++
                }
            }

            // 2. Restore Liked Songs. Backup v2 entries are full song
            // objects; v1 entries are bare local ids. Accept both.
            if (data.has("likedSongs")) {
                val arr = data.getJSONArray("likedSongs")
                for (i in 0 until arr.length()) {
                    val entry = arr.optJSONObject(i)
                    if (entry != null) {
                        parseSongFromObj(entry)?.let { song ->
                            saveLikedSong(context, song)
                            restoredLiked++
                        }
                    } else {
                        addLikedSongId(context, arr.getInt(i).toString())
                        restoredLiked++
                    }
                }
            }

            // 3. Restore Spotify library (backup v3). Entries go back into
            // the local snapshot/prefs and are re-followed/saved on the
            // logged-in account by Spotify id. v1/v2 backups simply have
            // none of these fields.
            val libraryUris = mutableListOf<String>()

            if (data.has("spotifyPlaylists")) {
                val arr = data.getJSONArray("spotifyPlaylists")
                val snapshots = mutableListOf<SpotifyPlaylistSnapshot>()
                for (i in 0 until arr.length()) {
                    parsePlaylistSnapshot(arr.getJSONObject(i))?.let { snapshots.add(it) }
                }
                LibrarySnapshotPref.mergeSpotifyPlaylists(context, snapshots)
                snapshots.forEach { libraryUris.add("spotify:playlist:${it.id}") }
                restoredLibrary += snapshots.size

                // Owned playlists cannot be re-owned on another account (or
                // while logged out), so keep their track snapshot as a local
                // copy then. Same account: following is enough, no duplicate.
                val currentUserId = if (SpotifyTokenProvider.ensureToken(context)) {
                    Spotify.me().getOrNull()?.id
                } else {
                    null
                }
                snapshots.filter { it.owned && it.songs.isNotEmpty() }.forEach { pl ->
                    val differentAccount = currentUserId == null ||
                        (pl.ownerId.isNotBlank() && currentUserId != pl.ownerId)
                    val localId = "local_pl_backup_${pl.id}"
                    if (differentAccount &&
                        LocalPlaylistPref.getLocalPlaylist(context, localId) == null
                    ) {
                        LocalPlaylistPref.savePlaylist(
                            context,
                            LocalPlaylist(
                                id = localId,
                                name = pl.name.ifBlank { "Restored playlist" },
                                coverUri = pl.coverUri,
                                songs = pl.songs,
                            ),
                        )
                        restoredPlaylists++
                    }
                }
            }

            if (data.has("savedAlbums")) {
                val arr = data.getJSONArray("savedAlbums")
                val snapshots = mutableListOf<SavedAlbumSnapshot>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id")
                    if (id.isNotBlank()) {
                        snapshots.add(
                            SavedAlbumSnapshot(
                                id = id,
                                name = o.optString("name"),
                                artists = o.optString("artists"),
                                coverUri = o.optString("coverUri"),
                            )
                        )
                    }
                }
                LibrarySnapshotPref.mergeSavedAlbums(context, snapshots)
                snapshots.forEach { album ->
                    libraryUris.add("spotify:album:${album.id}")
                    // Local liked-album record uses the same stable hash id
                    // Api assigns album models.
                    addLikedAlbumId(
                        context,
                        ("album:${album.id}".hashCode() and 0x7fffffff).toString(),
                    )
                }
                restoredLibrary += snapshots.size
            }

            if (data.has("followedArtists")) {
                val arr = data.getJSONArray("followedArtists")
                val snapshots = mutableListOf<FollowedArtistSnapshot>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id")
                    if (id.isNotBlank()) {
                        snapshots.add(
                            FollowedArtistSnapshot(
                                id = id,
                                name = o.optString("name"),
                                coverUri = o.optString("coverUri"),
                            )
                        )
                    }
                }
                LibrarySnapshotPref.mergeFollowedArtists(context, snapshots)
                snapshots.forEach { artist ->
                    libraryUris.add("spotify:artist:${artist.id}")
                    addFollowedArtist(context, artist.id, artist.name)
                }
                restoredLibrary += snapshots.size
            }

            SpotifySync.restoreLibraryItems(context, libraryUris)

            // 4. Downloads restore as a re-download list, never as fake
            // downloaded state (the audio files are not in the backup).
            if (data.has("downloadedSongs")) {
                val arr = data.getJSONArray("downloadedSongs")
                val songs = mutableListOf<SongsModel>()
                for (i in 0 until arr.length()) {
                    parseSongFromObj(arr.getJSONObject(i))?.let { songs.add(it) }
                }
                if (songs.isNotEmpty()) {
                    LibrarySnapshotPref.mergeRedownloadSongs(context, songs)
                    val localId = "local_pl_redownload"
                    val existing = LocalPlaylistPref.getLocalPlaylist(context, localId)
                    val mergedSongs = ((existing?.songs ?: emptyList()) + songs)
                        .distinctBy { it.id }
                    LocalPlaylistPref.savePlaylist(
                        context,
                        LocalPlaylist(
                            id = localId,
                            name = "Downloads (re-download)",
                            coverUri = existing?.coverUri
                                ?: mergedSongs.firstOrNull()?.coverUri ?: "",
                            songs = mergedSongs,
                            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                        ),
                    )
                }
            }

            if (data.has("offlineCollections")) {
                val arr = data.getJSONArray("offlineCollections")
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val songsArr = o.optJSONArray("songs") ?: JSONArray()
                    val songs = mutableListOf<SongsModel>()
                    for (j in 0 until songsArr.length()) {
                        parseSongFromObj(songsArr.getJSONObject(j))?.let { songs.add(it) }
                    }
                    OfflineCollectionsPref.saveCollection(
                        context,
                        id = o.getString("id"),
                        name = o.optString("name"),
                        coverUri = o.optString("coverUri"),
                        artists = o.optString("artists"),
                        isPlaylist = o.optBoolean("isPlaylist", true),
                        songs = songs,
                    )
                }
            }

            // 5. Listening history merges without duplicates.
            if (data.has("listeningHistory")) {
                val arr = data.getJSONArray("listeningHistory")
                val entries = mutableListOf<HistoryEntry>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    entries.add(
                        HistoryEntry(
                            ts = o.optLong("ts"),
                            songId = o.optInt("songId", -1),
                            title = o.optString("title"),
                            singer = o.optString("singer"),
                            album = o.optString("album"),
                            image = o.optString("image"),
                            url = o.optString("url"),
                        )
                    )
                }
                mergeListeningHistory(context, entries)
            }

            // 6. Local files restore as metadata only, for re-import.
            if (data.has("localFiles")) {
                val arr = data.getJSONArray("localFiles")
                val tracks = mutableListOf<LocalTrack>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    tracks.add(
                        LocalTrack(
                            id = o.optInt("id"),
                            uri = "",
                            title = o.optString("title"),
                            artist = o.optString("artist"),
                            album = o.optString("album"),
                            durationMs = o.optInt("durationMs"),
                            coverUri = o.optString("coverUri"),
                        )
                    )
                }
                LibrarySnapshotPref.mergeLocalFilesMetadata(context, tracks)
            }

            // 7. Restore Settings
            if (data.has("settings")) {
                val s = data.getJSONObject("settings")
                if (s.has("wifiQuality")) runCatching { setWifiQuality(context, StreamQuality.valueOf(s.getString("wifiQuality"))) }
                if (s.has("cellularQuality")) runCatching { setCellularQuality(context, StreamQuality.valueOf(s.getString("cellularQuality"))) }
                if (s.has("downloadQuality")) runCatching { setDownloadQuality(context, StreamQuality.valueOf(s.getString("downloadQuality"))) }
                if (s.has("crossfadeMs")) setCrossfadeMs(context, s.getInt("crossfadeMs"))
                if (s.has("crossfadeDjMode")) setCrossfadeDjMode(context, s.getBoolean("crossfadeDjMode"))
                if (s.has("videoFallback")) setVideoFallbackEnabled(context, s.getBoolean("videoFallback"))
                if (s.has("autoPlay")) setAutoPlayEnabled(context, s.getBoolean("autoPlay"))
                if (s.has("libraryGridView")) setLibraryGridView(context, s.getBoolean("libraryGridView"))
                if (s.has("updateRepoUrl")) setUpdateRepoUrl(context, s.getString("updateRepoUrl"))
            }

            Api.HomeCache.clear()
            Pair(
                true,
                "Restored $restoredPlaylists playlist(s), $restoredLiked liked song(s) " +
                    "and $restoredLibrary library item(s)!",
            )
        }.getOrElse { e ->
            Log.e(TAG, "Error restoring backup", e)
            Pair(false, "Failed to restore backup: ${e.message}")
        }
    }

    private fun parsePlaylistSnapshot(o: JSONObject): SpotifyPlaylistSnapshot? = runCatching {
        val id = o.optString("id")
        if (id.isBlank()) return@runCatching null
        val songsArr = o.optJSONArray("songs") ?: JSONArray()
        val songs = mutableListOf<SongsModel>()
        for (i in 0 until songsArr.length()) {
            parseSongFromObj(songsArr.getJSONObject(i))?.let { songs.add(it) }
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

    fun getFolderDisplayName(context: Context, dirUriStr: String?): String {
        if (dirUriStr.isNullOrBlank()) return "Not configured"
        return runCatching {
            val uri = Uri.parse(dirUriStr)
            val doc = DocumentFile.fromTreeUri(context, uri)
            doc?.name ?: uri.lastPathSegment ?: "Selected Folder"
        }.getOrDefault("Selected Folder")
    }
}
