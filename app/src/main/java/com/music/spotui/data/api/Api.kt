package com.music.spotui.data.api

import android.content.Context
import android.util.Log
import com.metrolist.spotify.Spotify
import com.metrolist.spotify.models.SpotifyAlbum
import com.metrolist.spotify.models.SpotifyArtist
import com.metrolist.spotify.models.SpotifyTrack
import com.music.spotui.data.entity.AlbumsModel
import com.music.spotui.data.entity.PodcastModel
import com.music.spotui.data.entity.ArtistOverviewModel
import com.music.spotui.data.entity.ArtistTrackUi
import com.metrolist.spotify.models.SpotifyHomeFeedItem
import com.music.spotui.data.entity.ArtistsModel
import com.music.spotui.data.entity.HomeFeedModel
import com.music.spotui.data.entity.HomeItem
import com.music.spotui.data.entity.HomeSection
import com.music.spotui.data.entity.SearchResults
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.PlaylistSortOption
import com.music.spotui.data.preferences.getPlaylistSortOption
import com.music.spotui.data.preferences.isPlaylistSortDescending
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject

/**
 * Spotify-backed replacement for the original Firebase Firestore data source.
 * Preserves the original `Flow<Response<List<...>>>` contract so the existing
 * ViewModels / UI keep working unchanged.
 *
 * Metadata (albums, artists, songs) comes from Spotify's web API; actual audio
 * is resolved from YouTube at playback time (see SongPlayer), so [SongsModel.url]
 * carries a stable playback key with the Spotify id plus the title/artist search
 * text, rather than a direct stream URL.
 */
