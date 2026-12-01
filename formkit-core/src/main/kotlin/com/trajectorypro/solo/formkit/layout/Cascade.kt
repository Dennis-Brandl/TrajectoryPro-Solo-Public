package com.trajectorypro.solo.formkit.layout

import com.trajectorypro.solo.formkit.model.ScalePercentAt
import com.trajectorypro.solo.formkit.model.SizeAt
import com.trajectorypro.solo.formkit.model.TypeToken

/** Per-tier value with desktop-base cascade: phone ?? tablet ?? base. */
data class PerTier<T>(val base: T, val tablet: T? = null, val phone: T? = null)

/** The one cascade implementation (spec section 3.1). A false value is not absent. */
fun <T> PerTier<T>?.resolve(tier: Tier, fallback: T): T {
    if (this == null) return fallback
    return when (tier) {
        Tier.BASE -> base
        Tier.TABLET -> tablet ?: base
        Tier.PHONE -> phone ?: tablet ?: base
    }
}

/** Type size at a tier: phone ?? tablet ?? own size ?? [fallback]. */
fun resolveSize(size: TypeToken?, sizeAt: SizeAt?, tier: Tier, fallback: TypeToken): TypeToken {
    val base = size ?: fallback
    if (sizeAt == null) return base
    return when (tier) {
        Tier.BASE -> base
        Tier.TABLET -> sizeAt.tablet ?: base
        Tier.PHONE -> sizeAt.phone ?: sizeAt.tablet ?: base
    }
}

/** Image scale at a tier: phone ?? tablet ?? own scalePercent ?? 100. */
fun resolveScalePercent(scale: Int?, at: ScalePercentAt?, tier: Tier): Int {
    val base = scale ?: 100
    if (at == null) return base
    return when (tier) {
        Tier.BASE -> base
        Tier.TABLET -> at.tablet ?: base
        Tier.PHONE -> at.phone ?: at.tablet ?: base
    }
}
