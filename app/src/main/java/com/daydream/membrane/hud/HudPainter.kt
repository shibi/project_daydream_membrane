package com.daydream.membrane.hud

import com.daydream.membrane.detect.FillCrop
import com.daydream.membrane.detect.ObjectCatalog
import com.daydream.membrane.detect.TargetMode
import com.daydream.membrane.detect.TargetTracker
import com.daydream.membrane.gl.Color
import com.daydream.membrane.gl.ShapeGeometry
import com.daydream.membrane.gl.TextGeometry
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Lays out and paints the sci-fi HUD from the approved mockup (ar-keys-sample-frame.png).
 *
 * All sizes are in mockup "design units" (the mockup is 1920x1080) scaled by [u], so the
 * HUD keeps its proportions on any landscape screen. Painting is split in two phases so the
 * camera "scan" thumbnail can be drawn between them:
 *   1. [paintBase]    – everything under the thumbnail (panel backdrop, reticle, leader…)
 *   2. [paintOverlay] – the thumbnail's grid, frame and sweep line.
 * Text for both phases is queued into the [TextGeometry] and drawn last.
 */
class HudPainter {
    // ---- palette (from mockups/hud.py) ----
    private val cy = Color.rgb(90, 235, 255)
    private val cyBright = Color.rgb(190, 250, 255)
    private val cyDim = Color.rgb(40, 150, 175)
    private val green = Color.rgb(120, 255, 170)
    private val amber = Color.rgb(255, 196, 92)
    private val white = Color.rgb(235, 253, 255)
    private val red = Color.rgb(255, 70, 70)
    private val panelFill = Color.rgb(8, 38, 48, 184)

    private val cy200 = cy.alpha(200 / 255f)
    private val cy170 = cy.alpha(170 / 255f)
    private val cy120 = cy.alpha(120 / 255f)
    private val cy90 = cy.alpha(90 / 255f)
    private val cy40 = cy.alpha(40 / 255f)
    private val cy35 = cy.alpha(35 / 255f)
    private val cyDim70 = cyDim.alpha(70 / 255f)

    /** Info panel size multiplier (from settings). 1.0 = the original mockup size. */
    @Volatile var panelScale = DEFAULT_PANEL_SCALE

    // ---- per-frame layout (pixels) ----
    private var u = 1f
    /** Design unit inside the panel: [u] times the (clamped) panel scale. */
    private var pu = 1f
    /** Smoothed y where the leader line meets the panel edge. */
    private var attachY = Float.NaN
    private var w = 0f
    private var h = 0f
    private var px0 = 0f
    private var py0 = 0f
    private var px1 = 0f
    private var py1 = 0f

    /** Thumbnail destination in px and source in upright-frame UVs; valid after [paintBase]. */
    val thumbRect = FloatArray(4)
    val thumbUv = FloatArray(4)
    var thumbVisible = 0f
        private set

    // ---- cached strings (rebuilt only when their inputs change) ----
    private var cachedLabelVersion = -1
    private var sObject = "--"
    private var sClass = "--"
    private var sSize = "--"
    private var sTag = ""
    private var sSub = "// LITERT · OBJ-ID ----"
    private var sDist = "--"
    private var sBox = "--"
    private var sEngine = "--"
    private var sConf = "--%"
    private var sConfSmall = ""
    private var sStats = ""
    private var sTelemetry = ""
    private var sGraphRight = ""
    private var sTimer = "T+00:00.00"
    private var lastSlowUpdateNs = 0L

