package io.github.kid141252010.fantastic.apple.hiro

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/**
 * Covers HiroPlist.parseDate, the implementation of the <date> branch in parseValue.
 * Tested directly because the JVM test parser (kxml2) rejects
 * FEATURE_PROCESS_DOCDECL, which HiroPlist.decode sets for the Android parser.
 */
class HiroPlistDateTest {
    private fun expectInvalid(value: String) {
        try {
            HiroPlist.parseDate(value)
            fail("expected apple_plist_invalid for: $value")
        } catch (failure: HiroError) {
            assertEquals("apple_plist_invalid", failure.diagnostic)
        }
    }

    @Test
    fun parsesIso8601Date() {
        assertEquals(Instant.parse("2026-12-10T12:51:09Z"), HiroPlist.parseDate("2026-12-10T12:51:09Z"))
    }

    @Test
    fun parsesDateWithWhitespace() {
        assertEquals(Instant.parse("2026-12-10T12:51:09Z"), HiroPlist.parseDate(" 2026-12-10T12:51:09Z "))
    }

    @Test
    fun parsesDateWithOffsetAndFraction() {
        assertEquals(Instant.parse("2026-12-10T12:51:09.123Z"), HiroPlist.parseDate("2026-12-10T07:51:09.123-05:00"))
    }

    @Test
    fun rejectsMalformedDate() {
        expectInvalid("not-a-date")
    }

    @Test
    fun rejectsTooShortDate() {
        expectInvalid("2026")
    }

    @Test
    fun rejectsImpossibleDate() {
        expectInvalid("2026-13-40T99:99:99Z")
    }

    @Test
    fun rejectsEmptyDate() {
        expectInvalid("")
    }
}