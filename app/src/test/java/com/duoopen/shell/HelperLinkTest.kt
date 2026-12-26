package com.duoopen.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HelperLinkTest {
    @Test fun readsTheHelpersAnswers() {
        assertEquals("alive 90 60", HelperLink.parse("     1766671200.500  7  7 I FoldDuoHelper: alive 90 60"))
        assertEquals("hello", HelperLink.parse("1766671200.500  7  7 I FoldDuoHelper: hello"))
        assertNull(HelperLink.parse("1766671200.500  7  7 I FoldDuoHelper: alive x"))
        assertNull(HelperLink.parse("1766671200.500  7  7 I sensors-hal: hello"))
    }

    @Test fun messageFormatMatchesTheScript() = assertEquals("cover=90 inner=0", HelperLink.message(90, 0))
}