    fun paintBase(
        s: ShapeGeometry, t: TextGeometry, tr: TargetTracker, aim: AimState,
        screenW: Int, screenH: Int, nowNs: Long, timeSec: Float,
        fps: Float, frameMs: Float, camW: Int, camH: Int, previewAspect: Float,
    ) {
        w = screenW.toFloat()
        h = screenH.toFloat()
        u = min(w, h) / 1080f
        // Largest scale that still leaves a margin above and below the panel.
        val maxScale = ((h - 48f * u) / (590f * u)).coerceAtLeast(0.5f)
        pu = u * panelScale.coerceIn(0.5f, maxScale)
        val panelW = 402f * pu
        val panelH = 590f * pu
        px1 = w - 32f * u
        px0 = px1 - panelW
        py0 = (h - panelH) * 0.5f
        py1 = py0 + panelH

        updateStrings(tr, nowNs, fps, frameMs, camW, camH)

        val screenAspect = w / h
        val cx = w * 0.5f
        val cyy = h * 0.5f
        val vis = tr.visibility

        // ---------------- screen frame & corner text ----------------
        screenCorners(s)
        t.draw("AR GLASS  ·  v0.1", 36f * u, 32f * u, 14f * u, cyBright, 0.4f)
        t.draw(sStats, 36f * u, 54f * u, 12f * u, cy200, 0.3f)
        s.disc(w - 132f * u, 42f * u, 6f * u, red, 4f * u)
        t.draw("LIVE", w - 118f * u, 34f * u, 14f * u, white, 0.3f)
        val status = when (aim.phase) {
            AimState.Phase.LOCKED -> "TAP LOCK  ·  TAP EMPTY SPACE OR HOLD TO RESET"
            AimState.Phase.TAP_PENDING -> "IDENTIFYING TAPPED OBJECT..."
            AimState.Phase.IDLE -> "TAP AN OBJECT TO IDENTIFY IT"
            AimState.Phase.CENTER -> if (aim.mode == TargetMode.BOTH) "CENTER TARGET  ·  TAP AN OBJECT TO LOCK" else "IDENTIFY MODE  ·  CENTER TARGET"
        }
        t.draw(status, 36f * u + SETTINGS_BUTTON_DP * density, 1036f * u + (h - 1080f * u), 12f * u, cy200, 0.3f)
        t.drawRight(sTelemetry, w - 112f * u, 1036f * u + (h - 1080f * u), 12f * u, cy200, 0.3f)

        // ---------------- reticle ----------------
        // Follows the aim state: center, the tap point, or the locked object, with a lock-on
        // "zoom in" after each tap.
        val retx = if (aim.reticleX.isNaN()) cx else aim.reticleX
        val rety = if (aim.reticleY.isNaN()) cyy else aim.reticleY
        val rs = aim.reticleScale(nowNs)
        val idle = aim.phase == AimState.Phase.IDLE
        s.opacity = if (idle) 0.45f else 1f
        val searching = 1f - vis
        val spin = timeSec * (0.05f + 0.25f * searching) + if (aim.phase == AimState.Phase.TAP_PENDING) timeSec * 0.8f else 0f
        s.ring(retx, rety, 46f * u * rs, 1.6f * u, cy.alpha(0.86f), 4f * u)
        s.ring(retx, rety, 64f * u * rs, 2.4f * u, cy.alpha(0.75f), 5f * u, gaps = 4, gapPx = 34f * u, phaseTurns = spin)
        val tk = 22f * u
        val ti = 8f * u
        s.line(retx - tk, rety, retx - ti, rety, 1.6f * u, cyBright, 3f * u)
        s.line(retx + ti, rety, retx + tk, rety, 1.6f * u, cyBright, 3f * u)
        s.line(retx, rety - tk, retx, rety - ti, 1.6f * u, cyBright, 3f * u)
        s.line(retx, rety + ti, retx, rety + tk, 1.6f * u, cyBright, 3f * u)
        s.line(retx, rety + 78f * u * rs, retx, rety + 94f * u * rs, 1.6f * u, cy200, 2f * u)
        s.line(retx - 94f * u * rs, rety, retx - 78f * u * rs, rety, 1.6f * u, cy200, 2f * u)
        s.disc(retx, rety, 3f * u, cyBright, 4f * u)
        s.opacity = 1f
        // Brief "no object" note where a tap found nothing.
        val sinceMiss = (nowNs - aim.missTimeNs) / 1e9f
        if (aim.missTimeNs != 0L && sinceMiss < 1.2f) {
            t.opacity = 1f - sinceMiss / 1.2f
            t.draw("NO OBJECT HERE", aim.tapX - t.width(14, 13f * u) / 2f, aim.tapY + 100f * u, 13f * u, amber, 0.4f)
            t.opacity = 1f
        }

        // ---------------- target box, label, leader ----------------
        val bl = FillCrop.frameToScreenX(tr.box[0], previewAspect, screenAspect) * w
        val bt = FillCrop.frameToScreenY(tr.box[1], previewAspect, screenAspect) * h
        val br = FillCrop.frameToScreenX(tr.box[2], previewAspect, screenAspect) * w
        val bb = FillCrop.frameToScreenY(tr.box[3], previewAspect, screenAspect) * h
        if (vis > 0.01f) {
            s.opacity = vis
            t.opacity = vis
            brackets(s, bl, bt, br, bb)
            val tagSize = 13f * u * max(1f, pu / u * 0.8f)
            t.draw(sTag, bl, bt - tagSize * 2f, tagSize, cyBright, 0.4f)
            t.drawRight(sConfSmall, br - 28f * u, bb + 10f * u, 12f * u, cy200, 0.3f)

            // The leader starts on the tracked object (right of its center, inside the box), so it
            // follows the object as the camera moves, and ends exactly on the panel's left edge.
            val bcx = (bl + br) * 0.5f
            val bcy = (bt + bb) * 0.5f
            val ax = (bcx + (br - bl) * 0.2f).coerceAtMost(px0 - 40f * u)
            val ay = bcy
            val lo = py0 + 60f * pu
            val hi = py1 - 60f * pu
            val targetY = ay.coerceIn(lo, max(lo, hi))
            attachY = if (attachY.isNaN()) targetY else attachY + (targetY - attachY) * 0.25f
            val edgeX = px0 - 1f * u
            val ex = (ax + max(40f * u, (edgeX - ax) * 0.35f)).coerceAtMost(edgeX - 24f * u)
            s.ring(ax, ay, 9f * u, 1.6f * u, cy200, 4f * u)
            s.disc(ax, ay, 4f * u, cyBright, 6f * u)
            s.line(ax, ay, ex, attachY, 1.6f * u, cyBright, 6f * u)
            s.line(ex, attachY, edgeX - 12f * u, attachY, 1.6f * u, cyBright, 6f * u)
            s.arrowRight(edgeX, attachY, 14f * u, cyBright, 5f * u)
            s.disc(px0, attachY, 3f * u, cyBright, 5f * u)
            s.opacity = 1f
            t.opacity = 1f
        } else {
            attachY = Float.NaN
        }

        // ---------------- panel ----------------
        val ch = 26f * pu
        val pcx = (px0 + px1) * 0.5f
        val pcy = (py0 + py1) * 0.5f
        val phw = (px1 - px0) * 0.5f
        val phh = (py1 - py0) * 0.5f
        s.boxFill(pcx, pcy, phw, phh, ch, panelFill, scanlines = 0.06f)
        s.boxStroke(pcx, pcy, phw, phh, ch, 1.4f * pu, cy.alpha(0.78f), 2.5f * pu)
        panelAccents(s, ch)
        for (i in 0 until 6) {
            val yy = py0 + (70f + i * 12f) * pu
            s.line(px1 + 6f * pu, yy, px1 + 14f * pu, yy, 1.5f * pu, cy170, 0f)
        }

        val pad = 22f * pu
        val tx = px0 + pad
        val txr = px1 - pad
        t.draw("TARGET ANALYSIS", tx, py0 + 16f * pu, 19f * pu, cyBright, 0.6f)
        val liveColor = if (tr.isLocked) green else amber
        s.disc(px1 - 61f * pu, py0 + 27f * pu, 5f * pu, liveColor, 4f * pu)
        t.draw(if (tr.isLocked) "LIVE" else "SCAN", px1 - 50f * pu, py0 + 18f * pu, 13f * pu, liveColor, 0.4f)
        t.draw(sSub, tx, py0 + 44f * pu, 12f * pu, cy.alpha(0.75f), 0.3f)
        s.line(tx, py0 + 68f * pu, txr, py0 + 68f * pu, 1f * pu, cy120, 0f)
        s.line(tx, py0 + 68f * pu, tx + 90f * pu, py0 + 68f * pu, 2.5f * pu, cyBright, 3f * pu)

        // Thumbnail placement (drawn by the renderer between the two phases).
        thumbRect[0] = tx; thumbRect[1] = py0 + 84f * pu
        thumbRect[2] = txr; thumbRect[3] = py0 + 244f * pu
        computeThumbUv(tr, previewAspect)
        thumbVisible = vis
        s.rectFill(thumbRect[0], thumbRect[1], thumbRect[2], thumbRect[3], Color.rgb(10, 40, 52, 200))

        // Data rows.
        var ry = py0 + 262f * pu
        for (i in ROWS.indices) {
            val value = when (i) { 0 -> sObject; 1 -> sClass; 2 -> sSize; 3 -> sDist; 4 -> sBox; else -> sEngine }
            t.draw(ROWS[i], tx, ry, 14f * pu, cy200, 0.3f)
            t.draw(value, tx + 120f * pu, ry - 1f * pu, 15f * pu, white, 0.35f)
            ry += 28f * pu
            s.line(tx, ry - 6f * pu, txr, ry - 6f * pu, 1f * pu, cy40, 0f)
        }

        // Confidence bar.
        ry += 6f * pu
        t.draw("CONFIDENCE", tx, ry, 14f * pu, cy200, 0.3f)
        t.drawRight(sConf, txr, ry - 3f * pu, 20f * pu, cyBright, 0.6f)
        val by = ry + 28f * pu
        val segs = 25
        val bw = txr - tx
        val on = if (tr.label != null) Math.round(segs * tr.score) else 0
        for (i in 0 until segs) {
            val sx0 = tx + i * bw / segs
            s.rectFill(sx0, by, sx0 + bw / segs - 3f * pu, by + 10f * pu, if (i < on) cyBright else cyDim70)
        }
        ry = by + 28f * pu

        // Confidence trace.
        val g0x = tx
        val g0y = ry + 12f * pu
        val g1x = txr
        val g1y = ry + 58f * pu
        t.draw("CONFIDENCE TRACE", g0x, g0y - 14f * pu, 10f * pu, cy.alpha(0.63f), 0.2f)
        t.drawRight(sGraphRight, g1x, g0y - 14f * pu, 10f * pu, cy.alpha(0.63f), 0.2f)
        s.line(g0x, g1y, g1x, g1y, 1f * pu, cy90, 0f)
        val n = tr.historySize
        if (n >= 2) {
            val hist = tr.history
            val start = (tr.historyHead - n + TargetTracker.HISTORY) % TargetTracker.HISTORY
            var lx = 0f
            var ly = 0f
            for (i in 0 until n) {
                val v = hist[(start + i) % TargetTracker.HISTORY].coerceIn(0f, 1f)
                val gx = g0x + (g1x - g0x) * i / (TargetTracker.HISTORY - 1)
                val gy = g1y - 4f * pu - v * (g1y - g0y - 8f * pu)
                if (i > 0) s.line(lx, ly, gx, gy, 1.4f * pu, cy.alpha(0.86f), 1.5f * pu)
                lx = gx; ly = gy
            }
        }

        // Footer.
        val fy = py1 - 30f * pu
        if (tr.isLocked) t.draw(if (aim.phase == AimState.Phase.LOCKED) "▸ TAP LOCKED" else "▸ TRACKING LOCKED", tx, fy, 12f * pu, green, 0.4f)
        else t.draw("▸ SEARCHING", tx, fy, 12f * pu, amber, 0.4f)
        t.drawRight(sTimer, txr, fy, 12f * pu, cy.alpha(0.7f), 0.3f)
    }

