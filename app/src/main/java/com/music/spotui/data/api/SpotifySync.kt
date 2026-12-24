package com.music.spotui.data.api

import android.content.Context
import android.util.Log
import com.metrolist.spotify.Spotify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Fire-and-forget mirroring of local library actions to the user's REAL Spotify
 * account (web-player token): liking a song, saving an album, following an
 * artist or saving a playlist here shows up in Spotify itself. Failures are
 * logged, never surfaced — the local action already succeeded.
 */
object SpotifySync {

    private const val TAG = "SpotifySync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun setTrackSaved(context: Context, trackId: String, saved: Boolean) =
        setSaved(context, trackId, "spotify:track:$trackId", saved)

    fun setAlbumSaved(context: Context, albumId: String, saved: Boolean) =
        setSaved(context, albumId, "spotify:album:$albumId", saved)

    fun setArtistFollowed(context: Context, artistId: String, followed: Boolean) =
        setSaved(context, artistId, "spotify:artist:$artistId", followed)

    fun setPlaylistFollowed(
        context: Context,
        playlistId: String,
        followed: Boolean,
        onDone: (Boolean) -> Unit = {},
    ) {
        val cleanId = Api.HomeCache.cleanId(playlistId)
        setSaved(context, cleanId, "spotify:playlist:$cleanId", followed, onDone)
    }

    enum class PlaylistLibraryState { SAVED, NOT_SAVED, OWNED, UNKNOWN }

    /**
     * Whether [playlistId] is already in the user's Spotify library. Playlists
     * the user created are reported separately so the UI does not offer to
     * remove (delete) them with the save toggle.
     */
    suspend fun playlistLibraryState(
        context: Context,
        playlistId: String,
    ): PlaylistLibraryState {
        val cleanId = Api.HomeCache.cleanId(playlistId)
        if (cleanId.isBlank() || cleanId.startsWith("local_pl_")) {
            return PlaylistLibraryState.UNKNOWN
        }
        if (!SpotifyTokenProvider.ensureToken(context.applicationContext)) {
            return PlaylistLibraryState.UNKNOWN
        }
        var offset = 0
        while (true) {
            val page = Spotify.myPlaylists(limit = 50, offset = offset).getOrNull()
                ?: return PlaylistLibraryState.UNKNOWN
            val playlist = page.items.firstOrNull {
                Api.HomeCache.cleanId(it.id) == cleanId ||
                    Api.HomeCache.cleanId(it.uri.orEmpty()) == cleanId
            }
            if (playlist != null) {
                val ownerId = playlist.owner?.id.orEmpty()
                val userId = if (ownerId.isBlank()) "" else Spotify.me().getOrNull()?.id.orEmpty()
                return if (ownerId.isNotBlank() && ownerId == userId) {
                    PlaylistLibraryState.OWNED
                } else {
                    PlaylistLibraryState.SAVED
                }
            }
            offset += page.items.size
            if (page.items.isEmpty() || offset >= page.total) {
                return PlaylistLibraryState.NOT_SAVED
            }
        }
    }

    private fun setSaved(
        context: Context,
        id: String,
        uri: String,
        saved: Boolean,
        onDone: (Boolean) -> Unit = {},
    ) {
        if (id.isBlank()) { onDone(false); return }
        val app = context.applicationContext
        scope.launch {
            if (!SpotifyTokenProvider.ensureToken(app)) {
                Log.w(TAG, "no token — skipped syncing $uri saved=$saved")
                onDone(false)
                return@launch
            }
            val result =
                if (saved) Spotify.addToLibrary(listOf(uri))
                else Spotify.removeFromLibrary(listOf(uri))
            result.fold(
                onSuccess = {
                    Log.d(TAG, "synced $uri saved=$saved")
                    Api.HomeCache.library = null
                    onDone(true)
                },
                onFailure = {
                    Log.w(TAG, "failed syncing $uri saved=$saved", it)
                    onDone(false)
                },
            )
        }
    }

