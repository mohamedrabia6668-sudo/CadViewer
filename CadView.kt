package com.example.cadviewer

import android.content.Context
import android.graphics.*
import android.view.*
import java.util.Locale
import kotlin.math.*

sealed class Ent { abstract val layer: String }
data class Ln(val x1: Double, val y1: Double, val x2: Double, val y2: Double, override val layer: String = "0") : Ent()
data class Circ(val cx: Double, val cy: Double, val r: Double, override val layer: String = "0") : Ent()
data class Arc(val cx: Double, val cy: Double, val r: Double, val a0: Double, val a1: Double, override val layer: String = "0") : Ent()
data class Poly(val pts: List<Pair<Double, Double>>, val closed: Boolean, override val layer: String = "0") : Ent()
data class Txt(val x: Double, val y: Double, val h: Double, val s: String, override val layer: String = "0") : Ent()

enum class Tool { PAN, LINE, CIRCLE, RECT, MEASURE, ERASE }

class CadView(ctx: Context) : View(ctx) {
    var ents = mutableListOf<Ent>()
    val hidden = mutableSetOf<String>()
    var onInfo: (String) -> Unit = {}
    var currentLayer = "0"
    var ortho = false
    var showDims = false
        set(v) { field = v; invalidate() }

    private var dragStart: Pair<Double, Double>? = null
    private var dragCur: Pair<Double, Double>? = null
    private var meas: Pair<Pair<Double, Double>, Pair<Double, Double>>? = null
    private var liveText = ""
    private var selected: Ent? = null
    private var multi = false

    var tool = Tool.PAN
        set(v) { field = v; dragStart = null; dragCur = null; meas = null; selected = null; onInfo(hint(v)); invalidate() }

