package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.media.MediaMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class MusicControlMetadataTest {
    private val customTitle = "android.media.metadata.CUSTOM_FIELD_TITLE"
    private val nativeLyric = "android.media.metadata.LYRIC"

    private fun metadata(title: String, id: String = "track") = MediaMetadata.Builder()
        .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, id)
        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
        .putString(MediaMetadata.METADATA_KEY_ARTIST, "artist")
        .build()

    @Test fun correctsBothTitlesEvenWhenMediaIdIsUnchanged() {
        val incoming = MediaMetadata.Builder(metadata("line"))
            .putString(customTitle, "another line")
            .putString(nativeLyric, "lyrics")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, "description")
            .build()
        val result = incoming.forMusicControl(metadata("old"), true, " Song ", true)!!
        assertEquals("Song", result.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertEquals("Song", result.getString(customTitle))
        assertEquals("artist", result.getString(MediaMetadata.METADATA_KEY_ARTIST))
        assertNull(result.getString(nativeLyric))
        assertNull(result.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION))
        assertEquals("line", incoming.getString(MediaMetadata.METADATA_KEY_TITLE))
    }

    @Test fun correctsFirstUpdateAndAllowsMatchingTitleToReplaceAnOldOne() {
        val result = metadata("line").forMusicControl(null, true, "Song", false)!!
        assertEquals("Song", result.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertSame(result, result.forMusicControl(metadata("old"), true, "Song", false))
    }

    @Test fun disabledOptionLeavesIncomingTitleAlone() {
        val incoming = metadata("line")
        assertSame(incoming, incoming.forMusicControl(metadata("old"), false, "Song", false))
    }

    @Test fun missingTitleKeepsOriginalSkipRule() {
        val incoming = metadata("line")
        for (title in listOf(null, "  ")) {
            assertNull(incoming.forMusicControl(metadata("old"), true, title, false))
            assertSame(incoming, incoming.forMusicControl(metadata("old", "other"), true, title, false))
        }
    }
}
