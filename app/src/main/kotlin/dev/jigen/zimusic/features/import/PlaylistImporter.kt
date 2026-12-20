package dev.jigen.zimusic.features.import

import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import dev.jigen.core.ui.utils.SongBundleAccessor
import dev.jigen.providers.innertube.Innertube
import dev.jigen.providers.innertube.models.bodies.SearchBody
import dev.jigen.providers.innertube.requests.searchPage
import dev.jigen.providers.innertube.utils.from
import dev.jigen.zimusic.Database
import dev.jigen.zimusic.models.Playlist
import dev.jigen.zimusic.models.SongPlaylistMap
import dev.jigen.zimusic.transaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

data class SongImportInfo(
    val title: String,
    val artist: String,
    val album: String?,
    val artists: List<String> = emptyList(),
    val durationMs: Long? = null,
    val explicit: Boolean? = null,
    val isrc: String? = null,
)

sealed class ImportStatus {
    data object Idle : ImportStatus()
    data class InProgress(val processed: Int, val total: Int) : ImportStatus()
    data class Complete(val imported: Int, val failed: Int, val total: Int, val failedTracks: List<SongImportInfo>) : ImportStatus()
    data class Error(val message: String) : ImportStatus()
}

class PlaylistImporter {

    suspend fun import(
        songList: List<SongImportInfo>,
        playlistName: String,
        unknownErrorMessage: String,
        onProgressUpdate: (ImportStatus) -> Unit
    ) {
        try {
            val reversedSongList = songList.reversed()
            val totalTracks = reversedSongList.size
            val songsToAdd = mutableListOf<MediaItem>()
            val failedTracks = mutableListOf<SongImportInfo>()
            var processedCount = 0

            onProgressUpdate(ImportStatus.InProgress(processed = 0, total = totalTracks))

            val batchSize = 10
            // Use the reversed list for processing
            reversedSongList.chunked(batchSize).forEach { batch ->
                coroutineScope {
                    val deferredSongsInBatch = batch.map { track ->
                        async(Dispatchers.IO) {
                            resolveTrack(track)
                        }
                    }
                    val results = deferredSongsInBatch.awaitAll()
                    batch.zip(results).forEach { (originalTrack, result) ->
                        if (result != null) {
                            if (result.mediaId.isNotBlank()) {
                                songsToAdd.add(result)
                            } else {
                                failedTracks.add(originalTrack)
                            }
                        } else {
                            failedTracks.add(originalTrack)
                        }
                    }
                }

                processedCount += batch.size
                onProgressUpdate(ImportStatus.InProgress(processed = processedCount, total = totalTracks))
            }

            if (songsToAdd.isNotEmpty()) {
                transaction {
                    val newPlaylist = Playlist(name = playlistName)
                    val newPlaylistId = Database.instance.insert(newPlaylist)
                    if (newPlaylistId != -1L) {
                        songsToAdd.forEachIndexed { index, mediaItem ->
                            Database.instance.insert(mediaItem)

                            Database.instance.insert(
                                SongPlaylistMap(
                                    songId = mediaItem.mediaId,
                                    playlistId = newPlaylistId,
                                    position = index
                                )
                            )
                        }
                    }
                }
            }

            onProgressUpdate(ImportStatus.Complete(
                imported = songsToAdd.size,
                failed = failedTracks.size,
                total = totalTracks,
                failedTracks = failedTracks
            ))

        } catch (e: Exception) {
            Log.e("PlaylistImporter", "An error occurred during the import process.", e)
            onProgressUpdate(ImportStatus.Error(e.message ?: unknownErrorMessage))
        }
    }