    fun paintOverlay(s: ShapeGeometry, t: TextGeometry, timeSec: Float) {
        val x0 = thumbRect[0]; val y0 = thumbRect[1]; val x1 = thumbRect[2]; val y1 = thumbRect[3]
        val tw = x1 - x0
        val th = y1 - y0
        for (i in 1 until 8) {
            val gx = x0 + i * tw / 8f
            s.line(gx, y0, gx, y1, 1f * pu, cy35, 0f)
        }
        for (i in 1 until 5) {
            val gy = y0 + i * th / 5f
            s.line(x0, gy, x1, gy, 1f * pu, cy35, 0f)
        }
        s.polyline(cy.alpha(0.6f), 1f * pu, 0f, x0, y0, x1, y0, x1, y1, x0, y1, x0, y0)
        // Sweep line with a fading trail.
        val sy = y0 + th * ((timeSec / 2.4f) % 1f)
        s.rectFill(x0, max(y0, sy - 26f * pu), x1, sy, cyBright.alpha(0.12f))
        s.line(x0, sy, x1, sy, 1.6f * pu, cyBright, 4f * pu)
        t.draw("SCAN · EDGE MAP", x0 + 6f * pu, y0 + 4f * pu, 11f * pu, cyBright.alpha(0.86f), 0.2f)
        t.drawRight("ROI 1:1", x1 - 8f * pu, y1 - 18f * pu, 11f * pu, cyBright.alpha(0.86f), 0.2f)
    }

