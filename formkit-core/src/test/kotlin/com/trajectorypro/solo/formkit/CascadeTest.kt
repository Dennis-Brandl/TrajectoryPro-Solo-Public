package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.PerTier
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.resolve
import com.trajectorypro.solo.formkit.layout.resolveScalePercent
import com.trajectorypro.solo.formkit.layout.resolveSize
import com.trajectorypro.solo.formkit.model.ScalePercentAt
import com.trajectorypro.solo.formkit.model.SizeAt
import com.trajectorypro.solo.formkit.model.TypeToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Case-for-case port of form-schema/src/__tests__/resolve.test.ts. */
class CascadeTest {
    // resolveAt: desktop-base cascade (phone ?? tablet ?? base)

    @Test
    fun `returns base at every breakpoint when no overrides exist`() {
        val v = PerTier(12)
        assertEquals(12, v.resolve(Tier.BASE, 0))
        assertEquals(12, v.resolve(Tier.TABLET, 0))
        assertEquals(12, v.resolve(Tier.PHONE, 0))
    }

    @Test
    fun `tablet override applies at tablet and cascades down to phone`() {
        val v = PerTier(6, tablet = 12)
        assertEquals(6, v.resolve(Tier.BASE, 0))
        assertEquals(12, v.resolve(Tier.TABLET, 0))
        assertEquals(12, v.resolve(Tier.PHONE, 0))
    }

    @Test
    fun `phone override wins over tablet override at phone only`() {
        val v = PerTier(6, tablet = 4, phone = 12)
        assertEquals(6, v.resolve(Tier.BASE, 0))
        assertEquals(4, v.resolve(Tier.TABLET, 0))
        assertEquals(12, v.resolve(Tier.PHONE, 0))
    }

    @Test
    fun `phone override without tablet override skips straight past base at phone`() {
        val v = PerTier(6, phone = 12)
        assertEquals(6, v.resolve(Tier.TABLET, 0))
        assertEquals(12, v.resolve(Tier.PHONE, 0))
    }

    @Test
    fun `returns the fallback when the whole value is absent`() {
        val v: PerTier<Int>? = null
        assertEquals(12, v.resolve(Tier.PHONE, 12))
    }

    @Test
    fun `does not treat false as absent`() {
        assertEquals(false, PerTier(true, phone = false).resolve(Tier.PHONE, true))
    }

    // resolveScalePercent

    @Test
    fun `scale percent follows phone then tablet then desktop then 100`() {
        assertEquals(100, resolveScalePercent(null, null, Tier.PHONE))
        assertEquals(60, resolveScalePercent(60, null, Tier.PHONE))
        assertEquals(60, resolveScalePercent(60, ScalePercentAt(tablet = 40), Tier.BASE))
        assertEquals(40, resolveScalePercent(60, ScalePercentAt(tablet = 40), Tier.TABLET))
        assertEquals(40, resolveScalePercent(60, ScalePercentAt(tablet = 40), Tier.PHONE))
        assertEquals(20, resolveScalePercent(60, ScalePercentAt(tablet = 40, phone = 20), Tier.PHONE))
        assertEquals(60, resolveScalePercent(60, ScalePercentAt(phone = 20), Tier.TABLET))
    }

    // resolveSize

    @Test
    fun `uses the desktop size when there is no override`() {
        assertEquals(TypeToken.LG, resolveSize(TypeToken.LG, null, Tier.PHONE, TypeToken.MD))
    }

    @Test
    fun `phone inherits the tablet size override`() {
        assertEquals(TypeToken.SM, resolveSize(TypeToken.LG, SizeAt(tablet = TypeToken.SM), Tier.PHONE, TypeToken.MD))
    }

    @Test
    fun `size falls back when nothing is set at the breakpoint`() {
        assertEquals(TypeToken.MD, resolveSize(null, SizeAt(phone = TypeToken.XS), Tier.BASE, TypeToken.MD))
        assertEquals(TypeToken.XS, resolveSize(null, SizeAt(phone = TypeToken.XS), Tier.PHONE, TypeToken.MD))
    }
}
