package com.flick.sender.logs

/** How old a TV's copy reads on the Diagnostics sheet. */
sealed interface CopyAge {
    data object JustNow : CopyAge
    data class Minutes(val n: Int) : CopyAge
    data class Hours(val n: Int) : CopyAge
    data class Days(val n: Int) : CopyAge

    companion object {
        fun of(ageMs: Long): CopyAge {
            val minutes = maxOf(0L, ageMs) / 60_000L
            return when {
                minutes < 1L -> JustNow
                minutes < 60L -> Minutes(minutes.toInt())
                minutes < 48L * 60L -> Hours((minutes / 60L).toInt())
                else -> Days(minOf(minutes / (24L * 60L), Int.MAX_VALUE.toLong()).toInt())
            }
        }
    }
}