    // ---------------------------------------------------------------------------------

    private fun updateStrings(tr: TargetTracker, nowNs: Long, fps: Float, frameMs: Float, camW: Int, camH: Int) {
        val label = tr.label
        if (tr.labelVersion != cachedLabelVersion) {
            cachedLabelVersion = tr.labelVersion
            if (label != null) {
                val info = ObjectCatalog.info(label)
                val id = label.hashCode() and 0xFFFF
                sObject = label.uppercase(Locale.US)
                sClass = info?.category ?: "UNCATALOGUED"
                sSize = if (info != null) String.format(Locale.US, "%.2f M", info.typicalSizeM) else "--"
                sTag = String.format(Locale.US, "%s  [ID 0x%04X]", sObject, id)
                sSub = String.format(Locale.US, "// LITERT · OBJ-ID 0x%04X", id)
            } else {
                sObject = "--"; sClass = "--"; sSize = "--"; sTag = ""
                sSub = "// LITERT · OBJ-ID ----"
            }
        }
        if (nowNs - lastSlowUpdateNs < 200_000_000L) return
        lastSlowUpdateNs = nowNs

        val bw = tr.box[2] - tr.box[0]
        val bh = tr.box[3] - tr.box[1]
        if (label != null) {
            val d = ObjectCatalog.estimateDistanceM(label, bw, bh, tr.fovX, tr.fovY)
            sDist = if (d.isNaN()) "--" else String.format(Locale.US, "%.2f M", d)
            sBox = String.format(Locale.US, "%d%% x %d%%", Math.round(bw * 100), Math.round(bh * 100))
            val pct = Math.round(tr.score * 100)
            sConf = "$pct%"
            sConfSmall = "$pct%"
            val secs = (nowNs - tr.lockedSinceNs) / 1e9
            val m = (secs / 60).toInt()
            sTimer = String.format(Locale.US, "T+%02d:%05.2f", m, secs - m * 60)
        } else {
            sDist = "--"; sBox = "--"; sConf = "--%"; sConfSmall = ""
            sTimer = "T+--:--.--"
        }
        sEngine = String.format(Locale.US, "%s · %.0f MS", tr.backend, tr.inferenceMs)
        sStats = String.format(Locale.US, "CAM %dx%d  ·  GPU COMPOSITE  ·  %.1f MS", camW, camH, frameMs)
        sTelemetry = String.format(Locale.US, "DET %.0f HZ   INFER %.0f MS   %.0f FPS", tr.detectionHz, tr.inferenceMs, fps)
        sGraphRight = String.format(Locale.US, "%.0f HZ · %s", tr.detectionHz, tr.backend)
    }