    private suspend fun resolveTrack(track: SongImportInfo): MediaItem? {
        val artistList = track.artists.ifEmpty {
            track.artist.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        val query = MatchQuery(
            title = track.title,
            artists = artistList,
            album = track.album,
            durationMs = track.durationMs,
            explicit = track.explicit,
            isrc = track.isrc,
        )
        val plan = buildSearchPlan(query)

        var bestLowMediaItem: MediaItem? = null
        var bestLowScore = -1.0

        // 1. Prioritize audio songs first
        for (step in plan.filter { it.scope == SearchScope.SONGS }) {
            val items = Innertube.searchPage(
                body = SearchBody(query = step.text, params = Innertube.SearchFilter.Song.value)
            ) { content ->
                content.musicResponsiveListItemRenderer?.let(Innertube.SongItem::from)
            }?.getOrNull()?.items.orEmpty()
            if (items.isEmpty()) continue

            val candidates = items.mapNotNull { item ->
                val id = item.info?.endpoint?.videoId ?: return@mapNotNull null
                MatchCandidate(
                    id = id,
                    title = item.info?.name ?: "",
                    artists = item.authors?.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) }.orEmpty(),
                    album = item.album?.name,
                    durationMs = parseDurationMs(item.durationText),
                    explicit = item.explicit,
                    kind = CandidateKind.SONG,
                )
            }
            val best = TrackMatcher.best(query, candidates) ?: continue
            val matchedItem = items.firstOrNull { it.info?.endpoint?.videoId == best.candidate.id } ?: continue
            val mediaItem = songItemToMediaItem(matchedItem)
            if (best.score.confidence == MatchConfidence.HIGH) return mediaItem
            if (best.score.total > bestLowScore) {
                bestLowScore = best.score.total
                bestLowMediaItem = mediaItem
            }
        }

        // Return any matched audio song before ever falling back to videos
        if (bestLowMediaItem != null) return bestLowMediaItem

        // 2. Fallback to video songs only if no audio song matched
        for (step in plan.filter { it.scope == SearchScope.VIDEOS }) {
            val items = Innertube.searchPage(
                body = SearchBody(query = step.text, params = Innertube.SearchFilter.Video.value),
                fromMusicShelfRendererContent = Innertube.VideoItem::from
            )?.getOrNull()?.items.orEmpty()
            if (items.isEmpty()) continue

            val candidates = items.mapNotNull { item ->
                val id = item.info?.endpoint?.videoId ?: return@mapNotNull null
                MatchCandidate(
                    id = id,
                    title = item.info?.name ?: "",
                    artists = item.authors?.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) }.orEmpty(),
                    album = null,
                    durationMs = parseDurationMs(item.durationText),
                    explicit = null,
                    kind = CandidateKind.VIDEO,
                )
            }
            val best = TrackMatcher.best(query, candidates) ?: continue
            val matchedItem = items.firstOrNull { it.info?.endpoint?.videoId == best.candidate.id } ?: continue
            val mediaItem = videoItemToMediaItem(matchedItem)
            if (best.score.confidence == MatchConfidence.HIGH) return mediaItem
            if (best.score.total > bestLowScore) {
                bestLowScore = best.score.total
                bestLowMediaItem = mediaItem
            }
        }
        return bestLowMediaItem
    }

    private fun formatArtists(authors: List<Innertube.Info<dev.jigen.providers.innertube.models.NavigationEndpoint.Endpoint.Browse>>?): Pair<List<Innertube.Info<dev.jigen.providers.innertube.models.NavigationEndpoint.Endpoint.Browse>>, String> {
        val artistsWithEndpoints = authors?.filter { author ->
            val name = author.name?.trim() ?: ""
            author.endpoint != null &&
                name.isNotEmpty() &&
                name != " • " &&
                !name.contains(":")
        } ?: emptyList()

        val artistsText = when (artistsWithEndpoints.size) {
            0 -> ""
            1 -> artistsWithEndpoints[0].name.toString().trim()
            2 -> "${artistsWithEndpoints[0].name.toString().trim()} & ${artistsWithEndpoints[1].name.toString().trim()}"
            else -> {
                val allButLast = artistsWithEndpoints.dropLast(1).joinToString(", ") { it.name.toString().trim() }
                val last = artistsWithEndpoints.last().name.toString().trim()
                "$allButLast & $last"
            }
        }
        return artistsWithEndpoints to artistsText
    }

    private fun songItemToMediaItem(item: Innertube.SongItem): MediaItem {
        val (artistsWithEndpoints, artistsText) = formatArtists(item.authors)
        return MediaItem.Builder()
            .setMediaId(item.info?.endpoint?.videoId ?: "")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(item.info?.name ?: "")
                    .setArtist(artistsText)
                    .setAlbumTitle(item.album?.name)
                    .setArtworkUri(item.thumbnail?.url?.toUri())
                    .setExtras(
                        SongBundleAccessor.bundle {
                            albumId = item.album?.endpoint?.browseId
                            durationText = item.durationText
                            artistNames = artistsWithEndpoints.map { it.name.toString() }
                            artistIds = artistsWithEndpoints.mapNotNull { it.endpoint?.browseId }
                        }
                    )
                    .build()
            )
            .build()
    }

    private fun videoItemToMediaItem(item: Innertube.VideoItem): MediaItem {
        val (artistsWithEndpoints, artistsText) = formatArtists(item.authors)
        return MediaItem.Builder()
            .setMediaId(item.info?.endpoint?.videoId ?: "")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(item.info?.name ?: "")
                    .setArtist(artistsText)
                    .setArtworkUri(item.thumbnail?.url?.toUri())
                    .setExtras(
                        SongBundleAccessor.bundle {
                            durationText = item.durationText
                            artistNames = artistsWithEndpoints.map { it.name.toString() }
                            artistIds = artistsWithEndpoints.mapNotNull { it.endpoint?.browseId }
                        }
                    )
                    .build()
            )
            .build()
    }
}