    /** Adds a track to one of the user's playlists on Spotify itself. */
    fun addTrackToPlaylist(context: Context, playlistId: String, trackId: String, onDone: (Boolean) -> Unit = {}) {
        if (playlistId.isBlank() || trackId.isBlank()) { onDone(false); return }
        val app = context.applicationContext
        scope.launch {
            val ok = SpotifyTokenProvider.ensureToken(app) &&
                Spotify.addTracksToPlaylist(playlistId, listOf("spotify:track:$trackId")).isSuccess
            if (ok) {
                membershipCache[playlistId]?.add(trackId)
                Api.HomeCache.invalidatePlaylist(playlistId)
            }
            if (!ok) Log.w(TAG, "failed adding track $trackId to playlist $playlistId")
            onDone(ok)
        }
    }

    /** Removes every occurrence of a track from one of the user's playlists on
     *  Spotify itself (resolves the playlist-scoped item uids first). */
    fun removeTrackFromPlaylist(context: Context, playlistId: String, trackId: String, onDone: (Boolean) -> Unit = {}) {
        if (playlistId.isBlank() || trackId.isBlank()) { onDone(false); return }
        val app = context.applicationContext
        scope.launch {
            if (!SpotifyTokenProvider.ensureToken(app)) { onDone(false); return@launch }
            val uri = "spotify:track:$trackId"
            val refs = Spotify.playlistTracks(playlistId, limit = 100).getOrNull()
                ?.items.orEmpty()
                .filter { it.track?.id == trackId || it.track?.uri == uri }
                .mapNotNull { pt -> pt.uid?.let { Spotify.PlaylistItemRef(uri = uri, uid = it) } }
            val ok = refs.isNotEmpty() &&
                Spotify.removeTracksFromPlaylist(playlistId, refs).isSuccess
            if (ok) {
                membershipCache[playlistId]?.remove(trackId)
                Api.HomeCache.invalidatePlaylist(playlistId)
            }
            if (!ok) Log.w(TAG, "failed removing track $trackId from playlist $playlistId")
            onDone(ok)
        }
    }

    /** Creates a new playlist on Spotify and adds the track to it. */
    fun createPlaylistWithTrack(context: Context, name: String, trackId: String, public: Boolean = false, onDone: (Boolean) -> Unit = {}) {
        if (name.isBlank()) { onDone(false); return }
        val app = context.applicationContext
        scope.launch {
            if (!SpotifyTokenProvider.ensureToken(app)) { onDone(false); return@launch }
            val playlist = Spotify.createPlaylist(name, public).getOrNull()
            if (playlist == null || playlist.id.isBlank()) {
                Log.w(TAG, "createPlaylist '$name' failed"); onDone(false); return@launch
            }
            val ok = trackId.isBlank() ||
                Spotify.addTracksToPlaylist(playlist.id, listOf("spotify:track:$trackId")).isSuccess
            if (ok && trackId.isNotBlank()) {
                membershipCache[playlist.id] = mutableSetOf(trackId)
            }
            onDone(ok)
        }
    }

    // ── Playlist membership (which playlists contain a track) ──
    // Cached per playlist for the app session so the "Saved in" sheet can show
    // check marks without re-fetching on every open.
    private val membershipCache = ConcurrentHashMap<String, MutableSet<String>>()

    /** Track ids contained in [playlistId] (first call fetches, then cached). */
    suspend fun playlistTrackIds(context: Context, playlistId: String): Set<String> {
        membershipCache[playlistId]?.let { return it }
        if (!SpotifyTokenProvider.ensureToken(context.applicationContext)) return emptySet()
        val ids = Spotify.playlistTracks(playlistId, limit = 100).getOrNull()
            ?.items.orEmpty()
            .mapNotNull { it.track?.id?.ifBlank { null } }
            .toMutableSet()
        val set = ConcurrentHashMap.newKeySet<String>().apply { addAll(ids) }
        membershipCache[playlistId] = set
        return set
    }
}
