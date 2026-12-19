package krazy.books.reader.ui.reader.viewers


import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Canvas as AndroidCanvas
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin


internal fun effectiveTurnDurationMs(durationMs: Int): Int = durationMs.coerceIn(320, 1000)


internal fun effectiveTurnMeshPoints(meshPoints: Int): Int = meshPoints.coerceIn(128, 256)


private val TurnEasing = CubicBezierEasing(0.35f, 0f, 0.25f, 1f)
private const val CURL_RADIUS = 0.10f // fraction of page width
private val PI_F = PI.toFloat()
private val HALF_PI = (PI / 2.0).toFloat()


/**
 * Head-on cylinder page curl, drawn strip by strip on a plain canvas.
 * No vertical scaling: the fold reads through shading, shadows and the paper back.
 * Name kept so no call site changes.
 */
@Composable
fun PageTurnWrinkleGLView(
    bitmap: Bitmap?,
    turnDirection: Int,
    enableWrinkleMesh: Boolean,
    meshPoints: Int,
    durationMs: Int,
    tintColor: Color = Color.White,
    onAnimationFinished: (Bitmap) -> Unit,
    turnEpoch: Int = 0,
    startAnimation: Boolean = true,
    modifier: Modifier = Modifier
) {
    val page = bitmap?.takeIf { !it.isRecycled } ?: return
    PageCurl(
        page = page,
        direction = turnDirection,
        wrinkle = enableWrinkleMesh,
        meshPoints = meshPoints,
        durationMs = durationMs,
        tint = tintColor,
        epoch = turnEpoch,
        start = startAnimation,
        onFinished = onAnimationFinished,
        modifier = modifier
    )
}


private class CurlScratch(cols: Int) {
    val xs = FloatArray(cols + 1)
    val th = FloatArray(cols + 1)
    val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    val fill = Paint()
    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    val src = Rect()
    val dst = RectF()
}


@Composable
private fun PageCurl(
    page: Bitmap,
    direction: Int,
    wrinkle: Boolean,
    meshPoints: Int,
    durationMs: Int,
    tint: Color,
    epoch: Int,
    start: Boolean,
    onFinished: (Bitmap) -> Unit,
    modifier: Modifier
) {
    val flip = direction < 0
    val duration = effectiveTurnDurationMs(durationMs)
    val cols = (effectiveTurnMeshPoints(meshPoints) / 3).coerceIn(48, 80)
    val finish by rememberUpdatedState(onFinished)
    val finished = remember(page, epoch, flip) { BooleanArray(1) }
    val progress = remember(page, epoch, flip) { Animatable(0f) }
    val scratch = remember(cols) { CurlScratch(cols) }


    LaunchedEffect(page, epoch, flip, start) {
        progress.snapTo(0f)
        if (!start) return@LaunchedEffect
        // Let the live page paint underneath before the flap starts revealing it.
        repeat(3) { withFrameNanos { } }
        progress.animateTo(1f, tween(duration, easing = TurnEasing))
        if (!finished[0]) {
            finished[0] = true
            finish(page)
        }
    }


    // Never leave the snapshot covering the reader.
    LaunchedEffect(page, epoch, flip) {
        delay(duration + 1500L)
        if (!finished[0]) {
            finished[0] = true
            finish(page)
        }
    }


    Canvas(modifier = modifier.fillMaxSize()) {
        if (page.isRecycled) return@Canvas
        val p = progress.value
        drawIntoCanvas { c ->
            drawCurl(
                nc = c.nativeCanvas,
                bmp = page,
                w = size.width,
                h = size.height,
                p = p,
                flip = flip,
                wrinkle = wrinkle,
                tr = tint.red,
                tg = tint.green,
                tb = tint.blue,
                cols = cols,
                s = scratch
            )
        }
    }
}