private const val TITLE_WEIGHT = 0.45
private const val ARTIST_WEIGHT = 0.30
private const val DURATION_WEIGHT = 0.20
private const val ALBUM_WEIGHT = 0.05

private const val MIN_TITLE = 0.65
private const val MIN_TITLE_HIGH = 0.80
private const val MIN_ARTIST = 0.50
private const val DURATION_HIGH_LIMIT_MS = 15_000L
private const val DURATION_REJECT_LIMIT_MS = 45_000L

private const val ARTIST_NAME_MATCH = 0.85
private const val EXTRAS_MISMATCH = 0.10
private const val UNKNOWN_DURATION = 0.5
private const val DURATION_SCALE_MS = 12_000.0
private const val VIDEO_PENALTY = 0.05
private const val EXPLICIT_PENALTY = 0.05

private const val SAME_RECORDING = 0.03
private const val OTHER_EDIT = 0.10
private const val OTHER_RECORDING = 0.25
private const val NOT_THE_SONG = 0.45

private data class MatchQuery(
    val title: String,
    val artists: List<String>,
    val album: String? = null,
    val durationMs: Long? = null,
    val explicit: Boolean? = null,
    val isrc: String? = null,
)

private enum class CandidateKind { SONG, VIDEO }

private data class MatchCandidate(
    val id: String,
    val title: String,
    val artists: List<String>,
    val album: String? = null,
    val durationMs: Long? = null,
    val explicit: Boolean? = null,
    val kind: CandidateKind = CandidateKind.SONG,
)

private enum class MatchConfidence { HIGH, LOW, NONE }

private enum class RejectReason { TITLE, ARTIST, DURATION, SCORE }

private data class MatchScore(
    val total: Double,
    val confidence: MatchConfidence,
    val title: Double,
    val artist: Double?,
    val duration: Double?,
    val album: Double?,
    val oneSidedMarkers: Set<VersionMarker>,
    val penalty: Double,
    val rejectReason: RejectReason?,
)

private data class ScoredCandidate(
    val candidate: MatchCandidate,
    val score: MatchScore,
)

private enum class SearchScope { SONGS, VIDEOS }

private data class SearchStep(
    val text: String,
    val scope: SearchScope,
    val isIsrc: Boolean = false,
)

private val ISRC = Regex("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}")
private val DASH_OR_SPACES = Regex("""\s+-\s+|\s+""")

