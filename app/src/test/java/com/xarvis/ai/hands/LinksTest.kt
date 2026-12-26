package com.xarvis.ai.hands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinksTest {
    @Test fun mapsAndVideosOpenInTheirApps() {
        assertEquals("com.google.android.apps.maps", Links.appFor("https://www.google.com/maps/dir/?api=1&origin=A&destination=B"))
        assertEquals("com.google.android.youtube", Links.appFor("https://www.youtube.com/results?search_query=godot"))
        assertNull(Links.appFor("https://www.google.com/search?q=maps"))
        assertNull(Links.appFor("https://example.com/youtube.com/"))
    }
}
