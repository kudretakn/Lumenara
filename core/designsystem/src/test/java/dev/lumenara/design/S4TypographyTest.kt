package dev.lumenara.design

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.junit.Assert.*
import org.junit.Test

class S4TypographyTest {
    @Test fun typographyKeepsItsInterWeightsSizesAndLineHeights() {
        val styles = listOf(
            Triple(LumenType.display, 48, FontWeight.Bold),
            Triple(LumenType.headline, 32, FontWeight.SemiBold),
            Triple(LumenType.title, 22, FontWeight.SemiBold),
            Triple(LumenType.cardTitle, 18, FontWeight.Medium),
            Triple(LumenType.body, 18, FontWeight.Normal),
            Triple(LumenType.label, 16, FontWeight.SemiBold),
            Triple(LumenType.meta, 15, FontWeight.Normal),
            Triple(LumenType.caption, 14, FontWeight.Medium),
        )
        for ((style, size, weight) in styles) {
            assertSame(LumenType.inter, style.fontFamily)
            assertEquals(size.sp, style.fontSize)
            assertEquals(weight, style.fontWeight)
            assertEquals((size * 1.25f).sp, style.lineHeight)
        }
        assertEquals((-.5).sp, LumenType.display.letterSpacing)
        assertEquals(.8.sp, LumenType.caption.letterSpacing)
        assertEquals(LumenColors.textSecondary, LumenType.meta.color)
    }
}