private fun argb(a: Float, r: Float, g: Float, b: Float): Int =
    android.graphics.Color.argb(
        (a.coerceIn(0f, 1f) * 255f).toInt(),
        (r.coerceIn(0f, 1f) * 255f).toInt(),
        (g.coerceIn(0f, 1f) * 255f).toInt(),
        (b.coerceIn(0f, 1f) * 255f).toInt()
    )


private fun drawSlice(
    nc: AndroidCanvas,
    bmp: Bitmap,
    s: CurlScratch,
    srcL: Float,
    srcR: Float,
    dl: Float,
    dr: Float,
    h: Float,
    flipped: Boolean
) {
    val bw = bmp.width
    val sl = (srcL * bw).toInt().coerceIn(0, bw - 1)
    val sr = (srcR * bw).toInt().coerceIn(sl + 1, bw)
    s.src.set(sl, 0, sr, bmp.height)
    s.dst.set(dl, 0f, dr, h)
    if (flipped) {
        nc.save()
        nc.scale(-1f, 1f, (dl + dr) / 2f, 0f)
        nc.drawBitmap(bmp, s.src, s.dst, s.bmpPaint)
        nc.restore()
    } else {
        nc.drawBitmap(bmp, s.src, s.dst, s.bmpPaint)
    }
}


