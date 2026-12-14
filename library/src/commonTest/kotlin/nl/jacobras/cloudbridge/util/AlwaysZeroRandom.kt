package nl.jacobras.cloudbridge.util

import kotlin.random.Random

/**
 * Random that always returns zero, so a back-off has no jitter.
 */
internal object AlwaysZeroRandom : Random() {
    override fun nextBits(bitCount: Int): Int = 0
}