private fun buildSearchPlan(
    query: MatchQuery,
    includeIsrc: Boolean = true,
): List<SearchStep> {
    val artist = query.artists.firstOrNull().orEmpty()
    val exact = "$artist ${query.title}".replace(DASH_OR_SPACES, " ").trim()
    val bare = "$artist ${parseTitle(query.title).primary}".trim()
    val isrc =
        query.isrc
            ?.uppercase()
            ?.filter(Char::isLetterOrDigit)
            ?.takeIf { includeIsrc && ISRC.matches(it) }
    return listOfNotNull(
        SearchStep(exact, SearchScope.SONGS),
        isrc?.let { SearchStep(it, SearchScope.SONGS, isIsrc = true) },
        SearchStep(bare, SearchScope.SONGS).takeIf { normalizeText(bare) != normalizeText(exact) },
        SearchStep(exact, SearchScope.VIDEOS),
    ).filter { it.text.isNotEmpty() }
}

private object TrackMatcher {
    const val ACCEPT_THRESHOLD = 0.80
    const val LOW_CONFIDENCE_THRESHOLD = 0.65

    fun rank(
        query: MatchQuery,
        candidates: List<MatchCandidate>,
    ): List<ScoredCandidate> {
        val prepared = PreparedQuery(query)
        return candidates
            .map { ScoredCandidate(it, prepared.score(it)) }
            .sortedWith(compareBy<ScoredCandidate> { it.score.confidence }.thenByDescending { it.score.total })
    }

    fun best(
        query: MatchQuery,
        candidates: List<MatchCandidate>,
    ): ScoredCandidate? = rank(query, candidates).firstOrNull()?.takeIf { it.score.confidence != MatchConfidence.NONE }
}

private class PreparedQuery(
    private val query: MatchQuery,
) {
    private val title = parseTitle(query.title)
    private val artists = (query.artists.flatMap(::splitArtists) + title.featured).distinct()
    private val album = query.album?.let { parseTitle(it).primary }.orEmpty()
    private val titleWords = markersIn(title.primary)

    fun score(candidate: MatchCandidate): MatchScore {
        val parsed = parseTitle(candidate.title, artists)
        val named = artists.filter { " ${parsed.primary} ".contains(" $it ") && !" ${title.primary} ".contains(" $it ") }
        val primary =
            named
                .fold(" ${parsed.primary} ") { text, name -> text.replace(" $name ", " ") }
                .trim()
                .ifEmpty { parsed.primary }
        val candidateArtists = (candidate.artists.flatMap(::splitArtists) + parsed.featured + named).distinct()

        val titleScore =
            max(
                similarity(join(title.primary, title.extras), join(primary, parsed.extras)),
                similarity(title.primary, primary) - if (title.extras == parsed.extras) 0.0 else EXTRAS_MISMATCH,
            )
        val artistScore = if (artists.isEmpty()) null else artistSimilarity(artists, candidateArtists)
        val deltaMs =
            query.durationMs?.takeIf { it > 0 }?.let { wanted ->
                candidate.durationMs?.takeIf { it > 0 }?.let { abs(wanted - it) }
            }
        val durationScore = deltaMs?.let { exp(-(it / DURATION_SCALE_MS) * (it / DURATION_SCALE_MS)) }
        val albumScore =
            candidate.album
                ?.let { parseTitle(it).primary }
                ?.takeIf { album.isNotEmpty() && it.isNotEmpty() }
                ?.let { similarity(album, it) }

        val candidateWords = markersIn(primary)
        val queryMarkers = title.markers.keys + (titleWords - candidateWords)
        val candidateMarkers = parsed.markers.keys + (candidateWords - titleWords)
        val oneSided =
            (queryMarkers - candidateMarkers) + (candidateMarkers - queryMarkers) +
                title.markers
                    .filter { (marker, detail) ->
                        val other = parsed.markers[marker].orEmpty()
                        detail.isNotEmpty() && other.isNotEmpty() && detail.none { it in other }
                    }.keys

        val signals =
            listOfNotNull(
                TITLE_WEIGHT to titleScore,
                artistScore?.let { ARTIST_WEIGHT to it },
                DURATION_WEIGHT to (durationScore ?: UNKNOWN_DURATION),
                albumScore?.let { ALBUM_WEIGHT to it },
            )
        val explicitMismatch = query.explicit != null && candidate.explicit != null && query.explicit != candidate.explicit
        val penalty =
            oneSided.sumOf { it.penalty } +
                (if (candidate.kind == CandidateKind.VIDEO) VIDEO_PENALTY else 0.0) +
                (if (explicitMismatch) EXPLICIT_PENALTY else 0.0)
        val total = (signals.sumOf { it.first * it.second } / signals.sumOf { it.first } - penalty).coerceIn(0.0, 1.0)

        val rejectReason =
            when {
                titleScore < MIN_TITLE -> RejectReason.TITLE
                artistScore != null && artistScore < MIN_ARTIST -> RejectReason.ARTIST
                deltaMs != null && deltaMs > DURATION_REJECT_LIMIT_MS -> RejectReason.DURATION
                total < TrackMatcher.LOW_CONFIDENCE_THRESHOLD -> RejectReason.SCORE
                else -> null
            }
        val verified = titleScore >= MIN_TITLE_HIGH && artistScore != null && deltaMs != null && deltaMs <= DURATION_HIGH_LIMIT_MS
        return MatchScore(
            total = total,
            confidence =
                when {
                    rejectReason != null -> MatchConfidence.NONE
                    verified && total >= TrackMatcher.ACCEPT_THRESHOLD -> MatchConfidence.HIGH
                    else -> MatchConfidence.LOW
                },
            title = titleScore,
            artist = artistScore,
            duration = durationScore,
            album = albumScore,
            oneSidedMarkers = oneSided,
            penalty = penalty,
            rejectReason = rejectReason,
        )
    }
}

