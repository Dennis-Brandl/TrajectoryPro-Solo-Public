package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.TIERS
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.tierFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TierTest {
    @Test
    fun `tier is decided from the container width`() {
        assertEquals(Tier.PHONE, tierFor(380f))
        assertEquals(Tier.TABLET, tierFor(768f))
        assertEquals(Tier.BASE, tierFor(1440f))
    }

    @Test
    fun `boundaries are inclusive at the lower edge of the wider tier`() {
        assertEquals(Tier.PHONE, tierFor(599f))
        assertEquals(Tier.TABLET, tierFor(600f))
        assertEquals(Tier.TABLET, tierFor(1023f))
        assertEquals(Tier.BASE, tierFor(1024f))
    }

    @Test
    fun `tiers list is widest first with the reference keys`() {
        assertEquals(listOf("base", "tablet", "phone"), TIERS.map { it.key })
    }
}
