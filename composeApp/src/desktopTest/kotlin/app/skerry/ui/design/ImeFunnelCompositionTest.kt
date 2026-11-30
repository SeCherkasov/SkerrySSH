package app.skerry.ui.design

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Two contracts keep the desktop preedit guard honest. The reflection contract is pinned against
 * the real edit buffer — the guard's whole job is reading foundation's internal composition range
 * off the buffer's JVM surface, so a shape-only fake can go green while the guard is dead. The
 * emission contract pins what an edit tells the session: a composing edit stays silent, a commit
 * emits exactly the committed text against the resting anchors. A live composition range itself
 * cannot be produced through the public test API (foundation keeps it internal), so the true
 * end-to-end preedit flow is covered on the live platform, not here.
 */
class ImeFunnelCompositionTest {

    @Test
    fun `the real edit buffer exposes a composition accessor`() {
        assertNotNull(compositionAccessorOrNull(TextFieldBuffer::class.java))
    }

    @Test
    fun `a real edit buffer without composition reports none`() {
        TextFieldState(FUNNEL_TEXT).edit {
            assertNull(compositionRangeOrNull())
        }
    }

    /** A sequence shaped like foundation's composing sequence: nullable TextRange, boxed. */
    private class ComposingBuffer : CharSequence {
        override val length = 8
        override fun get(index: Int): Char = ' '
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = this
        fun getCompositionLivePreedit(): TextRange? = TextRange(6, 8)
    }

    @Test
    fun `reads the range when the accessor exists`() {
        assertEquals(TextRange(6, 8), ComposingBuffer().compositionRangeOrNull())
    }

    @Test
    fun `plain strings report no composition`() {
        assertNull("anchors".compositionRangeOrNull())
    }

    @Test
    fun `accessors of the wrong shape are ignored`() {
        class WrongShape : CharSequence {
            override val length = 2
            override fun get(index: Int): Char = ' '
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = this

            // Right name prefix, wrong return type — a non-null value class erases to long, which
            // is exactly the shape the guard must ignore. A constant return is the point: the
            // shape, not the value, is under test.
            @Suppress("FunctionOnlyReturningConstant")
            fun getCompositionWrong(): Long = 3L

            // Right type, wrong name prefix.
            fun compositionRange(): TextRange? = TextRange(0, 2)
        }
        assertNull(WrongShape().compositionRangeOrNull())
    }

    @Test
    fun `a composing edit emits nothing`() {
        assertNull(funnelEmission(composing = true, bufferText = FUNNEL_TEXT + "ni"))
    }

    @Test
    fun `a commit after preedit emits exactly the committed text`() {
        assertEquals("你", funnelEmission(composing = false, bufferText = FUNNEL_TEXT + "你"))
    }

    @Test
    fun `an edit that ate an anchor emits one backspace`() {
        assertEquals(
            "\u007F",
            funnelEmission(composing = false, bufferText = FUNNEL_TEXT.dropLast(1)),
        )
    }

    @Test
    fun `an edit that changed nothing emits nothing`() {
        assertNull(funnelEmission(composing = false, bufferText = FUNNEL_TEXT))
    }
}
