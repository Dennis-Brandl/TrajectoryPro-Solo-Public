package com.trajectorypro.solo.library.versions

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VersionsTest {
    @Test fun numericSegmentsCompareNumerically() = assertTrue(compareVersions("1.10.0", "1.9.0") > 0)
    @Test fun missingTrailingZeroTies() = assertEquals(0, compareVersions("1.0", "1.0.0"))
    @Test fun missingSegmentLosesToPositive() = assertTrue(compareVersions("1.0.1", "1.0") > 0)
    @Test fun wholeNumbers() = assertTrue(compareVersions("2", "10") < 0)

    // Ported rule: the segment "0-beta" is not all digits, so it is string-compared with "0";
    // "0-beta" > "0" (longer with equal prefix). So 1.0.0-beta ranks ABOVE 1.0.0.
    @Test fun prereleaseSuffixStringComparesLastSegment() {
        assertTrue(compareVersions("1.0.0-beta", "1.0.0") > 0)
        assertTrue(compareVersions("1.0.0", "1.0.0-beta") < 0)
    }

    @Test fun veryLongNumericSegmentsDoNotOverflow() =
        assertTrue(compareVersions("99999999999999999999999", "99999999999999999999998") > 0)
}
