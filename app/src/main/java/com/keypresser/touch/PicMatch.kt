package com.keypresser.touch

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Fast grayscale normalized cross-correlation (NCC) template matcher.
 * Supports optional multi-scale matching (0.67..1.5) and non-maximum suppression.
 */
object PicMatch {
    private data class Candidate(val x: Int, val y: Int, val w: Int, val h: Int, val score: Double)

    private fun toGray(bm: Bitmap, left: Int, top: Int, w: Int, h: Int): FloatArray {
        val pixels = IntArray(w * h)
        bm.getPixels(pixels, 0, w, left, top, w, h)
        val out = FloatArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            out[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        return out
    }

    /** Integral image of sums and squared sums with (w+1)x(h+1) layout. */
    private class Integral(val g: FloatArray, val w: Int, val h: Int) {
        val stride = w + 1
        val sum = DoubleArray((w + 1) * (h + 1))
        val sq = DoubleArray((w + 1) * (h + 1))

        init {
            for (y in 0 until h) {
                var rowSum = 0.0
                var rowSq = 0.0
                val rowOff = y * w
                val curOff = (y + 1) * stride
                val prevOff = y * stride
                for (x in 0 until w) {
                    val v = g[rowOff + x].toDouble()
                    rowSum += v
                    rowSq += v * v
                    sum[curOff + x + 1] = sum[prevOff + x + 1] + rowSum
                    sq[curOff + x + 1] = sq[prevOff + x + 1] + rowSq
                }
            }
        }

        fun boxSum(x: Int, y: Int, bw: Int, bh: Int): Double {
            val x2 = x + bw
            val y2 = y + bh
            return sum[y2 * stride + x2] - sum[y * stride + x2] - sum[y2 * stride + x] + sum[y * stride + x]
        }

        fun boxSq(x: Int, y: Int, bw: Int, bh: Int): Double {
            val x2 = x + bw
            val y2 = y + bh
            return sq[y2 * stride + x2] - sq[y * stride + x2] - sq[y2 * stride + x] + sq[y * stride + x]
        }
    }

    private fun nccAt(
        src: FloatArray, sw: Int, ii: Integral,
        tplZero: FloatArray, tplNorm: Double, tplMean: Double,
        tw: Int, th: Int, x: Int, y: Int
    ): Double {
        val n = (tw * th).toDouble()
        val s = ii.boxSum(x, y, tw, th)
        val s2 = ii.boxSq(x, y, tw, th)
        val imgVar = s2 - (s * s) / n
        if (imgVar < 1e-3) return 0.0
        val imgMean = s / n
        var dot = 0.0
        for (ty in 0 until th) {
            val sOff = (y + ty) * sw + x
            val tOff = ty * tw
            for (tx in 0 until tw) {
                dot += tplZero[tOff + tx] * (src[sOff + tx] - imgMean)
            }
        }
        val denom = tplNorm * sqrt(imgVar)
        return if (denom <= 1e-6) 0.0 else (dot / denom).coerceIn(-1.0, 1.0)
    }

    private fun searchScale(
        src: FloatArray, sw: Int, sh: Int, ii: Integral,
        tplBmp: Bitmap, tw: Int, th: Int,
        minScore: Double, offX: Int, offY: Int, invScale: Double
    ): List<Candidate> {
        if (tw < 6 || th < 6 || tw > sw || th > sh) return emptyList()
        val scaled = if (tplBmp.width == tw && tplBmp.height == th) tplBmp
        else Bitmap.createScaledBitmap(tplBmp, tw, th, true)
        val tg = toGray(scaled, 0, 0, tw, th)
        if (scaled !== tplBmp) scaled.recycle()

        val n = tg.size.toDouble()
        var mean = 0.0
        for (v in tg) mean += v
        mean /= n
        val tz = FloatArray(tg.size)
        var varSum = 0.0
        for (i in tg.indices) {
            val d = (tg[i] - mean).toFloat()
            tz[i] = d
            varSum += d * d
        }
        val tplNorm = sqrt(varSum)
        if (tplNorm < 1e-2) return emptyList()

        // Coarse pass then 1px refinement around strong candidates
        val step = max(1, min(3, min(tw, th) / 14))
        val coarseThreshold = max(0.35, minScore - 0.18)
        val raw = mutableListOf<Candidate>()
        var y = 0
        val maxY = sh - th
        val maxX = sw - tw
        while (y <= maxY) {
            var x = 0
            while (x <= maxX) {
                val sc = nccAt(src, sw, ii, tz, tplNorm, mean, tw, th, x, y)
                if (sc >= coarseThreshold) {
                    var bestSc = sc
                    var bx = x
                    var by = y
                    if (step > 1) {
                        val ry0 = max(0, y - step)
                        val ry1 = min(maxY, y + step)
                        val rx0 = max(0, x - step)
                        val rx1 = min(maxX, x + step)
                        for (ry in ry0..ry1) {
                            for (rx in rx0..rx1) {
                                if (rx == x && ry == y) continue
                                val rsc = nccAt(src, sw, ii, tz, tplNorm, mean, tw, th, rx, ry)
                                if (rsc > bestSc) { bestSc = rsc; bx = rx; by = ry }
                            }
                        }
                    }
                    if (bestSc >= minScore) {
                        raw += Candidate(
                            x = offX + (bx * invScale).roundToInt(),
                            y = offY + (by * invScale).roundToInt(),
                            w = (tw * invScale).roundToInt(),
                            h = (th * invScale).roundToInt(),
                            score = bestSc
                        )
                    }
                }
                x += step
            }
            y += step
        }
        return raw
    }

    private fun nms(cands: List<Candidate>): List<Candidate> {
        val sorted = cands.sortedByDescending { it.score }
        val keep = mutableListOf<Candidate>()
        for (c in sorted) {
            val cx = c.x + c.w / 2.0
            val cy = c.y + c.h / 2.0
            val dup = keep.any { k ->
                val kx = k.x + k.w / 2.0
                val ky = k.y + k.h / 2.0
                val dx = kotlin.math.abs(cx - kx)
                val dy = kotlin.math.abs(cy - ky)
                dx < max(c.w, k.w) * 0.5 && dy < max(c.h, k.h) * 0.5
            }
            if (!dup) keep += c
        }
        return keep
    }

    /**
     * Finds all matches of [template] inside [screen] (optionally clipped to [area]).
     */
    fun find(
        screen: Bitmap,
        template: Bitmap,
        confPct: Int,
        multiScale: Boolean,
        area: Rect?
    ): List<KPService.Hit> {
        val minScore = (confPct.coerceIn(50, 100)) / 100.0
        val left = (area?.left ?: 0).coerceIn(0, screen.width - 1)
        val top = (area?.top ?: 0).coerceIn(0, screen.height - 1)
        val right = (area?.right ?: screen.width).coerceIn(left + 1, screen.width)
        val bottom = (area?.bottom ?: screen.height).coerceIn(top + 1, screen.height)
        val cw = right - left
        val ch = bottom - top

        // Downscale large regions for responsive matching on mobile
        val workScale = when {
            cw > 720 -> 0.5
            else -> 1.0
        }
        val sw = max(1, (cw * workScale).roundToInt())
        val sh = max(1, (ch * workScale).roundToInt())
        val crop = if (left == 0 && top == 0 && cw == screen.width && ch == screen.height) screen
        else Bitmap.createBitmap(screen, left, top, cw, ch)
        val workBmp = if (sw == cw && sh == ch) crop else Bitmap.createScaledBitmap(crop, sw, sh, true)
        if (crop !== screen && crop !== workBmp) crop.recycle()

        val srcGray = toGray(workBmp, 0, 0, sw, sh)
        if (workBmp !== screen) workBmp.recycle()
        val ii = Integral(srcGray, sw, sh)

        val scales = if (multiScale) listOf(0.67, 0.8, 0.9, 1.0, 1.12, 1.25, 1.5) else listOf(1.0)
        val all = mutableListOf<Candidate>()
        val invScale = 1.0 / workScale
        for (sc in scales) {
            val tw = max(1, (template.width * workScale * sc).roundToInt())
            val th = max(1, (template.height * workScale * sc).roundToInt())
            all += searchScale(srcGray, sw, sh, ii, template, tw, th, minScore, left, top, invScale)
        }
        val kept = nms(all)
        return kept.map {
            val r = Rect(it.x, it.y, it.x + it.w, it.y + it.h)
            KPService.Hit("pic ${(it.score * 100).roundToInt()}%", r, null)
        }.sortedWith(compareBy({ it.rect.top / 12 }, { it.rect.left }))
    }
}
