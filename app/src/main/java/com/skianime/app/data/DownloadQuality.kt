package com.skianime.app.data

internal fun qualityIndex(heights: List<Int>, bitrates: List<Int>, requested: String): Int {
    require(heights.isNotEmpty() && heights.size == bitrates.size)
    val target = Regex("\\d+").find(requested)?.value?.toIntOrNull()
    val known = heights.indices.filter { heights[it] > 0 }
    val choices = if (target != null && known.isNotEmpty()) {
        known.filter { heights[it] <= target }.ifEmpty {
            val smallest = known.minOf { heights[it] }
            known.filter { heights[it] == smallest }
        }
    } else {
        heights.indices.toList()
    }
    return choices.maxWith(compareBy<Int> { heights[it] }.thenBy { bitrates[it] })
}
