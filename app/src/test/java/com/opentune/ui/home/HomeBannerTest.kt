package com.opentune.ui.home

import com.opentune.data.config.RemoteBanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Home shows one banner at a time. */
class HomeBannerTest {
    private fun banner(id: String) = RemoteBanner(id, id, "", "Open", "https://example.org/$id", setOf("android"))

    @Test fun theFirstBannerShows() {
        assertEquals("a", homeBanner(listOf(banner("a"), banner("b")))?.id)
        assertNull(homeBanner(emptyList()))
    }
}