private fun join(primary: String, extras: String): String =
    if (extras.isEmpty()) primary else "$primary $extras".trim()

private fun artistSimilarity(query: List<String>, candidate: List<String>): Double {
    if (candidate.isEmpty()) return 0.0
    val matched = query.count { name -> candidate.any { it == name || similarity(it, name) >= ARTIST_NAME_MATCH } }
    val score = 0.7 * matched / min(query.size, candidate.size) + 0.3 * matched / max(query.size, candidate.size)
    return score.coerceAtMost(1.0)
}

private enum class VersionMarker(
    val penalty: Double,
    pattern: String,
) {
    REMASTER(SAME_RECORDING, "remaster\\S*"),
    MONO(SAME_RECORDING, "mono"),
    STEREO(SAME_RECORDING, "stereo"),
    EDIT(OTHER_EDIT, "radio edit|radio version|single version|single edit|album version|edit"),
    EXTENDED(OTHER_EDIT, "extended|long version"),
    LIVE(OTHER_RECORDING, "live|en vivo|en directo|ao vivo|unplugged|ライブ|라이브"),
    REMIX(OTHER_RECORDING, "remix|rmx|bootleg|mashup"),
    ACOUSTIC(OTHER_RECORDING, "acoustic|acustic[oa]|acoustique|akustik|stripped"),
    DEMO(OTHER_RECORDING, "demo"),
    RERECORDED(OTHER_RECORDING, "re recorded|rerecorded|taylors version"),
    INSTRUMENTAL(NOT_THE_SONG, "instrumental"),
    KARAOKE(NOT_THE_SONG, "karaoke|backing track|カラオケ"),
    COVER(NOT_THE_SONG, "cover|tribute|originally performed by|made famous by|in the style of"),
    SPED_UP(NOT_THE_SONG, "sped up|spedup|speed up|nightcore"),
    SLOWED(NOT_THE_SONG, "slowed|chopped|screwed"),
    EIGHT_D(NOT_THE_SONG, "8d"),
    ;

    val regex = Regex("(?:^| )(?:$pattern)(?= |$)")
}

