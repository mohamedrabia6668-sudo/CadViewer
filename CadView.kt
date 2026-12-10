package com.example.cadviewer

import android.content.Context
import android.graphics.*
import android.view.*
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
    var tool = Tool.PAN
        set(v) { field = v; p1 = null; onInfo("الأداة: $v"); invalidate() }
    var onInfo: (String) -> Unit = {}
    var currentLayer = "0"

    private val m = Matrix()
    private val inv = Matrix()
    private var p1: Pair<Double, Double>? = null
    private val undo = ArrayDeque<List<Ent>>()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }

    private fun scale(): Float { val v = FloatArray(9); m.getValues(v); return abs(v[Matrix.MSCALE_X]).coerceAtLeast(1e-9f) }
    private fun toWorld(x: Float, y: Float): Pair<Double, Double> {
        m.invert(inv); val p = floatArrayOf(x, y); inv.mapPoints(p); return p[0].toDouble() to p[1].toDouble()
    }

    fun load(list: List<Ent>) { ents = list.toMutableList(); undo.clear(); hidden.clear(); post { fit() } }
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
        is Ln -> listOf(e.x1 to e.y1, e.x2 to e.y2)
        is Circ -> listOf(e.cx to e.cy)
        is Arc -> listOf(e.cx to e.cy,
            e.cx + e.r * cos(Math.toRadians(e.a0)) to e.cy + e.r * sin(Math.toRadians(e.a0)),
            e.cx + e.r * cos(Math.toRadians(e.a1)) to e.cy + e.r * sin(Math.toRadians(e.a1)))
        is Poly -> e.pts
        is Txt -> listOf(e.x to e.y)
    }

    private fun snap(p: Pair<Double, Double>): Pair<Double, Double> {
        val tol = 24.0 / scale()
        return ents.filter { it.layer !in hidden }.flatMap { snapPoints(it) }
            .minByOrNull { hypot(it.first - p.first, it.second - p.second) }
            ?.takeIf { hypot(it.first - p.first, it.second - p.second) < tol } ?: p
    }

    private fun push() { undo.addLast(ents.toList()); if (undo.size > 100) undo.removeFirst() }
    fun undo() { if (undo.isNotEmpty()) { ents = undo.removeLast().toMutableList(); invalidate() } }
    private fun add(e: Ent) { push(); ents.add(e); invalidate() }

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

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(20, 24, 30))
        val s = scale()
        c.save(); c.concat(m)
        stroke.strokeWidth = 1.5f / s
        for (e in ents) {
            if (e.layer in hidden) continue
            stroke.color = layerColor(e.layer); fill.color = stroke.color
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
        p1?.let { stroke.color = Color.YELLOW; c.drawCircle(it.first.toFloat(), it.second.toFloat(), 6f / s, stroke) }
        c.restore()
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
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(snap(toWorld(e.x, e.y))); return true }
    })
    override fun onTouchEvent(e: MotionEvent): Boolean { scaleDet.onTouchEvent(e); gest.onTouchEvent(e); return true }

    private fun tap(p: Pair<Double, Double>) {
        onInfo("X=%.3f  Y=%.3f".format(p.first, p.second))
        val a = p1
        when (tool) {
            Tool.PAN -> {}
            Tool.LINE -> if (a == null) p1 = p else { add(Ln(a.first, a.second, p.first, p.second, currentLayer)); p1 = null }
            Tool.CIRCLE -> if (a == null) p1 = p else { add(Circ(a.first, a.second, hypot(p.first - a.first, p.second - a.second), currentLayer)); p1 = null }
            Tool.RECT -> if (a == null) p1 = p else {
                add(Poly(listOf(a, a.first to p.second, p, p.first to a.second), true, currentLayer)); p1 = null }
            Tool.MEASURE -> if (a == null) p1 = p else {
                val d = hypot(p.first - a.first, p.second - a.second)
                onInfo("المسافة = %.3f  (ΔX=%.3f ΔY=%.3f)".format(d, p.first - a.first, p.second - a.second)); p1 = null }
            Tool.ERASE -> {
                val t = 24.0 / scale()
                ents.filter { it.layer !in hidden }.minByOrNull { dist(it, p.first, p.second) }
                    ?.takeIf { dist(it, p.first, p.second) < t }?.let { push(); ents.remove(it) }
            }
        }
        invalidate()
    }
}
