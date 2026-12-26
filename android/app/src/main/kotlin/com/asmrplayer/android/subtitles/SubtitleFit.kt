package com.asmrplayer.android.subtitles

/** Try the preferred size first. Only unusually tall captions need a search. */
internal inline fun largestFittingSize(preferred: Int, minimum: Int = 1, fits: (Int) -> Boolean): Int {
    if (fits(preferred)) return preferred
    var low = minimum
    var high = preferred - 1
    while (low < high) {
        val mid = (low + high + 1) / 2
        if (fits(mid)) low = mid else high = mid - 1
    }
    return low
}