private fun markersIn(normalized: String): Set<VersionMarker> =
    VersionMarker.entries.filterTo(mutableSetOf()) { it.regex.containsMatchIn(normalized) }

private class ParsedTitle(
    val primary: String,
    val extras: String,
    val featured: List<String>,
    val markers: Map<VersionMarker, Set<String>>,
)

private val BRACKETS = Regex("""[(\[【]([^()\[\]【】]*)[)\]】]""")
private val DASH = Regex("""\s+[-–—]\s+""")
private val FEAT_DESCRIPTOR = Regex("""^(?:feat\.?|ft\.?|featuring|with)\s+(.+)$""", RegexOption.IGNORE_CASE)
private val FEAT_INLINE = Regex("""\s(?:feat\.?|ft\.?|featuring)\s+(.+)$""", RegexOption.IGNORE_CASE)
private val ARTIST_SEPARATORS =
    Regex("""\s*[,&+/;、]\s*|\s+(?:x|and|feat\.?|ft\.?|featuring|with|vs\.?)\s+""", RegexOption.IGNORE_CASE)
private val NOISE =
    Regex(
        "(?:^| )(?:official|audio|video|videoclip|lyrics?|visuali[sz]er|hd|hq|4k|mv|bonus|deluxe|explicit|clean|from|" +
            "original mix|original version)(?= |$)",
    )
private val FILLER_WORDS = setOf("a", "at", "in", "on", "of", "from", "the", "version", "mix", "edit")

private fun parseTitle(
    raw: String,
    leadingArtists: Collection<String> = emptyList(),
): ParsedTitle {
    val folded = foldWidth(raw)
    val primaryParts = mutableListOf<String>()
    val extras = mutableListOf<String>()
    val featured = mutableListOf<String>()
    val markers = mutableMapOf<VersionMarker, Set<String>>()

    fun classify(text: String, isBracket: Boolean) {
        val normalized = normalizeText(text)
        val found = markersIn(normalized)
        val feat = FEAT_DESCRIPTOR.find(text.trim())
        when {
            feat != null -> {
                featured += splitArtists(feat.groupValues[1])
            }
            found.isNotEmpty() -> {
                val rest = found.fold(NOISE.replace(normalized, " ")) { acc, marker -> marker.regex.replace(acc, " ") }
                val detail = rest.split(' ').filterTo(mutableSetOf()) { it.isNotEmpty() && it !in FILLER_WORDS }
                found.forEach { markers[it] = markers[it].orEmpty() + detail }
            }
            NOISE.containsMatchIn(normalized) -> {}
            isBracket -> extras += normalized
            else -> primaryParts += text
        }
    }

    var segments = BRACKETS.replace(folded, " ").split(DASH)
    val prefix = splitArtists(segments.first())
    if (segments.size > 1 && prefix.isNotEmpty() && leadingArtists.containsAll(prefix)) {
        featured += prefix
        segments = segments.drop(1)
    }
    val inlineFeat = FEAT_INLINE.find(segments.first())
    primaryParts += inlineFeat?.let { segments.first().substring(0, it.range.first) } ?: segments.first()
    inlineFeat?.let { featured += splitArtists(it.groupValues[1]) }
    BRACKETS.findAll(folded).forEach { classify(it.groupValues[1], isBracket = true) }
    segments.drop(1).forEach { classify(it, isBracket = false) }

    return ParsedTitle(
        primary = normalizeText(primaryParts.joinToString(" ")),
        extras = extras.filter(String::isNotEmpty).joinToString(" "),
        featured = featured,
        markers = markers,
    )
}

private fun splitArtists(credit: String): List<String> =
    ARTIST_SEPARATORS
        .split(foldWidth(credit))
        .map { name ->
            val normalized = normalizeText(name)
            normalized
                .removePrefix("the ")
                .removeSuffix(" topic")
                .removeSuffix(" official")
                .removeSuffix("vevo")
                .trim()
                .ifEmpty { normalized }
        }.filter(String::isNotEmpty)

