package dev.lumenara.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class S9ChannelTextTest {
    @Test fun fallbackPreservesWhitespaceAndUnicodeSemantics() {
        val cases = listOf(
            "" to "",
            " \t\n " to "",
            " News " to "News",
            "  News\t\nHD   Extra " to "News HD",
            "TR: TRT 1 HD" to "TR: TRT",
            "İstanbul Çağrı HD" to "İstanbul Çağrı",
            "News\u00a0HD Extra" to "News\u00a0HD Extra",
            "📺 News Extra" to "📺 News",
        )
        cases.forEach { (title, expected) ->
            assertEquals(title, expected, s9ChannelFallbackTitle(title))
        }
    }

    @Test fun longProviderTitleStillShowsOnlyTheFirstTwoWords() {
        val title = (0..200).joinToString("  ") { "Word$it" }
        assertEquals("Word0 Word1", s9ChannelFallbackTitle(title))
    }
}
