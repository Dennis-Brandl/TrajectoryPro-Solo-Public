package com.trajectorypro.solo.engine.core

/** UTC epoch milliseconds (C.11.3). */
interface EngineClock { fun nowMs(): Long }

object SystemClock : EngineClock { override fun nowMs(): Long = System.currentTimeMillis() }