    /** Thumbnail UVs: the target box (or the center when idle), padded, matching the thumb aspect. */
    private fun computeThumbUv(tr: TargetTracker, frameAspect: Float) {
        val hasBox = tr.label != null || tr.visibility > 0.01f
        val cxu = if (hasBox) (tr.box[0] + tr.box[2]) * 0.5f else 0.5f
        val cyv = if (hasBox) (tr.box[1] + tr.box[3]) * 0.5f else 0.5f
        val bw = if (hasBox) (tr.box[2] - tr.box[0]) else 0.3f
        val bh = if (hasBox) (tr.box[3] - tr.box[1]) else 0.3f
        val thumbAspect = (thumbRect[2] - thumbRect[0]) / (thumbRect[3] - thumbRect[1])
        // Work in frame pixels-ish units: width units = u * frameAspect, height units = v.
        var spanU = max(bw * 1.15f, 0.08f)
        var spanV = spanU * frameAspect / thumbAspect
        if (spanV < bh * 1.15f) {
            spanV = bh * 1.15f
            spanU = spanV * thumbAspect / frameAspect
        }
        spanU = min(spanU, 1f)
        spanV = min(spanV, 1f)
        val u0 = (cxu - spanU / 2f).coerceIn(0f, 1f - spanU)
        val v0 = (cyv - spanV / 2f).coerceIn(0f, 1f - spanV)
        thumbUv[0] = u0; thumbUv[1] = v0; thumbUv[2] = u0 + spanU; thumbUv[3] = v0 + spanV
    }

