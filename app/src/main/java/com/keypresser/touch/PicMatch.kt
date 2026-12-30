package com.keypresser.touch

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Fast colour (R, G, B) normalized cross-correlation (NCC) template matcher.
 * Averages per-channel scores across R, G and B (handling flat channels by colour
 * closeness so e.g. a red arrow on white never matches a blue arrow on white).
 * Uses half resolution for large regions and coarse-to-fine search for speed.
 */
object PicMatch {
    private data class Candidate(val x: Int, val y: Int, val w: Int, val h: Int, val score: Double)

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

    private class Chan(val data: FloatArray, val ii: Integral)

    private class TplChan(
        val zero: FloatArray,
        val norm: Double,
        val mean: Double,
        val isFlat: Boolean
    )

    private fun toRGB(bm: Bitmap, left: Int, top: Int, w: Int, h: Int): Array<FloatArray> {
        val pixels = IntArray(w * h)
        bm.getPixels(pixels, 0, w, left, top, w, h)
        val r = FloatArray(w * h)
        val g = FloatArray(w * h)
        val b = FloatArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            r[i] = ((p shr 16) and 0xFF).toFloat()
            g[i] = ((p shr 8) and 0xFF).toFloat()
            b[i] = (p and 0xFF).toFloat()
        }
        return arrayOf(r, g, b)
    }

    private fun prepTpl(ch: FloatArray): TplChan {
        val n = ch.size.toDouble()
        var mean = 0.0
        for (v in ch) mean += v
        mean /= n
        val z = FloatArray(ch.size)
        var varSum = 0.0
        for (i in ch.indices) {
            val d = (ch[i] - mean).toFloat()
            z[i] = d
            varSum += d * d
        }
        val norm = sqrt(varSum)
        // Treat very low per-pixel std (< ~2.5 levels) as a flat channel
        val flat = norm / sqrt(n) < 2.5
        return TplChan(z, norm, mean, flat)
    }

    private fun scoreChanAt(
        src: FloatArray, sw: Int, ii: Integral,
        tpl: TplChan, tw: Int, th: Int, x: Int, y: Int
    ): Double {
        val n = (tw * th).toDouble()
        val s = ii.boxSum(x, y, tw, th)
        val s2 = ii.boxSq(x, y, tw, th)
        val imgVar = max(0.0, s2 - (s * s) / n)
        val imgMean = s / n
        if (tpl.isFlat) {
            val imgStd = sqrt(imgVar / n)
            return (1.0 - (abs(imgMean - tpl.mean) + imgStd) / 80.0).coerceIn(-1.0, 1.0)
        }
        if (imgVar < 1e-3) return 0.0
        var dot = 0.0
        val tz = tpl.zero
        for (ty in 0 until th) {
            val sOff = (y + ty) * sw + x
            val tOff = ty * tw
            for (tx in 0 until tw) {
                dot += tz[tOff + tx] * (src[sOff + tx] - imgMean)
            }
        }
        val denom = tpl.norm * sqrt(imgVar)
        val ncc = if (denom <= 1e-6) 0.0 else (dot / denom).coerceIn(-1.0, 1.0)
        val meanDiff = abs(imgMean - tpl.mean)
        val penalty = if (meanDiff <= 25.0) 0.0 else min(0.5, (meanDiff - 25.0) / 200.0)
        return ncc * (1.0 - penalty)
    }

    private fun nccRgbAt(
        chans: Array<Chan>, sw: Int,
        tpls: Array<TplChan>, order: IntArray,
        tw: Int, th: Int, x: Int, y: Int, minPossible: Double
    ): Double {
        val c0 = order[0]
        val s0 = scoreChanAt(chans[c0].data, sw, chans[c0].ii, tpls[c0], tw, th, x, y)
        // Early exit: remaining two channels can contribute at most 2.0 total
        if (s0 + 2.0 < minPossible) return -1.0
        val c1 = order[1]
        val s1 = scoreChanAt(chans[c1].data, sw, chans[c1].ii, tpls[c1], tw, th, x, y)
        if (s0 + s1 + 1.0 < minPossible) return -1.0
        val c2 = order[2]
        val s2 = scoreChanAt(chans[c2].data, sw, chans[c2].ii, tpls[c2], tw, th, x, y)
        return (s0 + s1 + s2) / 3.0
    }

    private fun searchScale(
        chans: Array<Chan>, sw: Int, sh: Int,
        tplBmp: Bitmap, tw: Int, th: Int,
        minScore: Double, offX: Int, offY: Int, invScale: Double
    ): List<Candidate> {
        if (tw < 6 || th < 6 || tw > sw || th > sh) return emptyList()
        val scaled = if (tplBmp.width == tw && tplBmp.height == th) tplBmp
        else Bitmap.createScaledBitmap(tplBmp, tw, th, true)
        val rgb = toRGB(scaled, 0, 0, tw, th)
        if (scaled !== tplBmp) scaled.recycle()

        val tpls = arrayOf(prepTpl(rgb[0]), prepTpl(rgb[1]), prepTpl(rgb[2]))
        if (tpls[0].isFlat && tpls[1].isFlat && tpls[2].isFlat) return emptyList()

        // Evaluate the highest-variance channels first for fastest early-exit
        val order = intArrayOf(0, 1, 2).sortedByDescending { tpls[it].norm }.toIntArray()

        val step = max(1, min(3, min(tw, th) / 14))
        val coarseThreshold = max(0.35, minScore - 0.18)
        val coarseMinSum = coarseThreshold * 3.0
        val raw = mutableListOf<Candidate>()
        val maxY = sh - th
        val maxX = sw - tw
        var y = 0
        while (y <= maxY) {
            var x = 0
            while (x <= maxX) {
                val sc = nccRgbAt(chans, sw, tpls, order, tw, th, x, y, coarseMinSum)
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
                                val rsc = nccRgbAt(chans, sw, tpls, order, tw, th, rx, ry, bestSc * 3.0)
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
                val dx = abs(cx - kx)
                val dy = abs(cy - ky)
                dx < max(c.w, k.w) * 0.5 && dy < max(c.h, k.h) * 0.5
            }
            if (!dup) keep += c
        }
        return keep
    }

    /**
     * Finds all colour matches of [template] inside [screen] (optionally clipped to [area]).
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

        // Downscale large regions by half for responsive matching on mobile
        val workScale = if (cw > 720) 0.5 else 1.0
        val sw = max(1, (cw * workScale).roundToInt())
        val sh = max(1, (ch * workScale).roundToInt())
        val crop = if (left == 0 && top == 0 && cw == screen.width && ch == screen.height) screen
        else Bitmap.createBitmap(screen, left, top, cw, ch)
        val workBmp = if (sw == cw && sh == ch) crop else Bitmap.createScaledBitmap(crop, sw, sh, true)
        if (crop !== screen && crop !== workBmp) crop.recycle()

        val srcRgb = toRGB(workBmp, 0, 0, sw, sh)
        if (workBmp !== screen) workBmp.recycle()
        val chans = arrayOf(
            Chan(srcRgb[0], Integral(srcRgb[0], sw, sh)),
            Chan(srcRgb[1], Integral(srcRgb[1], sw, sh)),
            Chan(srcRgb[2], Integral(srcRgb[2], sw, sh))
        )

        val scales = if (multiScale) listOf(0.67, 0.8, 0.9, 1.0, 1.12, 1.25, 1.5) else listOf(1.0)
        val all = mutableListOf<Candidate>()
        val invScale = 1.0 / workScale
        for (sc in scales) {
            val tw = max(1, (template.width * workScale * sc).roundToInt())
            val th = max(1, (template.height * workScale * sc).roundToInt())
            all += searchScale(chans, sw, sh, template, tw, th, minScore, left, top, invScale)
        }
        val kept = nms(all)
        return kept.map {
            val r = Rect(it.x, it.y, it.x + it.w, it.y + it.h)
            KPService.Hit("pic ${(it.score * 100).roundToInt()}%", r, null)
        }.sortedWith(compareBy({ it.rect.top / 12 }, { it.rect.left }))
    }
}