private val LETTER_FOLDS: Map<Char, String> =
    buildMap {
        fun fold(base: String, variants: String) = variants.forEach { put(it, base) }
        fold("a", "àáâãäåāăąǎạảấầẩẫậắằẳẵặ")
        fold("ae", "æ")
        fold("c", "çćĉċč")
        fold("d", "ďđð")
        fold("e", "èéêëēĕėęěẹẻẽếềểễệ")
        fold("g", "ĝğġģ")
        fold("h", "ĥħ")
        fold("i", "ìíîïĩīĭįıỉị")
        fold("j", "ĵ")
        fold("k", "ķ")
        fold("l", "ĺļľŀł")
        fold("n", "ñńņňŉ")
        fold("o", "òóôõöøōŏőơọỏốồổỗộớờởỡợ")
        fold("oe", "œ")
        fold("r", "ŕŗř")
        fold("s", "śŝşšș")
        fold("ss", "ß")
        fold("t", "ţťŧț")
        fold("th", "þ")
        fold("u", "ùúûüũūŭůűųưụủứừửữự")
        fold("w", "ŵ")
        fold("y", "ýÿŷỳỵỷỹ")
        fold("z", "źżž")
        fold("α", "ά")
        fold("ε", "έ")
        fold("η", "ή")
        fold("ι", "ίϊΐ")
        fold("ο", "ό")
        fold("υ", "ύϋΰ")
        fold("ω", "ώ")
        fold("σ", "ς")
        fold("е", "ё")
    }

private const val APOSTROPHES = "'’‘ʼ`´"
private val WHITESPACE = Regex("\\s+")

private fun Char.isOptionalMark(): Boolean = this in '\u0300'..'\u036f' || this in '\u064b'..'\u0652' || this == '\u0640' || this == '\u0670'
private fun Char.isScriptMark(): Boolean = category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK

private fun foldWidth(text: String): String =
    buildString(text.length) {
        for (char in text) append(if (char in '！'..'～') char - 0xFEE0 else char)
    }

private fun normalizeText(raw: String): String {
    val out = StringBuilder(raw.length)
    for (char in foldWidth(raw).lowercase()) {
        val folded = LETTER_FOLDS[char]
        when {
            char in APOSTROPHES || char.isOptionalMark() -> Unit
            char == '&' -> out.append(" and ")
            folded != null -> out.append(folded)
            char.isLetterOrDigit() || char.isScriptMark() -> out.append(char)
            else -> out.append(' ')
        }
    }
    return out.trim().replace(WHITESPACE, " ").ifEmpty { raw.trim().lowercase().replace(WHITESPACE, " ") }
}

private fun similarity(a: String, b: String): Double {
    if (a.isEmpty() || b.isEmpty()) return 0.0
    if (a == b) return 1.0
    val wordsA = a.split(' ').toSet()
    val wordsB = b.split(' ').toSet()
    val score = (dice(a.windowed(2).toSet(), b.windowed(2).toSet()) + dice(wordsA, wordsB)) / 2
    val numbersA = wordsA.filterTo(mutableSetOf()) { it.all(Char::isDigit) }
    val numbersB = wordsB.filterTo(mutableSetOf()) { it.all(Char::isDigit) }
    return if (numbersA.isNotEmpty() && numbersB.isNotEmpty() && numbersA != numbersB) score / 2 else score
}

private fun <T> dice(a: Set<T>, b: Set<T>): Double =
    if (a.isEmpty() || b.isEmpty()) 0.0 else 2.0 * a.count { it in b } / (a.size + b.size)

private fun parseDurationMs(durationText: String?): Long? {
    if (durationText.isNullOrBlank()) return null
    val parts = durationText.trim().split(':').mapNotNull { it.toLongOrNull() }
    return when (parts.size) {
        2 -> (parts[0] * 60 + parts[1]) * 1000L
        3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000L
        else -> null
    }
}
