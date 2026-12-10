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

enum class Tool { PAN, LINE, CIRCLE, RECT, MEASURE, ERASE, WALL, COLUMN, DOOR, WINDOW }

// ---------------- 3D model ----------------
data class Wall(val id: Int, val x1: Double, val y1: Double, val x2: Double, val y2: Double, val t: Double, val h: Double) {
    val len get() = hypot(x2 - x1, y2 - y1)
}
data class Column(val id: Int, val x: Double, val y: Double, val size: Double, val h: Double)
data class Opening(val id: Int, val wallId: Int, val pos: Double, val w: Double, val h: Double, val sill: Double, val door: Boolean)
data class Roof(val pts: List<Pair<Double, Double>>, val z: Double, val th: Double)

class Model3D {
    val walls = mutableListOf<Wall>()
    val cols = mutableListOf<Column>()
    val ops = mutableListOf<Opening>()
    var roof: Roof? = null
    var nextId = 1
    var wallT = 20.0; var wallH = 300.0
    var colSize = 30.0; var colH = 300.0
    var doorW = 90.0; var doorH = 210.0
    var winW = 120.0; var winH = 120.0; var winSill = 90.0
    var roofTh = 15.0; var roofOver = 20.0

    fun isEmpty() = walls.isEmpty() && cols.isEmpty()
    fun clearAll() { walls.clear(); cols.clear(); ops.clear(); roof = null }
    fun copyData(): Model3D {
        val m = Model3D(); m.walls.addAll(walls); m.cols.addAll(cols); m.ops.addAll(ops); m.roof = roof; m.nextId = nextId; return m
    }
    fun restore(s: Model3D) {
        walls.clear(); walls.addAll(s.walls); cols.clear(); cols.addAll(s.cols); ops.clear(); ops.addAll(s.ops); roof = s.roof
        nextId = max(nextId, s.nextId)
    }
    fun removeWall(id: Int) { walls.removeAll { it.id == id }; ops.removeAll { it.wallId == id } }
}

fun wallCorners(w: Wall): List<Pair<Double, Double>> {
    val l = w.len; if (l < 1e-9) return emptyList()
    val nx = -(w.y2 - w.y1) / l * w.t / 2; val ny = (w.x2 - w.x1) / l * w.t / 2
    return listOf(w.x1 + nx to w.y1 + ny, w.x2 + nx to w.y2 + ny, w.x2 - nx to w.y2 - ny, w.x1 - nx to w.y1 - ny)
}
fun openingCorners(w: Wall, o: Opening): List<Pair<Double, Double>> {
    val l = w.len; if (l < 1e-9) return emptyList()
    val ux = (w.x2 - w.x1) / l; val uy = (w.y2 - w.y1) / l
    val nx = -uy * w.t / 2; val ny = ux * w.t / 2
    val cx = w.x1 + ux * o.pos; val cy = w.y1 + uy * o.pos
    val hx = ux * o.w / 2; val hy = uy * o.w / 2
    return listOf(cx - hx + nx to cy - hy + ny, cx + hx + nx to cy + hy + ny, cx + hx - nx to cy + hy - ny, cx - hx - nx to cy - hy - ny)
}

class OpenReq(val wallId: Int, val wallLen: Double, val wallH: Double, val pos: Double,
              val door: Boolean, val w: Double, val h: Double, val sill: Double)

// ---------------- 2D view ----------------
class CadView(ctx: Context) : View(ctx) {
    var ents = mutableListOf<Ent>()
    val model = Model3D()
    val hidden = mutableSetOf<String>()
    var onInfo: (String) -> Unit = {}
    var currentLayer = "0"
    var ortho = false
    var showDims = false
        set(v) { field = v; invalidate() }

    var anchor: Pair<Double, Double>? = null
    var onAskWall: ((Pair<Double, Double>) -> Unit)? = null
    var onAskOpening: ((OpenReq) -> Unit)? = null

    private var dragStart: Pair<Double, Double>? = null
    private var dragCur: Pair<Double, Double>? = null
    private var meas: Pair<Pair<Double, Double>, Pair<Double, Double>>? = null
    private var liveText = ""
    private var selected: Ent? = null
    private var multi = false

    var tool = Tool.PAN
        set(v) { field = v; dragStart = null; dragCur = null; meas = null; selected = null; anchor = null; onInfo(hint(v)); invalidate() }

    private class Snap(val ents: List<Ent>, val model: Model3D)

