package com.asmrplayer.android.ui

/** Three separable box passes, with clamped edges. Only two samples change per pixel. */
internal fun blurCoverPixels(pixels: IntArray, width: Int, height: Int, radius: Int) {
    val scratch = IntArray(pixels.size)
    val count = radius * 2 + 1
    fun pass(input: IntArray, output: IntArray, lines: Int, length: Int, stride: Int, step: Int) {
        for (line in 0 until lines) {
            val first = line * step
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            for (i in -radius..radius) {
                val p = input[first + i.coerceIn(0, length - 1) * stride]
                a += p ushr 24
                r += (p ushr 16) and 255
                g += (p ushr 8) and 255
                b += p and 255
            }
            for (i in 0 until length) {
                output[first + i * stride] = ((a / count) shl 24) or ((r / count) shl 16) or
                    ((g / count) shl 8) or (b / count)
                val left = input[first + (i - radius).coerceAtLeast(0) * stride]
                val right = input[first + (i + radius + 1).coerceAtMost(length - 1) * stride]
                a += (right ushr 24) - (left ushr 24)
                r += ((right ushr 16) and 255) - ((left ushr 16) and 255)
                g += ((right ushr 8) and 255) - ((left ushr 8) and 255)
                b += (right and 255) - (left and 255)
            }
        }
    }
    repeat(3) {
        pass(pixels, scratch, height, width, 1, width)
        pass(scratch, pixels, width, height, width, 1)
    }
}
