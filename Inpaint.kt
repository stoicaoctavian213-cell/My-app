package com.apple.siri.clean

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.ui.geometry.Offset

object Inpaint {
    fun run(src: Bitmap, strokes: List<List<Offset>>, brush: Float): Bitmap {
        val w = src.width
        val h = src.height
        val mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(mask)
        val p = Paint().apply {
            style = Paint.Style.STROKE; strokeWidth = brush; strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND; color = 0xFF000000.toInt(); isAntiAlias = false
        }
        for (s in strokes) {
            if (s.isEmpty()) continue
            val path = Path()
            s.forEachIndexed { i, o -> if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
            if (s.size == 1) path.lineTo(s[0].x + 0.1f, s[0].y)
            c.drawPath(path, p)
        }
        val mp = IntArray(w * h); mask.getPixels(mp, 0, w, 0, 0, w, h)
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val known = BooleanArray(w * h) { (mp[it] ushr 24) == 0 }
        val idx = (0 until w * h).filter { !known[it] }.toIntArray()
        var remaining = idx.size
        val uI = IntArray(idx.size)
        val uC = IntArray(idx.size)
        var guard = 0
        while (remaining > 0 && guard++ < 600) {
            var n = 0
            for (i in idx) {
                if (known[i]) continue
                val x = i % w; val y = i / w
                var r = 0; var g = 0; var b = 0; var k = 0
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val j = ny * w + nx
                    if (!known[j]) continue
                    val col = px[j]
                    r += (col shr 16) and 255; g += (col shr 8) and 255; b += col and 255; k++
                }
                if (k > 0) { uI[n] = i; uC[n] = (0xFF shl 24) or ((r / k) shl 16) or ((g / k) shl 8) or (b / k); n++ }
            }
            if (n == 0) break
            for (t in 0 until n) { px[uI[t]] = uC[t]; known[uI[t]] = true }
            remaining -= n
        }
        repeat(20) {
            val copy = px.copyOf()
            for (i in idx) {
                val x = i % w; val y = i / w
                var r = 0; var g = 0; var b = 0; var k = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val col = copy[ny * w + nx]
                    r += (col shr 16) and 255; g += (col shr 8) and 255; b += col and 255; k++
                }
                px[i] = (0xFF shl 24) or ((r / k) shl 16) or ((g / k) shl 8) or (b / k)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }
}