    private val m = Matrix()
    private val inv = Matrix()
    private val undo = ArrayDeque<List<Ent>>()
    private val sp = ctx.resources.displayMetrics.scaledDensity
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 214, 102); textSize = 11 * sp; textAlign = Paint.Align.CENTER }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15 * sp; textAlign = Paint.Align.CENTER }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(210, 0, 0, 0) }

    private fun hint(t: Tool) = when (t) {
        Tool.PAN -> "اضغط على أي عنصر لمعرفة بياناته • اسحب للتحريك • اضغط مرتين للملاءمة"
        Tool.LINE -> "اسحب لرسم خط وهتشوف الطول مباشرة"
        Tool.CIRCLE -> "اسحب من المركز لتحديد نصف القطر"
        Tool.RECT -> "اسحب من ركن لركن"
        Tool.MEASURE -> "اسحب بين نقطتين لقياس المسافة"
        Tool.ERASE -> "اضغط على عنصر لمسحه"
    }
    private fun isDrawTool() = tool == Tool.LINE || tool == Tool.CIRCLE || tool == Tool.RECT || tool == Tool.MEASURE
    private fun f(d: Double) = String.format(Locale.US, "%.3f", d)

    private fun scale(): Float { val v = FloatArray(9); m.getValues(v); return abs(v[Matrix.MSCALE_X]).coerceAtLeast(1e-9f) }
    private fun toWorld(x: Float, y: Float): Pair<Double, Double> {
        m.invert(inv); val p = floatArrayOf(x, y); inv.mapPoints(p); return p[0].toDouble() to p[1].toDouble()
    }

    fun load(list: List<Ent>) { ents = list.toMutableList(); undo.clear(); hidden.clear(); selected = null; meas = null; post { fit() } }
    fun layers() = ents.map { it.layer }.distinct().sorted()

    fun fit() {
        val pts = ents.filter { it.layer !in hidden }.flatMap { snapPoints(it) + extent(it) }
        if (pts.isEmpty() || width == 0) { m.reset(); m.postScale(1f, -1f); m.postTranslate(40f, height - 40f); invalidate(); return }
        val minX = pts.minOf { it.first }; val maxX = pts.maxOf { it.first }
        val minY = pts.minOf { it.second }; val maxY = pts.maxOf { it.second }
        val pad = 40f
        val s = min((width - 2 * pad) / max(maxX - minX, 1e-9), (height - 2 * pad) / max(maxY - minY, 1e-9)).toFloat()
        m.reset(); m.postTranslate(-minX.toFloat(), -minY.toFloat()); m.postScale(s, -s); m.postTranslate(pad, height - pad)
        invalidate()
    }

    private fun extent(e: Ent): List<Pair<Double, Double>> = when (e) {
        is Circ -> listOf(e.cx - e.r to e.cy - e.r, e.cx + e.r to e.cy + e.r)
        is Arc -> listOf(e.cx - e.r to e.cy - e.r, e.cx + e.r to e.cy + e.r)
        else -> emptyList()
    }
    private fun snapPoints(e: Ent): List<Pair<Double, Double>> = when (e) {
        is Ln -> listOf(e.x1 to e.y1, e.x2 to e.y2, (e.x1 + e.x2) / 2 to (e.y1 + e.y2) / 2)
        is Circ -> listOf(e.cx to e.cy)
        is Arc -> listOf(e.cx to e.cy,
            e.cx + e.r * cos(Math.toRadians(e.a0)) to e.cy + e.r * sin(Math.toRadians(e.a0)),
            e.cx + e.r * cos(Math.toRadians(e.a1)) to e.cy + e.r * sin(Math.toRadians(e.a1)))
        is Poly -> e.pts
        is Txt -> listOf(e.x to e.y)
    }

    private fun snap(p: Pair<Double, Double>): Pair<Double, Double> {
        val tol = 20.0 / scale()
        return ents.filter { it.layer !in hidden }.flatMap { snapPoints(it) }
            .minByOrNull { hypot(it.first - p.first, it.second - p.second) }
            ?.takeIf { hypot(it.first - p.first, it.second - p.second) < tol } ?: p
    }

    private fun push() { undo.addLast(ents.toList()); if (undo.size > 100) undo.removeFirst() }
    fun undo() { if (undo.isNotEmpty()) { ents = undo.removeLast().toMutableList(); selected = null; invalidate() } }
    private fun add(e: Ent) { push(); ents.add(e) }

    private fun segDist(px: Double, py: Double, x1: Double, y1: Double, x2: Double, y2: Double): Double {
        val dx = x2 - x1; val dy = y2 - y1; val l2 = dx * dx + dy * dy
        val t = if (l2 == 0.0) 0.0 else (((px - x1) * dx + (py - y1) * dy) / l2).coerceIn(0.0, 1.0)
        return hypot(px - (x1 + t * dx), py - (y1 + t * dy))
    }
    private fun dist(e: Ent, x: Double, y: Double): Double = when (e) {
        is Ln -> segDist(x, y, e.x1, e.y1, e.x2, e.y2)
        is Circ -> abs(hypot(x - e.cx, y - e.cy) - e.r)
        is Arc -> abs(hypot(x - e.cx, y - e.cy) - e.r)
        is Poly -> { val p = if (e.closed) e.pts + e.pts.first() else e.pts
            p.zipWithNext().minOfOrNull { (a, b) -> segDist(x, y, a.first, a.second, b.first, b.second) } ?: Double.MAX_VALUE }
        is Txt -> hypot(x - e.x, y - e.y)
    }

    private fun polyLen(e: Poly): Double {
        val p = if (e.closed) e.pts + e.pts.first() else e.pts
        return p.zipWithNext().sumOf { (a, b) -> hypot(b.first - a.first, b.second - a.second) }
    }
    private fun polyArea(e: Poly): Double {
        var s = 0.0
        for (i in e.pts.indices) { val a = e.pts[i]; val b = e.pts[(i + 1) % e.pts.size]; s += a.first * b.second - b.first * a.second }
        return abs(s) / 2
    }
    private fun describe(e: Ent): String = when (e) {
        is Ln -> {
            var ang = Math.toDegrees(atan2(e.y2 - e.y1, e.x2 - e.x1)); if (ang < 0) ang += 360
            "خط • الطول = ${f(hypot(e.x2 - e.x1, e.y2 - e.y1))} • الزاوية = ${String.format(Locale.US, "%.1f", ang)}° • طبقة: ${e.layer}"
        }
        is Circ -> "دائرة • نصف القطر = ${f(e.r)} • القطر = ${f(2 * e.r)} • المحيط = ${f(2 * PI * e.r)} • طبقة: ${e.layer}"
        is Arc -> {
            val sw = Math.toRadians((((e.a1 - e.a0) % 360) + 360) % 360)
            "قوس • نصف القطر = ${f(e.r)} • الطول = ${f(e.r * sw)} • طبقة: ${e.layer}"
        }
        is Poly -> "خط متعدد • الطول الكلي = ${f(polyLen(e))}" + (if (e.closed && e.pts.size > 2) " • المساحة = ${f(polyArea(e))}" else "") + " • طبقة: ${e.layer}"
        is Txt -> "نص: ${e.s} • طبقة: ${e.layer}"
    }

    private fun drawEnt(c: Canvas, e: Ent) {
        when (e) {
            is Ln -> c.drawLine(e.x1.toFloat(), e.y1.toFloat(), e.x2.toFloat(), e.y2.toFloat(), stroke)
            is Circ -> c.drawCircle(e.cx.toFloat(), e.cy.toFloat(), e.r.toFloat(), stroke)
            is Arc -> {
                val sweep = (((e.a1 - e.a0) % 360) + 360) % 360
                c.drawArc(RectF((e.cx - e.r).toFloat(), (e.cy - e.r).toFloat(), (e.cx + e.r).toFloat(), (e.cy + e.r).toFloat()),
                    (-e.a1).toFloat(), sweep.toFloat(), false, stroke)
            }
            is Poly -> { val p = Path(); e.pts.forEachIndexed { i, q -> if (i == 0) p.moveTo(q.first.toFloat(), q.second.toFloat()) else p.lineTo(q.first.toFloat(), q.second.toFloat()) }
                if (e.closed) p.close(); c.drawPath(p, stroke) }
            is Txt -> { c.save(); c.translate(e.x.toFloat(), e.y.toFloat()); c.scale(1f, -1f)
                fill.textSize = e.h.toFloat().coerceAtLeast(1e-6f); c.drawText(e.s, 0f, 0f, fill); c.restore() }
        }
    }

    private fun drawShape(c: Canvas, a: Pair<Double, Double>, b: Pair<Double, Double>, s: Float) {
        when (tool) {
            Tool.CIRCLE -> c.drawCircle(a.first.toFloat(), a.second.toFloat(), hypot(b.first - a.first, b.second - a.second).toFloat(), stroke)
            Tool.RECT -> c.drawRect(min(a.first, b.first).toFloat(), min(a.second, b.second).toFloat(),
                max(a.first, b.first).toFloat(), max(a.second, b.second).toFloat(), stroke)
            else -> c.drawLine(a.first.toFloat(), a.second.toFloat(), b.first.toFloat(), b.second.toFloat(), stroke)
        }
        c.drawCircle(a.first.toFloat(), a.second.toFloat(), 5f / s, stroke)
        c.drawCircle(b.first.toFloat(), b.second.toFloat(), 5f / s, stroke)
    }

    private fun drawDims(c: Canvas) {
        var n = 0
        val p = FloatArray(4)
        fun lbl(x1: Double, y1: Double, x2: Double, y2: Double) {
            if (n > 500) return
            p[0] = x1.toFloat(); p[1] = y1.toFloat(); p[2] = x2.toFloat(); p[3] = y2.toFloat()
            m.mapPoints(p)
            if (hypot(p[2] - p[0], p[3] - p[1]) < 70f) return
            n++
            c.drawText(String.format(Locale.US, "%.2f", hypot(x2 - x1, y2 - y1)), (p[0] + p[2]) / 2, (p[1] + p[3]) / 2 - 6f, dimPaint)
        }
        for (e in ents) {
            if (e.layer in hidden) continue
            when (e) {
                is Ln -> lbl(e.x1, e.y1, e.x2, e.y2)
                is Poly -> {
                    e.pts.zipWithNext().forEach { (a, b) -> lbl(a.first, a.second, b.first, b.second) }
                    if (e.closed && e.pts.size > 2) lbl(e.pts.last().first, e.pts.last().second, e.pts.first().first, e.pts.first().second)
                }
                else -> {}
            }
        }
    }

    private fun drawLabel(c: Canvas, a: Pair<Double, Double>, b: Pair<Double, Double>, text: String) {
        if (text.isEmpty()) return
        val p = floatArrayOf(a.first.toFloat(), a.second.toFloat(), b.first.toFloat(), b.second.toFloat())
        m.mapPoints(p)
        val w = labelPaint.measureText(text) + 36f
        val cx = ((p[0] + p[2]) / 2).coerceIn(w / 2, max(w / 2, width - w / 2))
        val cy = ((p[1] + p[3]) / 2 - 80f).coerceIn(labelPaint.textSize + 20f, max(labelPaint.textSize + 20f, height - 20f))
        c.drawRoundRect(RectF(cx - w / 2, cy - labelPaint.textSize - 8f, cx + w / 2, cy + 16f), 16f, 16f, bgPaint)
        c.drawText(text, cx, cy, labelPaint)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(20, 24, 30))
        val s = scale()
        c.save(); c.concat(m)
        for (e in ents) {
            if (e.layer in hidden) continue
            val sel = e === selected
            stroke.strokeWidth = (if (sel) 3.5f else 1.5f) / s
            stroke.color = if (sel) Color.CYAN else layerColor(e.layer); fill.color = stroke.color
            drawEnt(c, e)
        }
        val a = dragStart; val b = dragCur
        stroke.strokeWidth = 2f / s
        if (a != null && b != null) { stroke.color = Color.YELLOW; drawShape(c, a, b, s) }
        meas?.let { stroke.color = Color.GREEN; drawShape(c, it.first, it.second, s) }
        c.restore()
        if (showDims) drawDims(c)
        if (a != null && b != null) drawLabel(c, a, b, liveText)
        meas?.let { drawLabel(c, it.first, it.second, liveText) }
    }

    private fun layerColor(l: String): Int {
        val h = abs(l.hashCode()) % 360
        return if (l == "0") Color.WHITE else Color.HSVToColor(floatArrayOf(h.toFloat(), 0.6f, 1f))
    }

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { m.postScale(d.scaleFactor, d.scaleFactor, d.focusX, d.focusY); invalidate(); return true }
    })
    private val gest = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (tool == Tool.PAN || b.pointerCount > 1) { m.postTranslate(-dx, -dy); invalidate() }
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(toWorld(e.x, e.y)); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { if (tool == Tool.PAN) fit(); return true }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) multi = false
        if (e.pointerCount > 1 || scaleDet.isInProgress) { multi = true; dragStart = null; dragCur = null }
        if (multi || !isDrawTool()) { gest.onTouchEvent(e); invalidate(); return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                meas = null; liveText = ""
                dragStart = snap(toWorld(e.x, e.y)); dragCur = dragStart
                onInfo(hint(tool))
            }
            MotionEvent.ACTION_MOVE -> {
                val a = dragStart
                if (a != null) { dragCur = constrain(a, snap(toWorld(e.x, e.y))); updateLive() }
            }
            MotionEvent.ACTION_UP -> commit()
            MotionEvent.ACTION_CANCEL -> { dragStart = null; dragCur = null }
        }
        invalidate()
        return true
    }

    private fun constrain(a: Pair<Double, Double>, b: Pair<Double, Double>): Pair<Double, Double> {
        if (ortho && (tool == Tool.LINE || tool == Tool.MEASURE))
            return if (abs(b.first - a.first) >= abs(b.second - a.second)) b.first to a.second else a.first to b.second
        return b
    }

    private fun updateLive() {
        val a = dragStart ?: return; val b = dragCur ?: return
        val dx = b.first - a.first; val dy = b.second - a.second; val len = hypot(dx, dy)
        var ang = Math.toDegrees(atan2(dy, dx)); if (ang < 0) ang += 360
        val angS = String.format(Locale.US, "%.1f", ang)
        when (tool) {
            Tool.LINE, Tool.MEASURE -> {
                liveText = "${f(len)}   ∠$angS°"
                onInfo("الطول = ${f(len)}  |  ΔX = ${f(dx)}  ΔY = ${f(dy)}  |  الزاوية = $angS°")
            }
            Tool.CIRCLE -> {
                liveText = "نق ${f(len)}"
                onInfo("نصف القطر = ${f(len)}  |  القطر = ${f(2 * len)}  |  المحيط = ${f(2 * PI * len)}")
            }
            Tool.RECT -> {
                liveText = "${f(abs(dx))} × ${f(abs(dy))}"
                onInfo("العرض = ${f(abs(dx))}  |  الارتفاع = ${f(abs(dy))}  |  المساحة = ${f(abs(dx * dy))}")
            }
            else -> {}
        }
    }

    private fun commit() {
        val a = dragStart ?: return; val b = dragCur ?: a
        val p = floatArrayOf(a.first.toFloat(), a.second.toFloat(), b.first.toFloat(), b.second.toFloat())
        m.mapPoints(p)
        if (hypot(p[2] - p[0], p[3] - p[1]) < 8f) { dragStart = null; dragCur = null; onInfo(hint(tool)); return }
        val dx = b.first - a.first; val dy = b.second - a.second; val len = hypot(dx, dy)
        when (tool) {
            Tool.LINE -> { add(Ln(a.first, a.second, b.first, b.second, currentLayer)); onInfo("تم رسم خط • الطول = ${f(len)}") }
            Tool.CIRCLE -> { add(Circ(a.first, a.second, len, currentLayer)); onInfo("تم رسم دائرة • نصف القطر = ${f(len)}") }
            Tool.RECT -> { add(Poly(listOf(a, a.first to b.second, b, b.first to a.second), true, currentLayer)); onInfo("تم رسم مستطيل ${f(abs(dx))} × ${f(abs(dy))}") }
            Tool.MEASURE -> meas = a to b
            else -> {}
        }
        dragStart = null; dragCur = null
    }

    private fun tap(w: Pair<Double, Double>) {
        val tol = 24.0 / scale()
        val near = ents.filter { it.layer !in hidden }.minByOrNull { dist(it, w.first, w.second) }
            ?.takeIf { dist(it, w.first, w.second) < tol }
        when (tool) {
            Tool.PAN -> { selected = near; onInfo(near?.let { describe(it) } ?: "X = ${f(w.first)}   Y = ${f(w.second)}") }
            Tool.ERASE -> near?.let { push(); ents.remove(it); onInfo("تم المسح") }
            else -> {}
        }
        invalidate()
    }
}
