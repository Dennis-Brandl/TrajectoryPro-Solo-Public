package com.trajectorypro.solo.formkit.layout

const val TABLET_MIN_DP = 600
const val DESKTOP_MIN_DP = 1024

/** The three screen tiers; the cascade is phone -> tablet -> base. */
enum class Tier(val key: String) { BASE("base"), TABLET("tablet"), PHONE("phone") }

val TIERS: List<Tier> = listOf(Tier.BASE, Tier.TABLET, Tier.PHONE)

/** The tier for a form container's [widthDp]: base from 1024, tablet from 600, else phone. */
fun tierFor(widthDp: Float): Tier = when {
    widthDp >= DESKTOP_MIN_DP -> Tier.BASE
    widthDp >= TABLET_MIN_DP -> Tier.TABLET
    else -> Tier.PHONE
}
