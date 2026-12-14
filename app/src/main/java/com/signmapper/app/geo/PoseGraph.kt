package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * A pose graph over heading and position (gravity kept): nodes are camera poses (and markers),
 * edges say where one node sits relative to another ([Rel4]) and how sure that is (a 4×4
 * information matrix over yaw, dx, dy, dz). [optimize] finds the poses that best agree with every
 * edge (Gauss-Newton; the sparse system is solved by conjugate gradients). Robust edges (loop
 * closures, markers) are down-weighted when they disagree with the rest, and can be dropped.
 * Node 0 stays where it is. Pure Kotlin, no Android.
 */
class PoseGraph {
    class Edge(val i: Int, val j: Int, val m: Rel4, val info: DoubleArray, val robust: Boolean) {
        var active = true
        var chi2 = 0.0
    }

    private val yaw = ArrayList<Double>()
    private val pos = ArrayList<DoubleArray>()
    val edges = ArrayList<Edge>()
    val size get() = yaw.size

    fun add(heading: Double, x: Double, y: Double, z: Double): Int {
        yaw += heading; pos += doubleArrayOf(x, y, z)
        return yaw.size - 1
    }

    fun heading(i: Int) = yaw[i]
    fun position(i: Int) = pos[i]

    fun edge(i: Int, j: Int, m: Rel4, info: DoubleArray, robust: Boolean = false) {
        edges += Edge(i, j, m, info, robust)
    }

    /** Where node [j] is relative to node [i] now. */
    fun relative(i: Int, j: Int): Rel4 {
        val c = cos(yaw[i]); val s = sin(yaw[i])
        val dx = pos[j][0] - pos[i][0]; val dy = pos[j][1] - pos[i][1]; val dz = pos[j][2] - pos[i][2]
        return Rel4(Level.wrap(yaw[j] - yaw[i]), c * dx - s * dz, dy, s * dx + c * dz)
    }

    private fun residual(e: Edge, r: DoubleArray) {
        val p = relative(e.i, e.j)
        r[0] = Level.wrap(p.yaw - e.m.yaw); r[1] = p.dx - e.m.dx; r[2] = p.dy - e.m.dy; r[3] = p.dz - e.m.dz
    }

    private fun chi2(e: Edge, r: DoubleArray): Double {
        var s = 0.0
        for (a in 0..3) for (b in 0..3) s += r[a] * e.info[a * 4 + b] * r[b]
        return s
    }

    /** Robust edges are weighted by Cauchy's rule: chi² of [CAUCHY]² halves their pull. */
    private fun weight(e: Edge, chi2: Double) = if (e.robust) 1.0 / (1.0 + chi2 / (CAUCHY * CAUCHY)) else 1.0

    /**
     * Gauss-Newton for up to [iterations] steps. With [prune], robust edges still disagreeing by
     * more than [PRUNE_CHI2] afterwards are switched off and the graph is solved again.
     */
    fun optimize(iterations: Int = 15, prune: Boolean = true) {
        solve(iterations)
        if (!prune) return
        val r = DoubleArray(4)
        var dropped = false
        for (e in edges) if (e.robust && e.active) {
            residual(e, r)
            e.chi2 = chi2(e, r)
            if (e.chi2 > PRUNE_CHI2) { e.active = false; dropped = true }
        }
        if (dropped) solve(iterations)
    }

    /** Gauss-Newton steps until the poses stop moving (0.01 mm, 0.0006°) or [iterations] run out. */
    private fun solve(iterations: Int) {
        for (k in 0 until iterations) if (step() < 1e-5) break
    }

    /** One Gauss-Newton step; returns the largest change. */
    private fun step(): Double {
        val n = size
        if (n < 2) return 0.0
        // Block-sparse normal equations: 4×4 blocks on the diagonal and one per connected pair.
        val diag = Array(n) { DoubleArray(16) }
        val off = HashMap<Long, DoubleArray>()
        val g = DoubleArray(n * 4)
        val r = DoubleArray(4)
        val ji = DoubleArray(16); val jj = DoubleArray(16)
        for (e in edges) {
            if (!e.active) continue
            residual(e, r)
            val w = weight(e, chi2(e, r))
            jacobians(e, ji, jj)
            // Weighted information.
            val info = DoubleArray(16) { e.info[it] * w }
            // H += Jᵀ Ω J for the (i,i), (j,j), (i,j) blocks; g += Jᵀ Ω r.
            accumulate(diag[e.i], ji, info, ji)
            accumulate(diag[e.j], jj, info, jj)
            val key = pairKey(e.i, e.j)
            val blk = off.getOrPut(key) { DoubleArray(16) }
            if (e.i < e.j) accumulate(blk, ji, info, jj) else accumulate(blk, jj, info, ji)
            gradient(g, e.i, ji, info, r)
            gradient(g, e.j, jj, info, r)
        }
        // Hold node 0 still.
        for (a in 0..3) diag[0][a * 5] += 1e12
        val dx = conjugateGradient(diag, off, g, n)
        var biggest = 0.0
        for (k in 0 until n) {
            yaw[k] = Level.wrap(yaw[k] - dx[k * 4])
            for (a in 0..2) pos[k][a] -= dx[k * 4 + 1 + a]
            for (a in 0..3) biggest = maxOf(biggest, abs(dx[k * 4 + a]))
        }
        return biggest
    }

