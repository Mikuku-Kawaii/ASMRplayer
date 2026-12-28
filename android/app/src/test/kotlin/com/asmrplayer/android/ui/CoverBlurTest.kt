package com.asmrplayer.android.ui

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class CoverBlurTest {
    @Test fun slidingWindowPreservesAllChannelsAndClampedEdges() {
        val random = Random(1234)
        for ((w, h) in listOf(1 to 1, 1 to 12, 7 to 2, 9 to 31, 40 to 13)) {
            for (radius in listOf(0, 1, 4, 6)) {
                val actual = IntArray(w * h) { random.nextInt() }
                var expected = actual.copyOf()
                repeat(6) { pass ->
                    expected = IntArray(w * h) { i ->
                        val channels = IntArray(4)
                        for (d in -radius..radius) {
                            val x = (i % w + if (pass % 2 == 0) d else 0).coerceIn(0, w - 1)
                            val y = (i / w + if (pass % 2 == 1) d else 0).coerceIn(0, h - 1)
                            val pixel = expected[y * w + x]
                            for (c in channels.indices) channels[c] += (pixel ushr (8 * c)) and 255
                        }
                        channels.foldRight(0) { value, sum -> (sum shl 8) or (value / (2 * radius + 1)) }
                    }
                }
                blurCoverPixels(actual, w, h, radius)
                assertArrayEquals("${w}x$h r=$radius", expected, actual)
            }
        }
    }
}
