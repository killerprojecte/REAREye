package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.media.MediaMetadata
import hk.uwu.reareye.lyrics.TrackInfo

internal fun MediaMetadata.belongsTo(track: TrackInfo): Boolean =
    (!track.id.isNullOrBlank() && description.mediaId == track.id) ||
        (!track.title.isNullOrBlank() && trackTitle() == track.title.trim())

internal fun MediaMetadata.sameTrack(other: MediaMetadata): Boolean {
    val id = description.mediaId
    val otherId = other.description.mediaId
    if (!id.isNullOrEmpty() && !otherId.isNullOrEmpty()) return id == otherId
    return trackTitle() == other.trackTitle() &&
        getString(MediaMetadata.METADATA_KEY_ARTIST) == other.getString(MediaMetadata.METADATA_KEY_ARTIST) &&
        getString(MediaMetadata.METADATA_KEY_ALBUM) == other.getString(MediaMetadata.METADATA_KEY_ALBUM)
}

private const val METADATA_CUSTOM_TITLE = "android.media.metadata.CUSTOM_FIELD_TITLE"
private const val XIAOMI_LYRIC_METADATA = "android.media.metadata.LYRIC"

private fun MediaMetadata.trackTitle(): String? =
    getString(METADATA_CUSTOM_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
        ?: getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()

/** A null result suppresses a title-only update when no authoritative title is available. */
internal fun MediaMetadata.forMusicControl(
    previous: MediaMetadata?,
    skipTitleOnlyUpdate: Boolean,
    lyricTitle: String?,
    removeNativeLyric: Boolean,
): MediaMetadata? {
    val title = if (skipTitleOnlyUpdate) lyricTitle?.trim()?.takeIf { it.isNotEmpty() } else null
    if (skipTitleOnlyUpdate && title == null && previous != null) {
        val mediaId = previous.description.mediaId
        if (!mediaId.isNullOrEmpty() && mediaId == description.mediaId && previous.trackTitle() != trackTitle()) {
            return null
        }
    }
    val replaceTitle = title != null &&
        (title != trackTitle() || title != getString(MediaMetadata.METADATA_KEY_TITLE)?.trim())
    if (!replaceTitle && !removeNativeLyric) return this
    val builder = MediaMetadata.Builder(this)
    if (replaceTitle) {
        builder.putString(MediaMetadata.METADATA_KEY_TITLE, title)
        if (containsKey(METADATA_CUSTOM_TITLE)) builder.putString(METADATA_CUSTOM_TITLE, title)
    }
    if (removeNativeLyric) {
        builder.putString(XIAOMI_LYRIC_METADATA, null)
        builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, null)
    }
    return builder.build()
}