class Api @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private fun stableId(key: String): Int = key.hashCode() and 0x7fffffff

    /** Keep the backup library snapshot's track list for [playlistId] current. */
    private fun seedPlaylistSnapshot(playlistId: String, songs: List<SongsModel>) {
        if (playlistId.isBlank() || playlistId.startsWith("local_pl_")) return
        com.music.spotui.data.preferences.LibrarySnapshotPref
            .saveSpotifyPlaylistSongs(context, playlistId, songs)
    }

    /**
     * Process-level cache for the Home feeds. The Home ViewModel is recreated on
     * every navigation back to Home and would otherwise re-hit the network each
     * time (slow). Once loaded we emit the cached result instantly, then refresh
     * in the background so the list stays fresh without blocking the UI.
     */
    companion object HomeCache {
        /** Sentinel id for the special pinned "Liked Songs" library entry. */
        const val LIKED_SONGS_ID = "liked-songs"
        /** Sentinel id for the special pinned "Downloaded" library entry. */
        const val DOWNLOADS_ID = "downloaded-offline"

        @Volatile var albums: List<AlbumsModel>? = null
        @Volatile var artists: List<ArtistsModel>? = null
        @Volatile var home: HomeFeedModel? = null
        @Volatile var library: List<com.music.spotui.data.entity.LibraryEntry>? = null
        /** Logged-in Spotify user id, for telling owned playlists from followed. */
        @Volatile var userId: String? = null

        private val playlistSongsCache = java.util.concurrent.ConcurrentHashMap<String, List<SongsModel>>()
        private val playlistDetailCache = java.util.concurrent.ConcurrentHashMap<String, AlbumsModel>()

        fun getPlaylistSongs(id: String): List<SongsModel>? = playlistSongsCache[cleanId(id)]
        fun setPlaylistSongs(id: String, songs: List<SongsModel>) {
            playlistSongsCache[cleanId(id)] = songs
        }
        fun getPlaylistDetail(id: String): AlbumsModel? = playlistDetailCache[cleanId(id)]
        fun setPlaylistDetail(id: String, album: AlbumsModel) {
            playlistDetailCache[cleanId(id)] = album
        }
        fun invalidatePlaylist(id: String) {
            val key = cleanId(id)
            playlistSongsCache.remove(key)
            playlistDetailCache.remove(key)
        }

        fun cleanId(id: String): String =
            id.removePrefix("spotify:playlist:")
              .removePrefix("spotify:album:")
              .removePrefix("playlist:")
              .removePrefix("album:")
              .trim()

        /** Drop all cached feeds (e.g. on logout / account switch). */
        fun clear() {
            albums = null; artists = null; home = null; library = null; userId = null
            playlistSongsCache.clear()
            playlistDetailCache.clear()
        }
    }

    private fun SpotifyTrack.toSongModel(): SongsModel {
        val singer = artists.joinToString(", ") { it.name }
        val cover = album?.images?.firstOrNull()?.url ?: ""
        isrc?.takeIf { it.isNotBlank() }?.let {
            com.music.spotui.di.SongPlayer.registerIsrc(id, it)
        }
        return SongsModel(
            id = stableId("track:$id"),
            title = name.take(128),
            album = album?.name ?: "",
            singer = singer,
            coverUri = cover,
            // Playback resolves the search text in this key against YouTube, but
            // keeps the Spotify id in the cache key so same-named tracks do not
            // reuse each other's stream.
            url = com.music.spotui.di.SongPlayer.buildSpotifyPlayQuery(id, name, singer),
            spotifyTrackId = id,
            explicit = explicit,
            durationMs = durationMs,
            artistIds = artists.joinToString(",") { it.id.orEmpty() },
        )
    }

    private fun SpotifyAlbum.toAlbumModel(): AlbumsModel = AlbumsModel(
        id = stableId("album:$id"),
        artists = artists.joinToString(", ") { it.name },
        coverUri = images.firstOrNull()?.url ?: "",
        name = name,
        time = releaseDate ?: "",
        type = albumType.orEmpty(),
    )

    private fun SpotifyArtist.toArtistModel(): ArtistsModel = ArtistsModel(
        name = name,
        coverUri = images.firstOrNull()?.url ?: "",
        id = id,
    )

    suspend fun getAlbums(): Flow<Response<List<AlbumsModel>>> = flow {
        HomeCache.albums?.let { emit(Response.Success(it)) } ?: emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            if (HomeCache.albums == null) emit(Response.Error("Spotify not authenticated — set sp_dc cookie"))
            return@flow
        }
        Spotify.newReleases(limit = 20).fold(
            onSuccess = { resp ->
                val list = resp.albums?.items.orEmpty().map { it.toAlbumModel() }
                HomeCache.albums = list
                emit(Response.Success(list))
            },
            onFailure = {
                Log.e("Api", "getAlbums failed", it)
                if (HomeCache.albums == null) emit(Response.Error(it.message ?: "error"))
            },
        )
    }

    /** Artists the user follows on Spotify (library "Artists" filter). */
    suspend fun getFollowedArtists(): List<ArtistsModel> {
        if (!SpotifyTokenProvider.ensureToken(context)) return emptyList()
        return fetchAllPages { offset -> Spotify.myArtists(limit = 50, offset = offset) }
            .map { it.toArtistModel() }
            .also { artists ->
                if (artists.isEmpty()) Log.d("Api", "getFollowedArtists: none")
                // Seed the backup snapshot with real artist ids, including
                // artists followed outside Spotui.
                com.music.spotui.data.preferences.LibrarySnapshotPref
                    .saveFollowedArtistMetadata(
                        context,
                        artists.filter { it.id.isNotBlank() }.map {
                            com.music.spotui.data.preferences.FollowedArtistSnapshot(
                                id = it.id, name = it.name, coverUri = it.coverUri,
                            )
                        },
                    )
                artists.forEach {
                    com.music.spotui.data.preferences.addFollowedArtist(context, it.id, it.name)
                }
            }
    }

    suspend fun getArtists(): Flow<Response<List<ArtistsModel>>> = flow {
        HomeCache.artists?.let { emit(Response.Success(it)) } ?: emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            if (HomeCache.artists == null) emit(Response.Error("Spotify not authenticated — set sp_dc cookie"))
            return@flow
        }
        Spotify.topArtists(limit = 20).fold(
            onSuccess = { paging ->
                val list = paging.items.map { it.toArtistModel() }
                HomeCache.artists = list
                emit(Response.Success(list))
            },
            onFailure = {
                Log.e("Api", "getArtists failed", it)
                if (HomeCache.artists == null) emit(Response.Error(it.message ?: "error"))
            },
        )
    }

    suspend fun getSongs(): Flow<Response<List<SongsModel>>> = flow {
        emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        Spotify.topTracks(limit = 50).fold(
            onSuccess = { paging -> emit(Response.Success(paging.items.map { it.toSongModel() })) },
            onFailure = { Log.e("Api", "getSongs failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /**
     * Personalized Spotify home feed (the `home` GQL operation) — the real
     * landing page: "Your top mixes", "Jump back in", "Your favorite artists",
     * etc. Process-cached like the other home feeds for instant re-entry.
     */
    suspend fun getHomeFeed(): Flow<Response<HomeFeedModel>> = flow {
        HomeCache.home?.let { emit(Response.Success(it)) } ?: emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            if (HomeCache.home == null) emit(Response.Error("Spotify not authenticated — set sp_dc cookie"))
            return@flow
        }
        Spotify.home(sectionItemsLimit = 20).fold(
            onSuccess = { feed ->
                val sections = feed.sections.mapNotNull { section ->
                    // The GQL feed can repeat an item inside one section (and
                    // repeat whole sections, e.g. two "New releases" rows) —
                    // that showed up as duplicated album cards on Home.
                    val items = section.items
                        .distinctBy { it.uri }
                        .mapNotNull { it.toHomeItem() }
                        .distinctBy { item ->
                            when (item) {
                                is HomeItem.Playlist -> "playlist:" + (cleanId(item.id).ifBlank { item.name.trim().lowercase() })
                                is HomeItem.Album -> "album:" + item.name.trim().lowercase() + "|" + item.artists.trim().lowercase()
                                is HomeItem.Artist -> "artist:" + (cleanId(item.id).ifBlank { item.name.trim().lowercase() })
                            }
                        }
                    if (items.isEmpty()) null
                    else HomeSection(title = section.title ?: "", items = items)
                }.distinctBy { it.title.lowercase().ifBlank { it.hashCode().toString() } }
                val model = HomeFeedModel(greeting = feed.greeting ?: "", sections = sections)
                HomeCache.home = model
                emit(Response.Success(model))
            },
            onFailure = {
                Log.e("Api", "getHomeFeed failed", it)
                if (HomeCache.home == null) emit(Response.Error(it.message ?: "error"))
            },
        )
    }

    private fun SpotifyHomeFeedItem.toHomeItem(): HomeItem? = when (this) {
        is SpotifyHomeFeedItem.Album -> HomeItem.Album(
            name = name,
            imageUrl = imageUrl ?: "",
            subtitle = artists.joinToString(", ") { it.name }.ifBlank { "Album" },
            artists = artists.joinToString(", ") { it.name },
        )
        is SpotifyHomeFeedItem.Artist -> HomeItem.Artist(
            name = name,
            imageUrl = imageUrl ?: "",
            id = id,
        )
        is SpotifyHomeFeedItem.Playlist -> HomeItem.Playlist(
            name = name,
            imageUrl = imageUrl ?: "",
            subtitle = (madeForUsername ?: ownerName)?.let { "Playlist • $it" } ?: "Playlist",
            id = id,
        )
    }

    /**
     * Live track search via Spotify's GraphQL search (not the rate-limited
     * personalized endpoints). Blank query yields an empty list.
     */
    suspend fun searchTracks(query: String): Flow<Response<List<SongsModel>>> = flow {
        emit(Response.Loading())
        if (query.isBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        Spotify.search(query, types = listOf("track"), limit = 30).fold(
            onSuccess = { res -> emit(Response.Success(res.tracks?.items.orEmpty().map { it.toSongModel() })) },
            onFailure = { Log.e("Api", "searchTracks failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /**
     * Combined search: tracks + albums + artists in a single GraphQL call
     * (searchDesktop, not rate-limited). Powers the Search screen so users can
     * find albums and artists, not just songs.
     */
    suspend fun searchEverything(query: String): Flow<Response<SearchResults>> = flow {
        emit(Response.Loading())
        if (query.isBlank()) {
            emit(Response.Success(SearchResults())); return@flow
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        Spotify.search(query, types = listOf("track", "album", "artist"), limit = 20).fold(
            onSuccess = { res ->
                // Podcasts come from the REST catalog search (best-effort — a failure
                // there must not blank out the music results).
                val podcasts = Spotify.searchPodcasts(query, limit = 12)
                    .onFailure { Log.e("Api", "searchPodcasts FAILED: ${it.message}", it) }
                    .getOrNull()
                Log.d("Api", "podcasts: shows=${podcasts?.shows?.items?.size ?: -1} episodes=${podcasts?.episodes?.items?.size ?: -1}")
                emit(Response.Success(SearchResults(
                    songs = res.tracks?.items.orEmpty().map { it.toSongModel() },
                    albums = res.albums?.items.orEmpty().map { it.toAlbumModel() },
                    artists = res.artists?.items.orEmpty().map { it.toArtistModel() },
                    shows = podcasts?.shows?.items.orEmpty().map { it.toPodcastModel() },
                    episodes = podcasts?.episodes?.items.orEmpty().map { it.toEpisodeSongModel(null) },
                )))
            },
            onFailure = { Log.e("Api", "searchEverything failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /** A podcast show's episodes, as playable [SongsModel] (url = "episode:<id>"). */
    suspend fun getShowEpisodes(showId: String): Flow<Response<List<SongsModel>>> = flow {
        emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        val show = Spotify.show(showId).getOrNull()
        Spotify.showEpisodes(showId, limit = 50).fold(
            onSuccess = { paging ->
                emit(Response.Success(paging.items.map { it.toEpisodeSongModel(show?.name) }))
            },
            onFailure = { Log.e("Api", "getShowEpisodes failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /** Show header (name/publisher/cover) for the detail screen. */
    suspend fun getShow(showId: String): PodcastModel? {
        if (!SpotifyTokenProvider.ensureToken(context)) return null
        return Spotify.show(showId).getOrNull()?.toPodcastModel()
    }

    private fun com.metrolist.spotify.models.SpotifyShow.toPodcastModel() = PodcastModel(
        id = id,
        name = name,
        publisher = publisher,
        coverUri = images.firstOrNull()?.url ?: "",
    )

    private fun com.metrolist.spotify.models.SpotifyEpisode.toEpisodeSongModel(showName: String?): SongsModel {
        val subtitle = show?.name ?: showName ?: "Podcast"
        return SongsModel(
            id = stableId("episode:$id"),
            title = name,
            album = subtitle,
            singer = subtitle,
            coverUri = images.firstOrNull()?.url ?: (show?.images?.firstOrNull()?.url ?: ""),
            url = "episode:$id",
        )
    }

    /**
     * Spotify's recommendation engine: given a few seed track ids (the tracks the
     * user is currently/recently playing), returns a list of recommended tracks to
     * extend the queue with — i.e. the "autoplay radio" that keeps music going once
     * a playlist/album ends. Up to 5 seeds are allowed by Spotify; we cap there.
     * Returns an empty list on failure so callers can simply fall back to looping.
     */
    suspend fun getRecommendations(seedTrackIds: List<String>): List<SongsModel> {
        val seeds = seedTrackIds.filter { it.isNotBlank() }.distinct()
        if (seeds.isEmpty()) return emptyList()
        if (!SpotifyTokenProvider.ensureToken(context)) return emptyList()
        val seedId = seeds.last()
        // Primary: the exact radio the Spotify web player queues after this track —
        // the inspiredby-mix station playlist. This IS Spotify's real queue, so the
        // continuation matches what open.spotify.com would play next.
        Spotify.trackRadio(seedId).getOrNull()
            ?.filter { it.id != seedId }
            ?.takeIf { it.isNotEmpty() }
            ?.let { radio -> return radio.map { it.toSongModel() } }
        Log.w("Api", "track radio empty — trying native recommender")
        // Fallback 1: Spotify's own recommender (the SEO "recommended tracks" GQL op).
        // Still Spotify's real backend, so it beats any local heuristic when available.
        Spotify.recommendedTracks(seedId).getOrNull()?.takeIf { it.isNotEmpty() }?.let { native ->
            return native.map { it.toSongModel() }
        }
        Log.w("Api", "native recommender empty — trying artist radio")
        val seedTrack = Spotify.track(seedId).getOrNull()
            ?: return emptyList<SongsModel>().also { Log.w("Api", "getRecommendations: seed track unresolved") }

        // Fallback 2: artist radio built purely from GQL endpoints (seed artist top
        // tracks + related artists' top tracks). Unlike the heuristic engine this does
        // NOT depend on me/top/tracks|artists, which are frequently HTTP 429 rate-limited
        // with the web token — so it keeps working when the profile-based engine can't.
        artistRadio(seedTrack).takeIf { it.isNotEmpty() }?.let { radio ->
            return radio.map { it.toSongModel() }
        }

        Log.w("Api", "artist radio empty — falling back to heuristic engine")
        // Fallback 3: profile-based heuristic engine (best-personalized but needs top data).
        return com.music.spotui.data.recommendation.SpotifyRecommendationEngine
            .getRecommendations(seedTrack, limit = 25)
            .map { it.toSongModel() }
            .ifEmpty { emptyList<SongsModel>().also { Log.w("Api", "getRecommendations returned no tracks") } }
    }

    /**
     * A reliable "song radio" from a seed track using only GQL endpoints (not the
     * rate-limited REST top-data ones): the seed artist's top tracks plus the top
     * tracks of related artists, deduped and shuffled. Mirrors how tapping a single
     * song on Spotify continues into similar music.
     */
    private suspend fun artistRadio(seedTrack: SpotifyTrack): List<SpotifyTrack> {
        val seedArtistId = seedTrack.artists.firstOrNull()?.id ?: return emptyList()
        val out = mutableListOf<SpotifyTrack>()
        val seen = mutableSetOf(seedTrack.id)
        fun add(tracks: List<SpotifyTrack>?, cap: Int) {
            tracks.orEmpty().asSequence()
                .filter { it.id.isNotEmpty() && seen.add(it.id) }
                .take(cap)
                .forEach { out.add(it) }
        }
        add(Spotify.artistTopTracks(seedArtistId).getOrNull()?.tracks, cap = 10)
        Spotify.artistRelatedArtists(seedArtistId).getOrNull().orEmpty().take(6).forEach { related ->
            related.id.takeIf { it.isNotEmpty() }?.let { rid ->
                add(Spotify.artistTopTracks(rid).getOrNull()?.tracks, cap = 5)
            }
        }
        return out.shuffled().take(30)
    }

    /**
     * Loads the curated playlists for a Browse category/genre. Real Spotify opens
     * a genre catalogue (a page of playlists) rather than running a keyword song
     * search — we approximate that by searching playlists for the genre name and
     * presenting them as a grid the user can open. Returns LibraryEntry rows so
     * the Category screen can reuse the existing playlist row/tile rendering.
     */
    suspend fun getCategoryPlaylists(genre: String): Flow<Response<List<com.music.spotui.data.entity.LibraryEntry>>> = flow {
        emit(Response.Loading())
        if (genre.isBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        Spotify.search(genre, types = listOf("playlist"), limit = 24).fold(
            onSuccess = { res ->
                val mapped = res.playlists?.items.orEmpty().map { p ->
                    com.music.spotui.data.entity.LibraryEntry(
                        spotifyId = p.id,
                        name = p.name,
                        subtitle = "Playlist" + (p.owner?.displayName?.let { " • $it" } ?: ""),
                        coverUri = p.images.firstOrNull()?.url ?: "",
                        isPlaylist = true,
                    )
                }.distinctBy { cleanId(it.spotifyId).ifBlank { it.name.trim().lowercase() } }
                emit(Response.Success(mapped))
            },
            onFailure = { Log.e("Api", "getCategoryPlaylists failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /**
     * Loads an artist's top tracks. The UI navigates by artist *name*, so we
     * resolve the artist via GraphQL search, then fetch its top tracks via the
     * GraphQL queryArtistOverview endpoint (neither is rate-limited).
     */
    suspend fun getArtistSongs(artistName: String): Flow<Response<List<SongsModel>>> = flow {
        emit(Response.Loading())
        if (artistName.isBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        val artist = Spotify.search(artistName, types = listOf("artist"), limit = 1).getOrNull()
            ?.artists?.items?.firstOrNull()
        val artistId = artist?.id
        if (artistId.isNullOrBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        val artistCover = artist.images.firstOrNull()?.url ?: ""
        Spotify.artistTopTracks(artistId).fold(
            onSuccess = { resp ->
                emit(Response.Success(resp.tracks.map { track ->
                    val song = track.toSongModel()
                    // GQL top-tracks often omit album art — fall back to the artist image.
                    if (song.coverUri.isBlank()) song.copy(coverUri = artistCover) else song
                }))
            },
            onFailure = { Log.e("Api", "getArtistSongs failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /**
     * Loads the full Spotify-style artist page (header, monthly listeners, bio,
     * popular tracks with play counts, discography, related artists) in one GQL
     * round-trip. When the caller knows the exact Spotify artist id it is used
     * directly; otherwise the name is resolved via search (fuzzy — a query like
     * "RAM" may resolve to "Rammstein", so ids are strongly preferred).
     */
    suspend fun getArtistOverview(artistName: String, knownArtistId: String = ""): Flow<Response<ArtistOverviewModel>> = flow {
        emit(Response.Loading())
        if (artistName.isBlank() && knownArtistId.isBlank()) {
            emit(Response.Success(ArtistOverviewModel(name = artistName))); return@flow
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated — set sp_dc cookie")); return@flow
        }
        val knownId = if (knownArtistId.isNotBlank()) knownArtistId
                      else if (artistName.matches(Regex("^[a-zA-Z0-9]{22}$"))) artistName
                      else ""
        val artist = if (knownId.isBlank()) {
            // Prefer an EXACT name match among the top hits — the first fuzzy
            // hit for a short name like "RAM" can be a different artist entirely.
            val hits = Spotify.search(artistName, types = listOf("artist"), limit = 5).getOrNull()
                ?.artists?.items.orEmpty()
            hits.firstOrNull { it.name.equals(artistName, ignoreCase = true) } ?: hits.firstOrNull()
        } else null
        val artistId = knownId.ifBlank { artist?.id.orEmpty() }
        if (artistId.isBlank()) {
            emit(Response.Error("Artist not found")); return@flow
        }
        val searchCover = artist?.images?.firstOrNull()?.url ?: ""

        val playlistName = artistName.ifBlank { artist?.name.orEmpty() }
        val featuringPlaylist = try {
            var searchRes = Spotify.search("Featuring $playlistName", types = listOf("playlist"), limit = 10).getOrNull()
            var list = searchRes?.playlists?.items.orEmpty()
            var match = list.firstOrNull {
                it.name.equals("Featuring $playlistName", ignoreCase = true) ||
                it.name.equals("This Is $playlistName", ignoreCase = true)
            } ?: list.firstOrNull {
                it.name.contains("Featuring $playlistName", ignoreCase = true) ||
                it.name.contains("This Is $playlistName", ignoreCase = true)
            }
            if (match == null) {
                searchRes = Spotify.search("This Is $playlistName", types = listOf("playlist"), limit = 10).getOrNull()
                list = searchRes?.playlists?.items.orEmpty()
                match = list.firstOrNull {
                    it.name.equals("Featuring $playlistName", ignoreCase = true) ||
                    it.name.equals("This Is $playlistName", ignoreCase = true)
                } ?: list.firstOrNull {
                    it.name.contains("Featuring $playlistName", ignoreCase = true) ||
                    it.name.contains("This Is $playlistName", ignoreCase = true)
                } ?: list.firstOrNull()
            }
            match?.let {
                com.music.spotui.data.entity.LibraryEntry(
                    spotifyId = it.id,
                    name = it.name,
                    subtitle = "Playlist" + (it.owner?.displayName?.let { owner -> " • $owner" } ?: ""),
                    coverUri = it.images.firstOrNull()?.url ?: "",
                    isPlaylist = true,
                )
            }
        } catch (e: Exception) {
            null
        }

        Spotify.artistOverview(artistId).fold(
            onSuccess = { o ->
                val avatar = o.avatarImages.firstOrNull()?.url?.ifBlank { null } ?: searchCover
                val header = o.headerImages.firstOrNull()?.url?.ifBlank { null } ?: avatar
                emit(Response.Success(ArtistOverviewModel(
                    id = o.id,
                    name = o.name.ifBlank { artistName },
                    verified = o.verified,
                    monthlyListeners = o.monthlyListeners,
                    biography = o.biography,
                    headerImage = header,
                    avatarImage = avatar,
                    topTracks = o.topTracks.map { t ->
                        val song = t.track.toSongModel()
                        ArtistTrackUi(
                            song = if (song.coverUri.isBlank()) song.copy(coverUri = avatar) else song,
                            playcount = t.playcount,
                        )
                    },
                    popularReleases = o.popularReleases.map { it.toAlbumModel() },
                    appearsOn = o.appearsOn.map { it.toAlbumModel() },
                    relatedArtists = o.relatedArtists.map { it.toArtistModel() },
                    featuringPlaylist = featuringPlaylist,
                )))
            },
            onFailure = { Log.e("Api", "getArtistOverview failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /**
     * Loads the actual track list for an album. The UI navigates by album *name*
     * (the real Spotify id is lost during mapping), so we resolve the album via
     * search, then fetch its tracks. Uses GraphQL endpoints (not rate-limited).
     */
    suspend fun getAlbumSongs(albumName: String, artist: String = ""): Flow<Response<List<SongsModel>>> = flow {
        emit(Response.Loading())
        if (albumName.isBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            val col = com.music.spotui.data.preferences.OfflineCollectionsPref.getCollection(context, "album:$albumName|$artist")
            if (col != null) {
                val downloadedSongs = col.songs.filter {
                    com.music.spotui.data.preferences.isDownloaded(context, it.id.toString())
                }
                emit(Response.Success(downloadedSongs))
            } else {
                emit(Response.Error("Spotify not authenticated — set sp_dc cookie"))
            }
            return@flow
        }
        // If albumName is a Spotify album ID (22-char base62), try fetching directly first.
        val directAlbum = if (albumName.matches(Regex("^[a-zA-Z0-9]{22}$"))) {
            Spotify.album(albumName).getOrNull()
        } else null

        if (directAlbum != null) {
            emit(Response.Success(directAlbum.tracks?.items.orEmpty().map { it.toSongModel() }))
            return@flow
        }

        // Two albums can share a name (different artists). Search the name and,
        // when we know the artist, pick the candidate whose artists match instead
        // of blindly taking the first (most-popular) result.
        val candidates = Spotify.search(
            if (artist.isBlank()) albumName else "$albumName $artist",
            types = listOf("album"),
            limit = 10,
        ).getOrNull()?.albums?.items.orEmpty()
        val albumId = pickAlbum(candidates, albumName, artist)?.id
        if (albumId.isNullOrBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        Spotify.album(albumId).fold(
            onSuccess = { full -> emit(Response.Success(full.tracks?.items.orEmpty().map { it.toSongModel() })) },
            onFailure = { Log.e("Api", "getAlbumSongs failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /**
     * Loads the real track list for a playlist by its Spotify id (daily mixes,
     * Discover Weekly, personalized playlists, etc). Uses the fetchPlaylist GQL
     * endpoint directly — keyed by id, so it returns the *actual* playlist
     * content rather than a best-effort name search.
     *
     * Supports Reverse Offset Fetching: when sorted by "Date added (newest to oldest)"
     * (the default), fetches the newest tracks first (offset = total - 100) so the user
     * can start listening immediately without UI scroll jumps, loading older chunks in the
     * background.
     */
    suspend fun getPlaylistSongs(playlistId: String): Flow<Response<List<SongsModel>>> = flow {
        val clean = cleanId(playlistId)
        val cached = HomeCache.getPlaylistSongs(clean)
        if (cached != null) {
            emit(Response.Success(cached))
        } else {
            emit(Response.Loading())
        }

        if (playlistId.isBlank()) {
            emit(Response.Success(emptyList())); return@flow
        }
        if (playlistId.startsWith("local_pl_")) {
            val local = com.music.spotui.data.preferences.LocalPlaylistPref.getLocalPlaylist(context, playlistId)
            if (local != null) {
                HomeCache.setPlaylistSongs(clean, local.songs)
                emit(Response.Success(local.songs))
                return@flow
            }
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            val col = com.music.spotui.data.preferences.OfflineCollectionsPref.getCollection(context, clean)
            if (col != null) {
                val downloadedSongs = col.songs.filter {
                    com.music.spotui.data.preferences.isDownloaded(context, it.id.toString())
                }
                emit(Response.Success(downloadedSongs))
            } else if (cached == null) {
                emit(Response.Error("Spotify not authenticated — set sp_dc cookie"))
            }
            return@flow
        }

        val sortOption = getPlaylistSortOption(context, clean)
        val isDesc = isPlaylistSortDescending(context, clean)
        val isReverse = (sortOption == PlaylistSortOption.DATE && isDesc)

        val probeResult = Spotify.playlistTracks(clean, limit = if (isReverse) 1 else 100, offset = 0)
        if (probeResult.isFailure) {
            val error = probeResult.exceptionOrNull()
            Log.e("Api", "getPlaylistSongs probe failed", error)
            if (cached == null) {
                emit(Response.Error(error?.message ?: "error"))
            }
            return@flow
        }

        val probe = probeResult.getOrThrow()
        val total = probe.total

        if (total == 0) {
            HomeCache.setPlaylistSongs(clean, emptyList())
            emit(Response.Success(emptyList()))
            return@flow
        }

        if (cached != null && cached.size == total) {
            seedPlaylistSnapshot(clean, cached)
            return@flow
        }

        if (!isReverse) {
            val songs = probe.items.mapNotNull { it.track?.toSongModel() }.toMutableList()
            emit(Response.Success(songs.toList()))
            var offset = probe.items.size
            while (offset < total && probe.items.isNotEmpty()) {
                val page = Spotify.playlistTracks(clean, limit = 100, offset = offset).getOrNull() ?: break
                if (page.items.isEmpty()) break
                songs += page.items.mapNotNull { it.track?.toSongModel() }
                offset += page.items.size
                emit(Response.Success(songs.toList()))
            }
            HomeCache.setPlaylistSongs(clean, songs.toList())
            seedPlaylistSnapshot(clean, songs.toList())
        } else {
            if (total <= 100) {
                val pageResult = Spotify.playlistTracks(clean, limit = 100, offset = 0)
                if (pageResult.isSuccess) {
                    val songs = pageResult.getOrThrow().items.mapNotNull { it.track?.toSongModel() }
                    HomeCache.setPlaylistSongs(clean, songs)
                    seedPlaylistSnapshot(clean, songs)
                    emit(Response.Success(songs))
                } else if (cached == null) {
                    emit(Response.Error(pageResult.exceptionOrNull()?.message ?: "error"))
                }
            } else {
                val songs = mutableListOf<SongsModel>()
                var offset = ((total - 1) / 100) * 100

                while (offset >= 0) {
                    val pageResult = Spotify.playlistTracks(clean, limit = 100, offset = offset)
                    val page = pageResult.getOrNull() ?: break
                    if (page.items.isEmpty() && offset > 0) break
                    val pageSongs = page.items.mapNotNull { it.track?.toSongModel() }
                    songs.addAll(0, pageSongs)
                    emit(Response.Success(songs.toList()))
                    offset -= 100
                }
                HomeCache.setPlaylistSongs(clean, songs.toList())
                seedPlaylistSnapshot(clean, songs.toList())
            }
        }
    }

    /**
     * Follows a paged endpoint until every item is fetched, so libraries with
     * more than one page (50+ playlists/albums) load completely.
     */
    private suspend fun <T> fetchAllPages(
        fetch: suspend (offset: Int) -> kotlin.Result<com.metrolist.spotify.models.SpotifyPaging<T>>,
    ): List<T> {
        val first = fetch(0).getOrNull() ?: return emptyList()
        val items = first.items.toMutableList()
        var offset = first.items.size
        while (offset < first.total && first.items.isNotEmpty()) {
            val page = fetch(offset).getOrNull() ?: break
            if (page.items.isEmpty()) break
            items += page.items
            offset += page.items.size
        }
        return items
    }


    private fun deduplicateLibraryEntries(entries: List<com.music.spotui.data.entity.LibraryEntry>): List<com.music.spotui.data.entity.LibraryEntry> {
        return entries.distinctBy { entry ->
            val cid = cleanId(entry.spotifyId)
            val typeKey = if (entry.isPlaylist) "playlist" else "album"
            if (cid == LIKED_SONGS_ID || cid == DOWNLOADS_ID) {
                cid
            } else if (cid.isNotBlank()) {
                "$typeKey:$cid"
            } else {
                "$typeKey:${entry.name.trim().lowercase()}"
            }
        }
    }

    /**
     * "Your Library" — the user's actual saved Spotify albums plus their
     * playlists (followed + created), merged into one list. Uses the libraryV3
     * GQL endpoint (not rate-limited). Process-cached for instant re-entry.
     */
    suspend fun getLibrary(): Flow<Response<List<com.music.spotui.data.entity.LibraryEntry>>> = flow {
        val localEntries = com.music.spotui.data.preferences.LocalPlaylistPref.getLocalPlaylists(context).map { pl ->
            com.music.spotui.data.entity.LibraryEntry(
                spotifyId = pl.id,
                name = pl.name,
                subtitle = "Local Playlist • ${pl.songs.size} song" + (if (pl.songs.size == 1) "" else "s"),
                coverUri = pl.coverUri,
                isPlaylist = true,
                isLocal = true,
            )
        }
        if (HomeCache.library != null) {
            val nonLocal = HomeCache.library!!.filterNot { it.isLocal }
            val likedAndDownloaded = nonLocal.filter { it.spotifyId == LIKED_SONGS_ID || it.spotifyId == DOWNLOADS_ID }
            val restNonLocal = nonLocal.filterNot { it.spotifyId == LIKED_SONGS_ID || it.spotifyId == DOWNLOADS_ID }
            val updatedLibrary = deduplicateLibraryEntries(likedAndDownloaded + localEntries + restNonLocal)
            HomeCache.library = updatedLibrary
            emit(Response.Success(updatedLibrary))
        } else {
            emit(Response.Loading())
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            if (HomeCache.library == null) {
                val liked = com.music.spotui.data.entity.LibraryEntry(
                    spotifyId = LIKED_SONGS_ID,
                    name = "Liked Songs",
                    subtitle = "Playlist • Liked songs",
                    coverUri = "https://misc.scdn.co/liked-songs/liked-songs-640.png",
                    isPlaylist = true,
                )
                val downloaded = com.music.spotui.data.entity.LibraryEntry(
                    spotifyId = DOWNLOADS_ID,
                    name = "Downloaded",
                    subtitle = "Available offline",
                    coverUri = "",
                    isPlaylist = true,
                )
                val offlineEntries = com.music.spotui.data.preferences.OfflineCollectionsPref.getOfflineCollections(context).map { col ->
                    com.music.spotui.data.entity.LibraryEntry(
                        spotifyId = col.id,
                        name = col.name,
                        subtitle = if (col.isPlaylist) "Playlist • Available offline" else "Album • ${col.artists} • Available offline",
                        coverUri = col.coverUri,
                        isPlaylist = col.isPlaylist,
                        artists = col.artists,
                    )
                }
                val offlineLibrary = deduplicateLibraryEntries(listOf(liked, downloaded) + localEntries + offlineEntries)
                HomeCache.library = offlineLibrary
                emit(Response.Success(offlineLibrary))
            } else {
                emit(Response.Success(HomeCache.library!!))
            }
            return@flow
        }
        val albumItems = fetchAllPages { offset -> Spotify.myAlbums(limit = 50, offset = offset) }
        // Seed the backup snapshot with real Spotify album ids (the local
        // LikedAlbums record only holds integer hash ids).
        com.music.spotui.data.preferences.LibrarySnapshotPref.saveSavedAlbumMetadata(
            context,
            albumItems.filter { it.id.isNotBlank() }.map { a ->
                com.music.spotui.data.preferences.SavedAlbumSnapshot(
                    id = a.id,
                    name = a.name,
                    artists = a.artists.joinToString(", ") { it.name },
                    coverUri = a.images.firstOrNull()?.url ?: "",
                )
            },
        )
        albumItems.forEach { a ->
            com.music.spotui.data.preferences.addLikedAlbumId(
                context, stableId("album:${a.id}").toString(),
            )
        }
        val albums = albumItems.map { a ->
            com.music.spotui.data.entity.LibraryEntry(
                spotifyId = a.id,
                name = a.name,
                subtitle = "Album • " + a.artists.joinToString(", ") { it.name },
                coverUri = a.images.firstOrNull()?.url ?: "",
                isPlaylist = false,
                artists = a.artists.joinToString(", ") { it.name },
            )
        }
        val playlistItems = fetchAllPages { offset -> Spotify.myPlaylists(limit = 50, offset = offset) }
        if (HomeCache.userId == null && playlistItems.isNotEmpty()) {
            HomeCache.userId = Spotify.me().getOrNull()?.id
        }
        // Seed the backup snapshot (metadata only here; track lists are added
        // when a playlist is opened, keeping any snapshot already stored).
        com.music.spotui.data.preferences.LibrarySnapshotPref.saveSpotifyPlaylistMetadata(
            context,
            playlistItems.filter { it.id.isNotBlank() }.map { p ->
                com.music.spotui.data.preferences.SpotifyPlaylistSnapshot(
                    id = p.id,
                    name = p.name,
                    owner = p.owner?.displayName ?: "",
                    ownerId = p.owner?.id ?: "",
                    coverUri = p.images.firstOrNull()?.url ?: "",
                    owned = HomeCache.userId != null && p.owner?.id == HomeCache.userId,
                )
            },
        )
        val playlists = playlistItems.map { p ->
            com.music.spotui.data.entity.LibraryEntry(
                spotifyId = p.id,
                name = p.name,
                subtitle = "Playlist" + (p.owner?.displayName?.let { " • $it" } ?: ""),
                coverUri = p.images.firstOrNull()?.url ?: "",
                isPlaylist = true,
            )
        }
        // Pin "Liked Songs" first, exactly like the Spotify app.
        val liked = com.music.spotui.data.entity.LibraryEntry(
            spotifyId = LIKED_SONGS_ID,
            name = "Liked Songs",
            subtitle = "Playlist • Liked songs",
            coverUri = "https://misc.scdn.co/liked-songs/liked-songs-640.png",
            isPlaylist = true,
        )
        // Pin a "Downloaded" shortcut to the offline tracks, like Spotify's library.
        val downloaded = com.music.spotui.data.entity.LibraryEntry(
            spotifyId = DOWNLOADS_ID,
            name = "Downloaded",
            subtitle = "Available offline",
            coverUri = "",
            isPlaylist = true,
        )
        val merged = listOf(liked, downloaded) + localEntries + playlists + albums
        val offlineCollections = com.music.spotui.data.preferences.OfflineCollectionsPref.getOfflineCollections(context)
        val additional = offlineCollections.filter { col ->
            val cleanColId = cleanId(col.id)
            merged.none { entry ->
                val cleanEntryId = cleanId(entry.spotifyId)
                (cleanEntryId.isNotBlank() && cleanEntryId == cleanColId) ||
                (entry.isPlaylist == col.isPlaylist && entry.name.equals(col.name, ignoreCase = true) &&
                    (entry.isPlaylist || entry.artists.equals(col.artists, ignoreCase = true)))
            }
        }.map { col ->
            com.music.spotui.data.entity.LibraryEntry(
                spotifyId = col.id,
                name = col.name,
                subtitle = if (col.isPlaylist) "Playlist • Available offline" else "Album • ${col.artists} • Available offline",
                coverUri = col.coverUri,
                isPlaylist = col.isPlaylist,
                artists = col.artists,
            )
        }
        val finalLibrary = deduplicateLibraryEntries(merged + additional)
        HomeCache.library = finalLibrary
        emit(Response.Success(finalLibrary))
    }

    /**
     * The looping Spotify Canvas video URL for a track (or null). Process-cached
     * per track id — including negative results — so the player only fetches once.
     */
    suspend fun getCanvasUrl(trackId: String): String? {
        if (trackId.isBlank()) return null
        CanvasCache.map[trackId]?.let { return it.value }
        if (!SpotifyTokenProvider.ensureToken(context)) return null
        val url = runCatching { Spotify.canvasUrl(trackId) }.getOrNull()
        CanvasCache.map[trackId] = CanvasCache.Entry(url)
        return url
    }

    private object CanvasCache {
        class Entry(val value: String?)
        val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    }

    /** The user's Spotify "Liked Songs" (saved tracks) as playable songs. */
    suspend fun getLikedSongs(): Flow<Response<List<SongsModel>>> = flow {
        emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            val downloaded = com.music.spotui.data.preferences.getDownloadedSongs(context)
            val likedOffline = downloaded.filter {
                com.music.spotui.data.preferences.isSongLiked(context, it.id.toString())
            }
            emit(Response.Success(likedOffline))
            return@flow
        }
        Spotify.likedSongs(limit = 50).fold(
            onSuccess = { first ->
                val models = first.items.map { it.track.toSongModel() }.toMutableList()
                // Seed the local like registry so hearts/menus show these as liked
                // and unliking them can be mirrored back to Spotify.
                com.music.spotui.data.preferences.saveLikedSongs(context, models)
                // First page immediately, then page through the whole library.
                emit(Response.Success(models.toList()))
                var offset = first.items.size
                while (offset < first.total && first.items.isNotEmpty()) {
                    val page = Spotify.likedSongs(limit = 50, offset = offset).getOrNull() ?: break
                    if (page.items.isEmpty()) break
                    val pageModels = page.items.map { it.track.toSongModel() }
                    com.music.spotui.data.preferences.saveLikedSongs(context, pageModels)
                    models += pageModels
                    offset += page.items.size
                    emit(Response.Success(models.toList()))
                }
            },
            onFailure = { Log.e("Api", "getLikedSongs failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /** The logged-in user's account (name, email, avatar, plan) for settings. */
    suspend fun getAccount(): Flow<Response<com.music.spotui.data.entity.AccountModel>> = flow {
        emit(Response.Loading())
        if (!SpotifyTokenProvider.ensureToken(context)) {
            emit(Response.Error("Spotify not authenticated")); return@flow
        }
        Spotify.me().fold(
            onSuccess = { u ->
                emit(Response.Success(com.music.spotui.data.entity.AccountModel(
                    name = u.displayName ?: u.id,
                    email = u.email ?: "",
                    imageUrl = u.images.firstOrNull()?.url ?: "",
                    plan = u.product?.replaceFirstChar { it.uppercase() } ?: "",
                )))
            },
            onFailure = { Log.e("Api", "getAccount failed", it); emit(Response.Error(it.message ?: "error")) },
        )
    }

    /** Loads playlist metadata (name, cover, owner, track count) by id. */
    suspend fun getPlaylist(playlistId: String): Flow<Response<AlbumsModel>> = flow {
        val clean = cleanId(playlistId)
        val cached = HomeCache.getPlaylistDetail(clean)
        if (cached != null) {
            emit(Response.Success(cached))
        } else {
            emit(Response.Loading())
        }
        if (playlistId.isBlank()) {
            emit(Response.Error("missing playlist id")); return@flow
        }
        if (playlistId.startsWith("local_pl_")) {
            val local = com.music.spotui.data.preferences.LocalPlaylistPref.getLocalPlaylist(context, playlistId)
            if (local != null) {
                val model = AlbumsModel(
                    id = stableId("playlist:${local.id}"),
                    artists = "Local Playlist",
                    coverUri = local.coverUri,
                    name = local.name,
                    time = "${local.songs.size} song" + (if (local.songs.size == 1) "" else "s"),
                )
                HomeCache.setPlaylistDetail(clean, model)
                emit(Response.Success(model))
                return@flow
            }
        }
        if (!SpotifyTokenProvider.ensureToken(context)) {
            val col = com.music.spotui.data.preferences.OfflineCollectionsPref.getCollection(context, clean)
            if (col != null) {
                val model = AlbumsModel(
                    id = stableId("playlist:${col.id}"),
                    artists = col.artists,
                    coverUri = col.coverUri,
                    name = col.name,
                    time = "Available offline",
                )
                emit(Response.Success(model))
            } else if (cached == null) {
                emit(Response.Error("Spotify not authenticated — set sp_dc cookie"))
            }
            return@flow
        }
        Spotify.playlist(clean).fold(
            onSuccess = { p ->
                val model = AlbumsModel(
                    id = stableId("playlist:${p.id}"),
                    artists = p.owner?.displayName ?: "",
                    coverUri = p.images.firstOrNull()?.url ?: "",
                    name = p.name,
                    time = stripHtml(p.description),
                )
                HomeCache.setPlaylistDetail(clean, model)
                emit(Response.Success(model))
            },
            onFailure = {
                Log.e("Api", "getPlaylist failed", it)
                if (cached == null) emit(Response.Error(it.message ?: "error"))
            },
        )
    }

    /**
     * Spotify playlist descriptions come as HTML (e.g. `<a href=spotify:...>Rickey
     * F</a>, …`). Render to plain text — keep the link labels, drop the tags —
     * and decode entities so the UI doesn't show raw markup.
     */
    private fun stripHtml(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return androidx.core.text.HtmlCompat
            .fromHtml(raw, androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY)
            .toString()
            .trim()
    }

    /**
     * From a list of same/similar-named album candidates, prefer one whose name
     * matches exactly AND whose artist matches the requested one; fall back to a
     * name match, then an artist match, then the first result.
     */
    private fun pickAlbum(
        candidates: List<com.metrolist.spotify.models.SpotifyAlbum>,
        albumName: String,
        artist: String,
    ): com.metrolist.spotify.models.SpotifyAlbum? {
        if (candidates.isEmpty()) return null
        if (artist.isBlank()) {
            return candidates.firstOrNull { it.name.equals(albumName, ignoreCase = true) }
                ?: candidates.first()
        }
        val wantArtists = artist.split(",").map { it.trim().lowercase() }.filter { it.isNotBlank() }
        fun artistMatches(a: com.metrolist.spotify.models.SpotifyAlbum): Boolean {
            val names = a.artists.joinToString(" ") { it.name }.lowercase()
            return wantArtists.any { it.isNotBlank() && names.contains(it) }
        }
        val nameMatches = candidates.filter { it.name.equals(albumName, ignoreCase = true) }
        return nameMatches.firstOrNull { artistMatches(it) }
            ?: candidates.firstOrNull { artistMatches(it) }
            ?: nameMatches.firstOrNull()
            ?: candidates.first()
    }
}
