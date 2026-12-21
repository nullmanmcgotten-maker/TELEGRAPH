package com.example

import com.example.data.tdlib.TgLinks
import com.example.data.tdlib.TgTarget
import com.example.data.tdlib.TdlibMediaSource
import com.example.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Test

class TgLinksTest {
    @Test fun parsesHandles() {
        assertEquals(TgTarget.Username("durov"), TgLinks.parse("@durov"))
        assertEquals(TgTarget.Username("durov"), TgLinks.parse("https://t.me/durov"))
        assertEquals(TgTarget.Username("durov"), TgLinks.parse("t.me/durov/123?single"))
        assertEquals(TgTarget.Username("durov"), TgLinks.parse(" t.me/s/durov "))
    }

    @Test fun rejectsBadInput() {
        assertEquals(TgTarget.PrivateLink, TgLinks.parse("https://t.me/+AbCdEf"))
        assertEquals(TgTarget.PrivateLink, TgLinks.parse("t.me/c/123/4"))
        assertEquals(TgTarget.Invalid, TgLinks.parse("ab"))
        assertEquals(TgTarget.Invalid, TgLinks.parse(""))
    }

    @Test fun classifiesFiles() {
        assertEquals(MediaType.APK, TdlibMediaSource.classify("apk", null))
        assertEquals(MediaType.ARCHIVE, TdlibMediaSource.classify("zip", "application/zip"))
        assertEquals(MediaType.VIDEO, TdlibMediaSource.classify("mkv", "video/x-matroska"))
        assertEquals(MediaType.DOCUMENT, TdlibMediaSource.classify("pdf", "application/pdf"))
    }
}