    private fun screenCorners(s: ShapeGeometry) {
        val m = 20f * u
        val l = 26f * u
        val wd = 1.6f * u
        val c = cy.alpha(0.7f)
        s.polyline(c, wd, 2f * u, m, m + l, m, m, m + l, m)
        s.polyline(c, wd, 2f * u, w - m - l, m, w - m, m, w - m, m + l)
        s.polyline(c, wd, 2f * u, m, h - m - l, m, h - m, m + l, h - m)
        s.polyline(c, wd, 2f * u, w - m - l, h - m, w - m, h - m, w - m, h - m - l)
    }

    private fun brackets(s: ShapeGeometry, l: Float, t: Float, r: Float, b: Float) {
        val len = min(38f * u, min(r - l, b - t) * 0.4f)
        val wd = 2f * u
        val g = 4f * u
        s.polyline(cy, wd, g, l, t + len, l, t, l + len, t)
        s.polyline(cy, wd, g, r - len, t, r, t, r, t + len)
        s.polyline(cy, wd, g, l, b - len, l, b, l + len, b)
        s.polyline(cy, wd, g, r - len, b, r, b, r, b - len)
    }

    private fun panelAccents(s: ShapeGeometry, ch: Float) {
        val a = 34f * pu
        val wd = 4f * pu
        val g = 3f * pu
        s.polyline(cyBright, wd, g, px0, py0 + a, px0, py0, px0 + a, py0)
        s.polyline(cyBright, wd, g, px1 - ch - a, py0, px1 - ch, py0, px1, py0 + ch, px1, py0 + ch + a)
        s.polyline(cyBright, wd, g, px1, py1 - a, px1, py1, px1 - a, py1)
        s.polyline(cyBright, wd, g, px0 + ch + a, py1, px0 + ch, py1, px0, py1 - ch, px0, py1 - ch - a)
    }

    /** Screen density (px per dp), set by the activity so GL text can avoid Android views. */
    @Volatile var density = 2.75f

    companion object {
        const val DEFAULT_PANEL_SCALE = 1.6f
        /** Width reserved at the bottom-left for the settings button, in dp. */
        const val SETTINGS_BUTTON_DP = 64f
        private val ROWS = arrayOf("OBJECT", "CLASS", "TYP. SIZE", "EST. DIST", "ROI", "ENGINE")
    }
}
