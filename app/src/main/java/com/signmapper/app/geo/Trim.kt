package com.signmapper.app.geo

import kotlin.math.floor

/**
 * Picks out the points that belong to the scanned space, dropping stray ones: lone points (noise)
 * and clusters that don't touch the main space (things seen through a window, reflections).
 *
 * Space is split into cubes of [cell] metres. A cube is solid when it holds at least [minCount]
 * points. Solid cubes that touch (sides, edges or corners) form a group. Groups with at least
 * [minShare] of the biggest group's points are kept; everything else is dropped.
 */
object Trim {
    fun keep(points: FloatArray, cell: Float = 0.25f, minCount: Int = 4, minShare: Float = 0.15f): BooleanArray {
        val n = points.size / 3
        val keys = LongArray(n)
        val counts = HashMap<Long, Int>()
        for (i in 0 until n) {
            val k = key(points[i * 3], points[i * 3 + 1], points[i * 3 + 2], cell)
            keys[i] = k
            counts[k] = (counts[k] ?: 0) + 1
        }
        // Group solid cubes, counting the points in each group.
        val group = HashMap<Long, Int>()
        val groupPoints = ArrayList<Int>()
        val queue = ArrayDeque<Long>()
        for ((start, c) in counts) {
            if (c < minCount || start in group) continue
            val g = groupPoints.size
            var total = 0
            group[start] = g
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val k = queue.removeFirst()
                total += counts.getValue(k)
                val x = (k shr 42) and MASK; val y = (k shr 21) and MASK; val z = k and MASK
                for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                    val nk = ((x + dx) shl 42) or ((y + dy) shl 21) or (z + dz)
                    if (nk in group || (counts[nk] ?: 0) < minCount) continue
                    group[nk] = g
                    queue.addLast(nk)
                }
            }
            groupPoints.add(total)
        }
        val biggest = groupPoints.maxOrNull() ?: return BooleanArray(n)
        val keepGroup = BooleanArray(groupPoints.size) { groupPoints[it] >= biggest * minShare }
        return BooleanArray(n) { i -> group[keys[i]]?.let { keepGroup[it] } ?: false }
    }

    private const val MASK = 0x1FFFFFL

    private fun key(x: Float, y: Float, z: Float, cell: Float): Long {
        val off = 1L shl 20
        val ix = (floor(x / cell).toLong() + off) and MASK
        val iy = (floor(y / cell).toLong() + off) and MASK
        val iz = (floor(z / cell).toLong() + off) and MASK
        return (ix shl 42) or (iy shl 21) or iz
    }
}