    /** d(residual)/d(node i) and d(residual)/d(node j), each 4×4 row-major over (yaw, x, y, z). */
    private fun jacobians(e: Edge, ji: DoubleArray, jj: DoubleArray) {
        ji.fill(0.0); jj.fill(0.0)
        val c = cos(yaw[e.i]); val s = sin(yaw[e.i])
        val dx = pos[e.j][0] - pos[e.i][0]; val dz = pos[e.j][2] - pos[e.i][2]
        ji[0] = -1.0; jj[0] = 1.0
        // Position residual = Ry(-yaw_i) (p_j - p_i): rows x, y, z.
        ji[4] = -s * dx - c * dz; ji[5] = -c; ji[7] = s
        ji[9] = 0.0; ji[10] = -1.0
        ji[12] = c * dx - s * dz; ji[13] = -s; ji[15] = -c
        jj[5] = c; jj[7] = -s
        jj[10] = 1.0
        jj[13] = s; jj[15] = c
    }

    private fun accumulate(h: DoubleArray, a: DoubleArray, info: DoubleArray, b: DoubleArray) {
        // h += aᵀ info b
        val t = DoubleArray(16)
        for (k in 0..3) for (col in 0..3) { var s = 0.0; for (l in 0..3) s += info[k * 4 + l] * b[l * 4 + col]; t[k * 4 + col] = s }
        for (row in 0..3) for (col in 0..3) { var s = 0.0; for (k in 0..3) s += a[k * 4 + row] * t[k * 4 + col]; h[row * 4 + col] += s }
    }

    private fun gradient(g: DoubleArray, node: Int, j: DoubleArray, info: DoubleArray, r: DoubleArray) {
        val ir = DoubleArray(4) { k -> var s = 0.0; for (l in 0..3) s += info[k * 4 + l] * r[l]; s }
        for (row in 0..3) { var s = 0.0; for (k in 0..3) s += j[k * 4 + row] * ir[k]; g[node * 4 + row] += s }
    }

    private fun pairKey(a: Int, b: Int): Long = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()

    /** Solves H x = g with block-Jacobi preconditioned conjugate gradients. */
    private fun conjugateGradient(diag: Array<DoubleArray>, off: Map<Long, DoubleArray>, g: DoubleArray, n: Int): DoubleArray {
        val pairs = off.entries.map { (k, blk) -> Triple((k shr 32).toInt(), (k and 0xFFFFFFFFL).toInt(), blk) }
        fun mul(x: DoubleArray, out: DoubleArray) {
            out.fill(0.0)
            for (k in 0 until n) {
                val d = diag[k]
                for (row in 0..3) { var s = 0.0; for (col in 0..3) s += d[row * 4 + col] * x[k * 4 + col]; out[k * 4 + row] += s }
            }
            for ((a, b, blk) in pairs) for (row in 0..3) for (col in 0..3) {
                val v = blk[row * 4 + col]
                out[a * 4 + row] += v * x[b * 4 + col]
                out[b * 4 + col] += v * x[a * 4 + row]
            }
        }
        val pre = Array(n) { invert4(diag[it]) }
        fun precondition(r: DoubleArray, z: DoubleArray) {
            for (k in 0 until n) {
                val p = pre[k]
                for (row in 0..3) { var s = 0.0; for (col in 0..3) s += p[row * 4 + col] * r[k * 4 + col]; z[k * 4 + row] = s }
            }
        }
        val x = DoubleArray(n * 4)
        val r = g.copyOf()
        val z = DoubleArray(n * 4)
        precondition(r, z)
        val p = z.copyOf()
        val ap = DoubleArray(n * 4)
        var rz = dot(r, z)
        val stop = 1e-12 * dot(g, g)
        for (it in 0 until minOf(4 * n + 100, MAX_CG)) {
            mul(p, ap)
            val pap = dot(p, ap)
            if (pap <= 0.0) break
            val alpha = rz / pap
            for (k in x.indices) { x[k] += alpha * p[k]; r[k] -= alpha * ap[k] }
            if (dot(r, r) < stop) break
            precondition(r, z)
            val rz2 = dot(r, z)
            val beta = rz2 / rz
            rz = rz2
            for (k in p.indices) p[k] = z[k] + beta * p[k]
        }
        return x
    }

    private fun dot(a: DoubleArray, b: DoubleArray): Double { var s = 0.0; for (k in a.indices) s += a[k] * b[k]; return s }

    /** Inverse of a symmetric positive 4×4 block (identity-scaled if singular). */
    private fun invert4(m: DoubleArray): DoubleArray {
        val a = Array(4) { r -> DoubleArray(8) { c -> if (c < 4) m[r * 4 + c] else if (c - 4 == r) 1.0 else 0.0 } }
        for (col in 0..3) {
            var p = col
            for (r in col + 1..3) if (abs(a[r][col]) > abs(a[p][col])) p = r
            if (abs(a[p][col]) < 1e-15) return DoubleArray(16) { if (it % 5 == 0) 1.0 else 0.0 }
            val t = a[p]; a[p] = a[col]; a[col] = t
            val pv = a[col][col]
            for (c in 0..7) a[col][c] /= pv
            for (r in 0..3) {
                if (r == col) continue
                val f = a[r][col]
                for (c in 0..7) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(16) { a[it / 4][4 + it % 4] }
    }

    companion object {
        const val CAUCHY = 3.0
        const val PRUNE_CHI2 = 25.0
        /** Cap on conjugate-gradient steps per Gauss-Newton step (time on long scans). */
        const val MAX_CG = 3000

        /** Diagonal information from standard deviations (radians, metres). */
        fun info(sYaw: Double, sPos: Double): DoubleArray = DoubleArray(16).also {
            it[0] = 1 / (sYaw * sYaw)
            it[5] = 1 / (sPos * sPos); it[10] = it[5]; it[15] = it[5]
        }
    }
}
