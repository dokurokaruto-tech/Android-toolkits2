package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicDrivePolicyTest {

    @Test
    fun extractsFolderIdFromStandardAndBareFormats() {
        val id = "1AbCdEfGhIjKlMnOpQrStUvWxYz012345"
        assertEquals(
            id,
            MusicDrivePolicy.extractFolderId("https://drive.google.com/drive/folders/$id?usp=sharing")
        )
        assertEquals(
            id,
            MusicDrivePolicy.extractFolderId("https://drive.google.com/drive/u/0/folders/$id")
        )
        assertEquals(
            id,
            MusicDrivePolicy.extractFolderId("https://drive.google.com/open?id=$id")
        )
        assertEquals(id, MusicDrivePolicy.extractFolderId(id))
        assertNull(MusicDrivePolicy.extractFolderId("https://example.com/not-drive"))
    }

    @Test
    fun extractsSingleFileIdWithoutConfusingFolderId() {
        val fileId = "1ZyXwVuTsRqPoNmLkJiHgFeDcBa987654"
        val fileUrl = "https://drive.google.com/file/d/$fileId/view?usp=sharing"
        assertEquals(fileId, MusicDrivePolicy.extractFileId(fileUrl))
        assertNull(MusicDrivePolicy.extractFolderId(fileUrl))
    }

    @Test
    fun parsesEmbeddedFolderHtmlEntriesAndTitle() {
        val html = """
            <html>
            <head><title>アニソン集 &amp; BGM - Google Drive</title></head>
            <body>
              <div class="flip-entry" id="entry-folderSub1234567890">
                <a href="https://drive.google.com/drive/folders/folderSub1234567890">
                  <div class="flip-entry-title">Live Tracks</div>
                </a>
              </div>
              <div class="flip-entry" id="entry-audioFile1234567890">
                <a href="https://drive.google.com/file/d/audioFile1234567890/view">
                  <div class="flip-entry-title">01 - 彩音 - 不規則性エントロピー.mp3</div>
                </a>
              </div>
              <div class="flip-entry" id="entry-coverImg1234567890">
                <a href="https://drive.google.com/file/d/coverImg1234567890/view">
                  <div class="flip-entry-title">cover.jpg</div>
                </a>
              </div>
            </body>
            </html>
        """.trimIndent()

        val listing = MusicDrivePolicy.parseEmbeddedFolderHtml("rootFolderId123456", html)
        assertEquals("アニソン集 & BGM", listing.folderName)
        assertEquals(1, listing.folderEntries().size)
        assertEquals("Live Tracks", listing.folderEntries().first().name)
        assertEquals(1, listing.audioEntries().size)
        assertEquals("audioFile1234567890", listing.audioEntries().first().id)
        assertEquals("coverImg1234567890", listing.coverEntry()?.id)
    }

    @Test
    fun buildsConfirmDownloadUrlFromVirusScanForm() {
        val html = """
            <form id="download-form" action="https://drive.usercontent.google.com/download" method="get">
              <input type="hidden" name="id" value="abc123456789012345">
              <input type="hidden" name="export" value="download">
              <input type="hidden" name="confirm" value="t">
              <input type="hidden" name="uuid" value="test-uuid-99">
            </form>
        """.trimIndent()
        val url = MusicDrivePolicy.extractConfirmDownloadUrl(html, "abc123456789012345")
        assertNotNull(url)
        assertTrue(url!!.contains("confirm=t"))
        assertTrue(url.contains("uuid=test-uuid-99"))
    }

    @Test
    fun parsesFileNameMetadataAndFormatsDuration() {
        val (title, artist) = MusicDrivePolicy.parseFileNameMeta("02 - 彩音 - 不規則性エントロピー.mp3", "Folder")
        assertEquals("不規則性エントロピー", title)
        assertEquals("彩音", artist)

        assertEquals("0:00", MusicDrivePolicy.formatDuration(0L))
        assertEquals("3:05", MusicDrivePolicy.formatDuration(185_000L))
    }
}