    private val m = Matrix()
    private val inv = Matrix()
    private val undo = ArrayDeque<Snap>()
    private val sp = ctx.resources.displayMetrics.scaledDensity
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    private val mFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val mLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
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
        Tool.WALL -> "اسحب لرسم حائط • أو اضغط على نقطة واكتب الطول والاتجاه • أو اضغط على خط موجود لتحويله"
        Tool.COLUMN -> "اضغط لوضع عمود"
        Tool.DOOR -> "اضغط على حائط لوضع باب"
        Tool.WINDOW -> "اضغط على حائط لوضع شباك"
    }
    private fun isDrawTool() = tool == Tool.LINE || tool == Tool.CIRCLE || tool == Tool.RECT || tool == Tool.MEASURE || tool == Tool.WALL
    private fun f(d: Double) = String.format(Locale.US, "%.3f", d)

    private fun scale(): Float { val v = FloatArray(9); m.getValues(v); return abs(v[Matrix.MSCALE_X]).coerceAtLeast(1e-9f) }
    private fun toWorld(x: Float, y: Float): Pair<Double, Double> {
        m.invert(inv); val p = floatArrayOf(x, y); inv.mapPoints(p); return p[0].toDouble() to p[1].toDouble()
    }

    fun load(list: List<Ent>) { ents = list.toMutableList(); model.clearAll(); undo.clear(); hidden.clear(); selected = null; meas = null; post { fit() } }
    fun layers() = ents.map { it.layer }.distinct().sorted()

    private fun modelExtent(): List<Pair<Double, Double>> =
        model.walls.flatMap { wallCorners(it) } +
            model.cols.flatMap { listOf(it.x - it.size / 2 to it.y - it.size / 2, it.x + it.size / 2 to it.y + it.size / 2) } +
            (model.roof?.pts ?: emptyList())

    fun fit() {
        val pts = ents.filter { it.layer !in hidden }.flatMap { snapPoints(it) + extent(it) } + modelExtent()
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
    private fun modelPoints(): List<Pair<Double, Double>> =
        model.walls.flatMap { listOf(it.x1 to it.y1, it.x2 to it.y2) } + model.cols.map { it.x to it.y }

    private fun snap(p: Pair<Double, Double>): Pair<Double, Double> {
        val tol = 20.0 / scale()
        return (ents.filter { it.layer !in hidden }.flatMap { snapPoints(it) } + modelPoints())
            .minByOrNull { hypot(it.first - p.first, it.second - p.second) }
            ?.takeIf { hypot(it.first - p.first, it.second - p.second) < tol } ?: p
    }

    private fun push() { undo.addLast(Snap(ents.toList(), model.copyData())); if (undo.size > 100) undo.removeFirst() }
    fun undo() {
        if (undo.isNotEmpty()) { val s = undo.removeLast(); ents = s.ents.toMutableList(); model.restore(s.model); selected = null; invalidate() }
    }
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

    private fun modelInfoAt(w: Pair<Double, Double>, tol: Double): String? {
        for (o in model.ops) {
            val wl = model.walls.firstOrNull { it.id == o.wallId } ?: continue
            val l = wl.len; if (l < 1e-9) continue
            val cx = wl.x1 + (wl.x2 - wl.x1) / l * o.pos; val cy = wl.y1 + (wl.y2 - wl.y1) / l * o.pos
            if (hypot(w.first - cx, w.second - cy) <= o.w / 2 + tol)
                return (if (o.door) "باب" else "شباك") + " • العرض = ${f(o.w)} • الارتفاع = ${f(o.h)} • ارتفاع الحافة = ${f(o.sill)}"
        }
        for (c in model.cols) if (abs(w.first - c.x) <= c.size / 2 + tol && abs(w.second - c.y) <= c.size / 2 + tol)
            return "عمود • المقاس = ${f(c.size)} • الارتفاع = ${f(c.h)}"
        for (wl in model.walls) if (segDist(w.first, w.second, wl.x1, wl.y1, wl.x2, wl.y2) <= wl.t / 2 + tol)
            return "حائط • الطول = ${f(wl.len)} • السمك = ${f(wl.t)} • الارتفاع = ${f(wl.h)}"
        return null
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

    private fun polyPath(pts: List<Pair<Double, Double>>): Path {
        val p = Path()
        pts.forEachIndexed { i, q -> if (i == 0) p.moveTo(q.first.toFloat(), q.second.toFloat()) else p.lineTo(q.first.toFloat(), q.second.toFloat()) }
        p.close(); return p
    }

    private fun drawModel2D(c: Canvas, s: Float) {
        val lw = 1.3f / s
        mLine.strokeWidth = lw
        for (w in model.walls) {
            val pc = wallCorners(w); if (pc.size < 4) continue
            val p = polyPath(pc)
            mFill.color = Color.argb(110, 255, 170, 60); c.drawPath(p, mFill)
            mLine.color = Color.rgb(255, 170, 60); c.drawPath(p, mLine)
        }
        for (cl in model.cols) {
            val h = cl.size / 2
            val p = polyPath(listOf(cl.x - h to cl.y - h, cl.x + h to cl.y - h, cl.x + h to cl.y + h, cl.x - h to cl.y + h))
            mFill.color = Color.argb(170, 230, 90, 90); c.drawPath(p, mFill)
            mLine.color = Color.rgb(255, 120, 120); c.drawPath(p, mLine)
        }
        for (o in model.ops) {
            val wl = model.walls.firstOrNull { it.id == o.wallId } ?: continue
            val pc = openingCorners(wl, o); if (pc.size < 4) continue
            val p = polyPath(pc)
            mFill.color = if (o.door) Color.argb(230, 150, 100, 60) else Color.argb(230, 90, 190, 255); c.drawPath(p, mFill)
            mLine.color = Color.WHITE; c.drawPath(p, mLine)
            val l = wl.len
            val ux = (wl.x2 - wl.x1) / l; val uy = (wl.y2 - wl.y1) / l
            val cx = wl.x1 + ux * o.pos; val cy = wl.y1 + uy * o.pos
            if (o.door) {
                val hx = cx - ux * o.w / 2; val hy = cy - uy * o.w / 2
                val nx = -uy; val ny = ux
                val arc = Path()
                for (k in 0..12) {
                    val th = PI / 2 * k / 12
                    val px = hx + o.w * (cos(th) * ux + sin(th) * nx); val py = hy + o.w * (cos(th) * uy + sin(th) * ny)
                    if (k == 0) arc.moveTo(px.toFloat(), py.toFloat()) else arc.lineTo(px.toFloat(), py.toFloat())
                }
                mLine.color = Color.rgb(255, 214, 102); c.drawPath(arc, mLine)
                c.drawLine(hx.toFloat(), hy.toFloat(), (hx + nx * o.w).toFloat(), (hy + ny * o.w).toFloat(), mLine)
            } else {
                mLine.color = Color.WHITE
                c.drawLine((cx - ux * o.w / 2).toFloat(), (cy - uy * o.w / 2).toFloat(), (cx + ux * o.w / 2).toFloat(), (cy + uy * o.w / 2).toFloat(), mLine)
            }
        }
        model.roof?.let { r ->
            mLine.color = Color.rgb(220, 120, 255)
            mLine.pathEffect = DashPathEffect(floatArrayOf(10f / s, 6f / s), 0f)
            c.drawPath(polyPath(r.pts), mLine)
            mLine.pathEffect = null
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
        for (w in model.walls) lbl(w.x1, w.y1, w.x2, w.y2)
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
        drawModel2D(c, s)
        anchor?.let { stroke.color = Color.YELLOW; stroke.strokeWidth = 2f / s; c.drawCircle(it.first.toFloat(), it.second.toFloat(), 8f / s, stroke) }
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
        if (ortho && (tool == Tool.LINE || tool == Tool.MEASURE || tool == Tool.WALL))
            return if (abs(b.first - a.first) >= abs(b.second - a.second)) b.first to a.second else a.first to b.second
        return b
    }

    private fun updateLive() {
        val a = dragStart ?: return; val b = dragCur ?: return
        val dx = b.first - a.first; val dy = b.second - a.second; val len = hypot(dx, dy)
        var ang = Math.toDegrees(atan2(dy, dx)); if (ang < 0) ang += 360
        val angS = String.format(Locale.US, "%.1f", ang)
        when (tool) {
            Tool.LINE, Tool.MEASURE, Tool.WALL -> {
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

    private fun mkWall(x1: Double, y1: Double, x2: Double, y2: Double): Wall? {
        if (hypot(x2 - x1, y2 - y1) < 1e-9) return null
        return Wall(model.nextId++, x1, y1, x2, y2, model.wallT, model.wallH)
    }

    private fun convertNearest(a: Pair<Double, Double>): Boolean {
        val tol = 24.0 / scale()
        val e = ents.filter { it.layer !in hidden && (it is Ln || it is Poly) }
            .minByOrNull { dist(it, a.first, a.second) }?.takeIf { dist(it, a.first, a.second) < tol }
        if (e == null) return false
        push()
        var n = 0
        when (e) {
            is Ln -> mkWall(e.x1, e.y1, e.x2, e.y2)?.let { model.walls.add(it); n++ }
            is Poly -> {
                e.pts.zipWithNext().forEach { (p, q) -> mkWall(p.first, p.second, q.first, q.second)?.let { model.walls.add(it); n++ } }
                if (e.closed && e.pts.size > 2)
                    mkWall(e.pts.last().first, e.pts.last().second, e.pts.first().first, e.pts.first().second)?.let { model.walls.add(it); n++ }
            }
            else -> {}
        }
        ents.remove(e)
        onInfo("تم التحويل لـ $n حائط")
        return true
    }

    private fun commit() {
        val a = dragStart ?: return; val b = dragCur ?: a
        val p = floatArrayOf(a.first.toFloat(), a.second.toFloat(), b.first.toFloat(), b.second.toFloat())
        m.mapPoints(p)
        if (hypot(p[2] - p[0], p[3] - p[1]) < 8f) {
            dragStart = null; dragCur = null
            if (tool == Tool.WALL) {
                if (!convertNearest(a)) { anchor = a; val cb = onAskWall; if (cb != null) cb(a) else onInfo("نقطة البداية اتحددت") }
            } else onInfo(hint(tool))
            return
        }
        val dx = b.first - a.first; val dy = b.second - a.second; val len = hypot(dx, dy)
        when (tool) {
            Tool.LINE -> { add(Ln(a.first, a.second, b.first, b.second, currentLayer)); onInfo("تم رسم خط • الطول = ${f(len)}") }
            Tool.CIRCLE -> { add(Circ(a.first, a.second, len, currentLayer)); onInfo("تم رسم دائرة • نصف القطر = ${f(len)}") }
            Tool.RECT -> { add(Poly(listOf(a, a.first to b.second, b, b.first to a.second), true, currentLayer)); onInfo("تم رسم مستطيل ${f(abs(dx))} × ${f(abs(dy))}") }
            Tool.MEASURE -> meas = a to b
            Tool.WALL -> { push(); mkWall(a.first, a.second, b.first, b.second)?.let { model.walls.add(it) }; onInfo("تم رسم حائط • الطول = ${f(len)}") }
            else -> {}
        }
        dragStart = null; dragCur = null
    }

    private fun placeOpening(w: Pair<Double, Double>, door: Boolean) {
        val best = model.walls.minByOrNull { segDist(w.first, w.second, it.x1, it.y1, it.x2, it.y2) }
        val tol = max(24.0 / scale(), (best?.t ?: 0.0))
        if (best == null || segDist(w.first, w.second, best.x1, best.y1, best.x2, best.y2) > tol || best.len < 1e-9) {
            onInfo("اضغط على حائط لوضع ${if (door) "الباب" else "الشباك"}"); return
        }
        val len = best.len
        val ux = (best.x2 - best.x1) / len; val uy = (best.y2 - best.y1) / len
        val along = (w.first - best.x1) * ux + (w.second - best.y1) * uy
        val req = OpenReq(best.id, len, best.h, along, door,
            if (door) model.doorW else model.winW, if (door) model.doorH else model.winH, if (door) 0.0 else model.winSill)
        val cb = onAskOpening
        if (cb != null) cb(req) else onInfo(addOpening(best.id, along, req.w, req.h, req.sill, door))
    }

    fun addOpening(wallId: Int, pos: Double, w: Double, h: Double, sill: Double, door: Boolean): String {
        val wl = model.walls.firstOrNull { it.id == wallId } ?: return "الحائط مش موجود"
        val len = wl.len
        val ow = min(w, len * 0.98)
        if (ow <= 0 || h <= 0) return "العرض والارتفاع لازم يبقوا أكبر من صفر"
        val sl = max(0.0, sill)
        val oh = min(h, wl.h - sl)
        if (oh <= 0) return "ارتفاع الحافة أكبر من ارتفاع الحائط"
        val p = pos.coerceIn(ow / 2, len - ow / 2)
        push()
        model.ops.add(Opening(model.nextId++, wallId, p, ow, oh, if (door) 0.0 else sl, door))
        if (door) { model.doorW = w; model.doorH = h } else { model.winW = w; model.winH = h; model.winSill = sl }
        invalidate()
        return "تم وضع ${if (door) "باب" else "شباك"} • العرض = ${f(ow)} • الارتفاع = ${f(oh)}" + (if (door) "" else " • الحافة = ${f(sl)}")
    }

    fun addWallPolar(len: Double, angleDeg: Double): String {
        val a = anchor ?: return "حدد نقطة البداية الأول"
        if (len <= 0) return "الطول لازم يكون أكبر من صفر"
        val rad = Math.toRadians(angleDeg)
        val bx = a.first + len * cos(rad); val by = a.second + len * sin(rad)
        push()
        mkWall(a.first, a.second, bx, by)?.let { model.walls.add(it) }
        anchor = bx to by
        invalidate()
        return "تم رسم حائط طوله ${f(len)} بزاوية ${String.format(Locale.US, "%.1f", angleDeg)}°"
    }

    fun clearAnchor() { anchor = null; invalidate() }

    fun makeRoof(): String {
        val maxH = (model.walls.map { it.h } + model.cols.map { it.h }).maxOrNull() ?: return "ارسم حوائط أو أعمدة الأول"
        val sel = selected
        val usePoly = sel is Poly && sel.closed && sel.pts.size > 2
        val pts: List<Pair<Double, Double>> = if (usePoly) (sel as Poly).pts else {
            val ext = modelExtent().filter { true }
            val o = model.roofOver
            val minX = ext.minOf { it.first } - o; val maxX = ext.maxOf { it.first } + o
            val minY = ext.minOf { it.second } - o; val maxY = ext.maxOf { it.second } + o
            listOf(minX to minY, maxX to minY, maxX to maxY, minX to maxY)
        }
        push()
        model.roof = Roof(pts, maxH, model.roofTh)
        invalidate()
        return if (usePoly) "تم عمل السقف من الشكل المحدد" else "تم عمل سقف فوق المبنى (لو عايز شكل تاني: ارسم مستطيل أو شكل مقفول، حدده بأداة تحريك، وبعدين دوس سقف)"
    }

    fun removeRoof() { if (model.roof != null) { push(); model.roof = null; invalidate() } }

    fun applyAllSettings() {
        push()
        model.walls.replaceAll { it.copy(t = model.wallT, h = model.wallH) }
        model.cols.replaceAll { it.copy(size = model.colSize, h = model.colH) }
        model.roof = model.roof?.copy(th = model.roofTh)
        invalidate()
    }

    private fun tap(w: Pair<Double, Double>) {
        val tol = 24.0 / scale()
        val near = ents.filter { it.layer !in hidden }.minByOrNull { dist(it, w.first, w.second) }
            ?.takeIf { dist(it, w.first, w.second) < tol }
        when (tool) {
            Tool.PAN -> {
                selected = near
                onInfo(if (near != null) describe(near) else (modelInfoAt(w, tol) ?: "X = ${f(w.first)}   Y = ${f(w.second)}"))
            }
            Tool.ERASE -> {
                val cands = ArrayList<Pair<Double, () -> Unit>>()
                fun cand(d: Double, act: () -> Unit) { cands.add(d to act) }
                for (o in model.ops) {
                    val wl = model.walls.firstOrNull { it.id == o.wallId } ?: continue
                    val l = wl.len; if (l < 1e-9) continue
                    val cx = wl.x1 + (wl.x2 - wl.x1) / l * o.pos; val cy = wl.y1 + (wl.y2 - wl.y1) / l * o.pos
                    cand(max(0.0, hypot(w.first - cx, w.second - cy) - o.w / 2)) { model.ops.remove(o) }
                }
                for (cl in model.cols) cand(max(0.0, max(abs(w.first - cl.x), abs(w.second - cl.y)) - cl.size / 2)) { model.cols.remove(cl) }
                for (wl in model.walls) cand(max(0.0, segDist(w.first, w.second, wl.x1, wl.y1, wl.x2, wl.y2) - wl.t / 2)) { model.removeWall(wl.id) }
                for (e in ents) if (e.layer !in hidden) cand(dist(e, w.first, w.second)) { ents.remove(e) }
                model.roof?.let { r ->
                    val pp = r.pts + r.pts.first()
                    cand(pp.zipWithNext().minOf { (a, b) -> segDist(w.first, w.second, a.first, a.second, b.first, b.second) }) { model.roof = null }
                }
                val best = cands.minByOrNull { it.first }
                if (best != null && best.first < tol) { push(); best.second(); onInfo("تم المسح") }
            }
            Tool.COLUMN -> {
                val p = snap(w)
                push(); model.cols.add(Column(model.nextId++, p.first, p.second, model.colSize, model.colH))
                onInfo("تم وضع عمود • المقاس = ${f(model.colSize)} • الارتفاع = ${f(model.colH)}")
            }
            Tool.DOOR -> placeOpening(w, true)
            Tool.WINDOW -> placeOpening(w, false)
            else -> {}
        }
        invalidate()
    }
}

// ---------------- 3D view ----------------
class Face(val v: List<DoubleArray>, val color: Int, val alpha: Int = 255, val roof: Boolean = false, val ground: Boolean = false)

class Cad3DView(ctx: Context) : View(ctx) {
    private var model = Model3D()
    private var faces: List<Face> = emptyList()
    var showRoof = true
        set(v) { field = v; invalidate() }
    private var yaw = -0.8
    private var pitch = 0.6
    private var dist = 1000.0
    private var tx = 0.0; private var ty = 0.0; private var tz = 0.0
    private var radius = 500.0

    private val sp = ctx.resources.displayMetrics.scaledDensity
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val lineP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f; color = Color.argb(110, 0, 0, 0) }
    private val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13 * sp; textAlign = Paint.Align.CENTER; setShadowLayer(4f, 0f, 0f, Color.BLACK) }

    private val wallColor = Color.rgb(228, 218, 198)
    private val colColor = Color.rgb(200, 200, 208)
    private val doorColor = Color.rgb(150, 100, 60)
    private val glassColor = Color.rgb(120, 190, 235)
    private val roofColor = Color.rgb(176, 84, 72)
    private val groundColor = Color.rgb(86, 100, 84)
    private val ll = sqrt(0.4 * 0.4 + 0.5 * 0.5 + 0.8 * 0.8)
    private val lx = 0.4 / ll; private val ly = -0.5 / ll; private val lz = 0.8 / ll

    fun setModel(m: Model3D) { model = m; rebuild(); resetCamera(); invalidate() }
    fun topView() { pitch = 1.5; invalidate() }
    fun reset() { resetCamera(); invalidate() }

    private fun resetCamera() {
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>(); var maxH = 100.0
        for (w in model.walls) { xs.add(w.x1); xs.add(w.x2); ys.add(w.y1); ys.add(w.y2); maxH = max(maxH, w.h) }
        for (c in model.cols) { xs.add(c.x); ys.add(c.y); maxH = max(maxH, c.h) }
        model.roof?.let { r -> r.pts.forEach { xs.add(it.first); ys.add(it.second) } }
        if (xs.isEmpty()) { tx = 0.0; ty = 0.0; radius = 500.0 } else {
            val w = xs.max() - xs.min(); val h = ys.max() - ys.min()
            tx = (xs.max() + xs.min()) / 2; ty = (ys.max() + ys.min()) / 2
            radius = max(max(hypot(w, h) / 2, maxH / 2), 1.0)
        }
        tz = maxH * 0.4
        yaw = -0.8; pitch = 0.6; dist = radius * 2.6
    }

    private fun box(out: MutableList<Face>, px: Double, py: Double, ux: Double, uy: Double, nx: Double, ny: Double,
                    s0: Double, s1: Double, b0: Double, b1: Double, z0: Double, z1: Double, color: Int) {
        fun p(a: Int, b: Int, z: Int): DoubleArray {
            val s = if (a == 0) s0 else s1; val bb = if (b == 0) b0 else b1; val zz = if (z == 0) z0 else z1
            return doubleArrayOf(px + ux * s + nx * bb, py + uy * s + ny * bb, zz)
        }
        out.add(Face(listOf(p(0, 0, 1), p(1, 0, 1), p(1, 1, 1), p(0, 1, 1)), color))
        out.add(Face(listOf(p(0, 0, 0), p(1, 0, 0), p(1, 0, 1), p(0, 0, 1)), color))
        out.add(Face(listOf(p(0, 1, 0), p(1, 1, 0), p(1, 1, 1), p(0, 1, 1)), color))
        out.add(Face(listOf(p(0, 0, 0), p(0, 1, 0), p(0, 1, 1), p(0, 0, 1)), color))
        out.add(Face(listOf(p(1, 0, 0), p(1, 1, 0), p(1, 1, 1), p(1, 0, 1)), color))
        if (z0 > 0.0) out.add(Face(listOf(p(0, 0, 0), p(1, 0, 0), p(1, 1, 0), p(0, 1, 0)), color))
    }

    private fun buildFaces(): List<Face> {
        val out = ArrayList<Face>()
        for (w in model.walls) {
            val len = w.len; if (len < 1e-6) continue
            val ux = (w.x2 - w.x1) / len; val uy = (w.y2 - w.y1) / len
            val nx = -uy; val ny = ux
            fun piece(s0: Double, s1: Double, z0: Double, z1: Double, color: Int = wallColor, b0: Double = -w.t / 2, b1: Double = w.t / 2) {
                if (s1 - s0 > 1e-6 && z1 - z0 > 1e-6) box(out, w.x1, w.y1, ux, uy, nx, ny, s0, s1, b0, b1, z0, z1, color)
            }
            var cur = 0.0
            for (o in model.ops.filter { it.wallId == w.id }.sortedBy { it.pos }) {
                val s0 = max(cur, o.pos - o.w / 2); val s1 = min(len, o.pos + o.w / 2)
                if (s1 <= s0) continue
                piece(cur, s0, 0.0, w.h)
                val top = min(w.h, o.sill + o.h)
                piece(s0, s1, 0.0, min(o.sill, w.h))
                piece(s0, s1, top, w.h)
                if (o.door) {
                    val lt = min(4.0, w.t * 0.25) / 2
                    piece(s0, s1, 0.0, top, doorColor, -lt, lt)
                } else {
                    fun g(s: Double, z: Double) = doubleArrayOf(w.x1 + ux * s, w.y1 + uy * s, z)
                    out.add(Face(listOf(g(s0, o.sill), g(s1, o.sill), g(s1, top), g(s0, top)), glassColor, 120))
                }
                cur = s1
            }
            piece(cur, len, 0.0, w.h)
        }
        for (c in model.cols) box(out, c.x - c.size / 2, c.y - c.size / 2, 1.0, 0.0, 0.0, 1.0, 0.0, c.size, 0.0, c.size, 0.0, c.h, colColor)
        model.roof?.let { r ->
            if (r.pts.size > 2) {
                val z0 = r.z; val z1 = r.z + r.th
                out.add(Face(r.pts.map { doubleArrayOf(it.first, it.second, z1) }, roofColor, 255, roof = true))
                out.add(Face(r.pts.map { doubleArrayOf(it.first, it.second, z0) }, roofColor, 255, roof = true))
                for (i in r.pts.indices) {
                    val a = r.pts[i]; val b = r.pts[(i + 1) % r.pts.size]
                    out.add(Face(listOf(doubleArrayOf(a.first, a.second, z0), doubleArrayOf(b.first, b.second, z0),
                        doubleArrayOf(b.first, b.second, z1), doubleArrayOf(a.first, a.second, z1)), roofColor, 255, roof = true))
                }
            }
        }
        return out
    }

    private fun rebuild() { faces = buildFaces() }

    fun toObj(): String {
        val sb = StringBuilder("# CadViewer export\n")
        var idx = 1
        for (f in faces) {
            if (f.ground) continue
            for (v in f.v) sb.append("v ").append(v[0]).append(' ').append(v[1]).append(' ').append(v[2]).append('\n')
            sb.append("f")
            for (k in f.v.indices) sb.append(' ').append(idx + k)
            sb.append('\n')
            idx += f.v.size
        }
        return sb.toString()
    }

    private class Drawn(val path: Path, val depth: Double, val color: Int, val alpha: Int, val line: Boolean)

    private fun clip(p: List<DoubleArray>, near: Double): List<DoubleArray> {
        val out = ArrayList<DoubleArray>()
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % p.size]
            val ain = a[2] >= near; val bin = b[2] >= near
            if (ain) out.add(a)
            if (ain != bin) {
                val t = (near - a[2]) / (b[2] - a[2])
                out.add(doubleArrayOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, near))
            }
        }
        return out
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(135, 175, 215))
        if (faces.isEmpty()) {
            c.drawText("مفيش عناصر 3D. ارسم حوائط أو أعمدة في الـ 2D الأول", width / 2f, height / 2f, textP)
            return
        }
        val cp = cos(pitch)
        val camx = tx + dist * cp * cos(yaw); val camy = ty + dist * cp * sin(yaw); val camz = tz + dist * sin(pitch)
        var fx = tx - camx; var fy = ty - camy; var fz = tz - camz
        val fl = sqrt(fx * fx + fy * fy + fz * fz); fx /= fl; fy /= fl; fz /= fl
        var rx = fy; var ry = -fx
        val rl = hypot(rx, ry); rx /= rl; ry /= rl
        val ux = ry * fz; val uy = -rx * fz; val uz = rx * fy - ry * fx
        val focal = width * 0.95
        val near = max(1.0, dist * 0.02)

        fun proc(f: Face): Drawn? {
            val cam = ArrayList<DoubleArray>(f.v.size); var dsum = 0.0
            for (v in f.v) {
                val dx = v[0] - camx; val dy = v[1] - camy; val dz = v[2] - camz
                val zc = dx * fx + dy * fy + dz * fz
                cam.add(doubleArrayOf(dx * rx + dy * ry, dx * ux + dy * uy + dz * uz, zc)); dsum += zc
            }
            val cl = clip(cam, near); if (cl.size < 3) return null
            val path = Path()
            cl.forEachIndexed { i, q ->
                val sx = (width / 2.0 + focal * q[0] / q[2]).toFloat(); val sy = (height / 2.0 - focal * q[1] / q[2]).toFloat()
                if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
            }
            path.close()
            val a = f.v[0]; val b = f.v[1]; val c2 = f.v[2]
            var nx = (b[1] - a[1]) * (c2[2] - a[2]) - (b[2] - a[2]) * (c2[1] - a[1])
            var ny = (b[2] - a[2]) * (c2[0] - a[0]) - (b[0] - a[0]) * (c2[2] - a[2])
            var nz = (b[0] - a[0]) * (c2[1] - a[1]) - (b[1] - a[1]) * (c2[0] - a[0])
            val nl = sqrt(nx * nx + ny * ny + nz * nz)
            if (nl < 1e-9) { nx = 0.0; ny = 0.0; nz = 1.0 } else { nx /= nl; ny /= nl; nz /= nl }
            if (nx * (camx - a[0]) + ny * (camy - a[1]) + nz * (camz - a[2]) < 0) { nx = -nx; ny = -ny; nz = -nz }
            val sh = if (f.ground) 1.0 else 0.45 + 0.55 * max(0.0, nx * lx + ny * ly + nz * lz)
            val col = Color.rgb((Color.red(f.color) * sh).toInt().coerceIn(0, 255),
                (Color.green(f.color) * sh).toInt().coerceIn(0, 255), (Color.blue(f.color) * sh).toInt().coerceIn(0, 255))
            return Drawn(path, dsum / f.v.size, col, f.alpha, !f.ground)
        }

        val ext = radius * 5
        val gz = 0.0
        val ground = Face(listOf(doubleArrayOf(tx - ext, ty - ext, gz), doubleArrayOf(tx + ext, ty - ext, gz),
            doubleArrayOf(tx + ext, ty + ext, gz), doubleArrayOf(tx - ext, ty + ext, gz)), groundColor, 255, ground = true)
        val mid = ArrayList<Drawn>(); val roofD = ArrayList<Drawn>()
        for (f in faces) {
            if (f.roof && !showRoof) continue
            val d = proc(f) ?: continue
            if (f.roof) roofD.add(d) else mid.add(d)
        }
        mid.sortByDescending { it.depth }; roofD.sortByDescending { it.depth }
        val all = ArrayList<Drawn>()
        proc(ground)?.let { all.add(it) }
        all.addAll(mid); all.addAll(roofD)
        for (d in all) {
            fillP.color = d.color; fillP.alpha = d.alpha
            c.drawPath(d.path, fillP)
            if (d.line && d.alpha == 255) c.drawPath(d.path, lineP)
        }
        c.drawText("اسحب: دوران  •  صباعين: تحريك  •  قرّب/بعّد: تكبير", width / 2f, height - 24f, textP)
    }

    private val sdet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            dist = (dist / d.scaleFactor).coerceIn(radius * 0.2, radius * 30); invalidate(); return true
        }
    })
    private var lx0 = 0f; private var ly0 = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sdet.onTouchEvent(e)
        val n = e.pointerCount
        val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        var cx = 0f; var cy = 0f; var k = 0
        for (i in 0 until n) if (i != skip) { cx += e.getX(i); cy += e.getY(i); k++ }
        if (k > 0) { cx /= k; cy /= k }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> { lx0 = cx; ly0 = cy }
            MotionEvent.ACTION_MOVE -> {
                val dx = cx - lx0; val dy = cy - ly0
                if (n == 1) {
                    yaw -= dx * 0.008; pitch = (pitch + dy * 0.008).coerceIn(0.05, 1.5)
                } else if (n >= 2 && !sdet.isInProgress) {
                    val kk = dist / (width * 0.95)
                    var fx = -cos(yaw); var fy = -sin(yaw)
                    val fl = hypot(fx, fy); fx /= fl; fy /= fl
                    val rx = fy; val ry = -fx
                    val dxw = -dx * kk; val dyw = dy * kk
                    tx += rx * dxw + fx * dyw; ty += ry * dxw + fy * dyw
                }
                lx0 = cx; ly0 = cy
                invalidate()
            }
        }
        return true
    }
}