private fun drawCurl(
    nc: AndroidCanvas,
    bmp: Bitmap,
    w: Float,
    h: Float,
    p: Float,
    flip: Boolean,
    wrinkle: Boolean,
    tr: Float,
    tg: Float,
    tb: Float,
    cols: Int,
    s: CurlScratch
) {
    if (w <= 0f || h <= 0f) return
    val r = CURL_RADIUS
    val foldU = 1f - p * 1.25f
    val foldX = foldU * w
    val k = min(1f, p / 0.08f) * min(1f, (1f - p) / 0.18f)


    nc.save()
    if (flip) nc.scale(-1f, 1f, w / 2f, 0f)


    // 1. Flat part of the old page, left of the fold.
    if (foldX > 0f) {
        nc.save()
        nc.clipRect(0f, 0f, min(foldX, w), h)
        drawSlice(nc, bmp, s, 0f, 1f, 0f, w, h, flip)
        nc.restore()
    }


    val uStart = max(foldU, 0f)
    if (uStart < 1f) {
        val du = (1f - uStart) / cols
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE


        for (i in 0..cols) {
            val u = uStart + i * du
            val dist = u - foldU
            val arc = dist / r
            val x: Float
            val th: Float
            if (arc <= PI_F) {
                th = arc
                x = foldU + r * sin(th)
            } else {
                th = PI_F
                x = foldU - (dist - PI_F * r)
            }
            s.xs[i] = x
            s.th[i] = th
            if (x < minX) minX = x
            if (x > maxX) maxX = x
        }
        val minPx = minX * w
        val maxPx = maxX * w


        // 2. Shadow the lifted flap throws on the flat page beneath it.
        if (k > 0f && minPx > 0f) {
            val sw = w * 0.06f
            s.fill.shader = LinearGradient(
                minPx, 0f, minPx - sw, 0f,
                argb(0.26f * k, 0f, 0f, 0f), 0,
                Shader.TileMode.CLAMP
            )
            nc.drawRect(max(0f, minPx - sw), 0f, minPx, h, s.fill)
            s.fill.shader = null
        }


        // 3. Shadow cast onto the page being revealed (right of the curl).
        if (k > 0f && maxPx < w) {
            val sw = w * 0.15f
            s.fill.shader = LinearGradient(
                maxPx, 0f, maxPx + sw, 0f,
                intArrayOf(argb(0.38f * k, 0f, 0f, 0f), argb(0.10f * k, 0f, 0f, 0f), 0),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            nc.drawRect(maxPx, 0f, w, h, s.fill)
            s.fill.shader = null
        }


        // 4. The flap itself, strip by strip, in increasing u so later strips sit on top.
        val pr = (tr + 0.96f) / 2f * 0.97f
        val pg = (tg + 0.94f) / 2f * 0.97f
        val pb = (tb + 0.90f) / 2f * 0.97f
        for (i in 0 until cols) {
            val x0 = s.xs[i] * w
            val x1 = s.xs[i + 1] * w
            val dl = floor(min(x0, x1))
            val dr = ceil(max(x0, x1))
            if (dr - dl < 0.3f) continue
            if (dr < -2f || dl > w + 2f) continue


            val thm = (s.th[i] + s.th[i + 1]) * 0.5f
            val back = thm > HALF_PI
            val u0 = uStart + i * du
            val u1 = u0 + du
            val drawFlipped = back != flip
            val sl = if (flip) 1f - u1 else u0
            val sr = if (flip) 1f - u0 else u1


            drawSlice(nc, bmp, s, sl, sr, dl, dr, h, drawFlipped)


            val wob = if (wrinkle && thm > 0.05f) 0.05f * sin(i * 1.7f + p * 8f) else 0f
            if (back) {
                // Paper back: mostly paper colour, faint ghost of the print showing through.
                s.fill.color = argb(0.80f, pr, pg, pb)
                nc.drawRect(dl, 0f, dr, h, s.fill)
                val dark = 0.07f + 0.30f * sin(thm) + wob
                s.fill.color = argb(dark, 0f, 0f, 0f)
                nc.drawRect(dl, 0f, dr, h, s.fill)
            } else if (thm > 0.02f) {
                val dark = 0.30f * sin(thm) + wob
                s.fill.color = argb(dark, 0f, 0f, 0f)
                nc.drawRect(dl, 0f, dr, h, s.fill)
                val hl = max(0f, 1f - abs(thm - 0.6f) / 0.5f) * 0.20f
                if (hl > 0f) {
                    s.fill.color = argb(hl, 1f, 1f, 1f)
                    nc.drawRect(dl, 0f, dr, h, s.fill)
                }
            }
        }


        // 5. Page edge line on the free edge of the flap.
        val edgeX = s.xs[cols] * w
        if (k > 0f && edgeX > -2f && edgeX < w + 2f) {
            s.line.strokeWidth = max(1f, w / 600f)
            s.line.color = argb(0.40f * k, 0f, 0f, 0f)
            nc.drawLine(edgeX, 0f, edgeX, h, s.line)
        }
    }


    nc.restore()
}


/**
 * Builds a snapshot of exactly what a bitmap-based viewer (comic / PDF / DJVU / XPS / SVG)
 * has on screen: surface background + the page(s) fitted the same way the Row lays them out.
 */
internal fun composeFitSnapshot(
    width: Int,
    height: Int,
    background: Int,
    left: Bitmap?,
    right: Bitmap?,
    filter: android.graphics.ColorFilter?
): Bitmap? {
    val l = left?.takeIf { !it.isRecycled } ?: return null
    if (width <= 0 || height <= 0) return null
    return runCatching {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(out)
        canvas.drawColor(background)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = filter }
        val rt = right?.takeIf { !it.isRecycled }
        if (rt == null) {
            drawFit(canvas, l, 0f, width.toFloat(), height.toFloat(), paint)
        } else {
            val half = width / 2f
            drawFit(canvas, l, 0f, half, height.toFloat(), paint)
            drawFit(canvas, rt, half, half, height.toFloat(), paint)
        }
        out
    }.getOrNull()
}


private fun drawFit(canvas: AndroidCanvas, bmp: Bitmap, x: Float, w: Float, h: Float, paint: Paint) {
    val s = min(w / bmp.width, h / bmp.height)
    val dw = bmp.width * s
    val dh = bmp.height * s
    val dx = x + (w - dw) / 2f
    val dy = (h - dh) / 2f
    canvas.drawBitmap(bmp, null, RectF(dx, dy, dx + dw, dy + dh), paint)
}
