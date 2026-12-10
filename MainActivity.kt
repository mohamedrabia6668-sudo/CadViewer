package com.example.cadviewer

import android.app.AlertDialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import java.util.Locale
import android.view.View
import android.text.InputType
import androidx.activity.OnBackPressedCallback
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlin.math.*

class Tf(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    fun ap(x: Double, y: Double) = (a * x + c * y + e) to (b * x + d * y + f)
    operator fun times(o: Tf) = Tf(a * o.a + c * o.b, b * o.a + d * o.b, a * o.c + c * o.d, b * o.c + d * o.d,
        a * o.e + c * o.f + e, b * o.e + d * o.f + f)
    val sc get() = hypot(a, b)
    val det get() = a * d - b * c
    companion object { val I = Tf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0) }
}

object Dxf {
    val skipped = LinkedHashMap<String, Int>()
    private class Rec(val type: String, val d: List<Pair<Int, String>>) {
        fun s(code: Int) = d.firstOrNull { it.first == code }?.second
        fun n(code: Int, def: Double = 0.0) = s(code)?.toDoubleOrNull() ?: def
        fun all(code: Int) = d.filter { it.first == code }.map { it.second }
    }
    private class Blk(val base: Pair<Double, Double>, val recs: List<Rec>)

    fun parse(text: String): List<Ent> {
        skipped.clear()
        val l = text.lines()
        val pairs = ArrayList<Pair<Int, String>>()
        var i = 0
        while (i + 1 < l.size) { pairs.add((l[i].trim().toIntOrNull() ?: -1) to l[i + 1].trim()); i += 2 }
        val ents = ArrayList<Rec>(); val blockRecs = ArrayList<Rec>()
        var sec = ""; i = 0
        while (i < pairs.size) {
            val (c, v) = pairs[i]
            if (c == 0) {
                if (v == "SECTION") { sec = pairs.getOrNull(i + 1)?.second ?: ""; i += 2; continue }
                if (v == "ENDSEC") { sec = ""; i++; continue }
                if (sec == "ENTITIES" || sec == "BLOCKS") {
                    var j = i + 1
                    while (j < pairs.size && pairs[j].first != 0) j++
                    val r = Rec(v, pairs.subList(i + 1, j))
                    if (sec == "ENTITIES") ents.add(r) else blockRecs.add(r)
                    i = j; continue
                }
            }
            i++
        }
        val blocks = HashMap<String, Blk>()
        var name: String? = null; var base = 0.0 to 0.0; var cur = ArrayList<Rec>()
        for (r in blockRecs) when (r.type) {
            "BLOCK" -> { name = r.s(2); base = r.n(10) to r.n(20); cur = ArrayList() }
            "ENDBLK" -> { name?.let { blocks[it] = Blk(base, cur) }; name = null }
            else -> cur.add(r)
        }
        val out = ArrayList<Ent>()
        conv(ents, Tf.I, "0", 0, blocks, out)
        return out
    }

    private fun conv(recs: List<Rec>, tf: Tf, pl: String, depth: Int, blocks: Map<String, Blk>, out: MutableList<Ent>) {
        var i = 0
        while (i < recs.size) {
            val r = recs[i]
            var layer = r.s(8) ?: "0"; if (layer == "0") layer = pl
            when (r.type) {
                "POLYLINE" -> {
                    var j = i + 1; val vs = ArrayList<Triple<Double, Double, Double>>()
                    while (j < recs.size && recs[j].type != "SEQEND") {
                        if (recs[j].type == "VERTEX") vs.add(Triple(recs[j].n(10), recs[j].n(20), recs[j].n(42)))
                        j++
                    }
                    val closed = (r.n(70).toInt() and 1) == 1
                    if (vs.size > 1) out.add(xf(Poly(bulgePts(vs, closed), closed, layer), tf))
                    i = j + 1; continue
                }
                "INSERT" -> blocks[r.s(2)]?.let { b ->
                    if (depth < 8) {
                        val rot = Math.toRadians(r.n(50))
                        val t = Tf(1.0, 0.0, 0.0, 1.0, r.n(10), r.n(20)) *
                            Tf(cos(rot), sin(rot), -sin(rot), cos(rot), 0.0, 0.0) *
                            Tf(r.n(41, 1.0), 0.0, 0.0, r.n(42, 1.0), 0.0, 0.0) *
                            Tf(1.0, 0.0, 0.0, 1.0, -b.base.first, -b.base.second)
                        conv(b.recs, tf * t, layer, depth + 1, blocks, out)
                    }
                }
                "DIMENSION" -> blocks[r.s(2)]?.let { b -> if (depth < 8) conv(b.recs, tf, layer, depth + 1, blocks, out) }
                else -> single(r, layer).forEach { out.add(xf(it, tf)) }
            }
            i++
        }
    }

    private fun single(r: Rec, layer: String): List<Ent> = when (r.type) {
        "LINE" -> listOf(Ln(r.n(10), r.n(20), r.n(11), r.n(21), layer))
        "CIRCLE" -> listOf(Circ(r.n(10), r.n(20), r.n(40), layer))
        "ARC" -> listOf(Arc(r.n(10), r.n(20), r.n(40), r.n(50), r.n(51), layer))
        "TEXT", "MTEXT" -> {
            val s = (r.all(3) + r.all(1)).joinToString("")
            listOf(Txt(r.n(10), r.n(20), r.n(40).takeIf { it > 0 } ?: 2.5, clean(s), layer))
        }
        "LWPOLYLINE" -> {
            val v = ArrayList<Triple<Double, Double, Double>>(); var x = 0.0
            for ((c, s) in r.d) {
                val num = s.toDoubleOrNull() ?: 0.0
                when (c) { 10 -> x = num; 20 -> v.add(Triple(x, num, 0.0)); 42 -> if (v.isNotEmpty()) v[v.size - 1] = v.last().copy(third = num) }
            }
            val closed = (r.n(70).toInt() and 1) == 1
            if (v.size > 1) listOf(Poly(bulgePts(v, closed), closed, layer)) else emptyList()
        }
        "ELLIPSE" -> {
            val cx = r.n(10); val cy = r.n(20); val mx = r.n(11); val my = r.n(21); val ra = r.n(40, 1.0)
            val t0 = r.n(41); var sw = r.n(42, 2 * PI) - t0; if (sw <= 0) sw += 2 * PI
            val full = abs(sw - 2 * PI) < 1e-6; val n = 72
            val pts = (0..(if (full) n - 1 else n)).map {
                val t = t0 + sw * it / n
                (cx + mx * cos(t) - my * ra * sin(t)) to (cy + my * cos(t) + mx * ra * sin(t))
            }
            listOf(Poly(pts, full, layer))
        }
        "SPLINE" -> {
            var xs = r.all(11).map { it.toDoubleOrNull() ?: 0.0 }; var ys = r.all(21).map { it.toDoubleOrNull() ?: 0.0 }
            if (xs.isEmpty()) { xs = r.all(10).map { it.toDoubleOrNull() ?: 0.0 }; ys = r.all(20).map { it.toDoubleOrNull() ?: 0.0 } }
            val pts = xs.zip(ys)
            if (pts.size > 1) listOf(Poly(pts, (r.n(70).toInt() and 1) == 1, layer)) else emptyList()
        }
        "SOLID", "TRACE", "3DFACE" -> {
            val pts = (0..3).mapNotNull { k -> if (r.s(10 + k) != null) r.n(10 + k) to r.n(20 + k) else null }
            val ordered = if (r.type == "3DFACE" || pts.size < 4) pts else listOf(pts[0], pts[1], pts[3], pts[2])
            if (ordered.size > 2) listOf(Poly(ordered, true, layer)) else emptyList()
        }
        "LEADER" -> {
            val xs = r.all(10).map { it.toDoubleOrNull() ?: 0.0 }; val ys = r.all(20).map { it.toDoubleOrNull() ?: 0.0 }
            if (xs.size > 1) listOf(Poly(xs.zip(ys), false, layer)) else emptyList()
        }
        "SEQEND", "VERTEX", "ATTRIB", "ATTDEF" -> emptyList()
        else -> { skipped[r.type] = (skipped[r.type] ?: 0) + 1; emptyList() }
    }

    private fun clean(s: String) = s.replace("\\P", " ").replace(Regex("\\\\[A-Za-z][^;\\\\]*;"), "")
        .replace("{", "").replace("}", "").replace("%%c", "Ø").replace("%%d", "°").replace("%%p", "±")

    private fun bulgePts(v: List<Triple<Double, Double, Double>>, closed: Boolean): List<Pair<Double, Double>> {
        val res = ArrayList<Pair<Double, Double>>(); val n = v.size
        for (k in 0 until n) {
            val p = v[k]; res.add(p.first to p.second)
            if (k == n - 1 && !closed) break
            val q = v[(k + 1) % n]
            if (p.third != 0.0) res.addAll(arcPts(p.first, p.second, q.first, q.second, p.third))
        }
        return res
    }

    private fun arcPts(x1: Double, y1: Double, x2: Double, y2: Double, b: Double): List<Pair<Double, Double>> {
        val dx = x2 - x1; val dy = y2 - y1; val d = hypot(dx, dy)
        if (d < 1e-12) return emptyList()
        val th = 4 * atan(b); val off = (d / 2) * (1 - b * b) / (2 * b)
        val cx = (x1 + x2) / 2 + (-dy / d) * off; val cy = (y1 + y2) / 2 + (dx / d) * off
        val r = hypot(x1 - cx, y1 - cy); val a0 = atan2(y1 - cy, x1 - cx)
        val steps = max(2, (abs(th) / (PI / 18)).toInt())
        return (1 until steps).map { val a = a0 + th * it / steps; (cx + r * cos(a)) to (cy + r * sin(a)) }
    }

    private fun circPts(cx: Double, cy: Double, r: Double) =
        (0 until 64).map { val a = 2 * PI * it / 64; (cx + r * cos(a)) to (cy + r * sin(a)) }

    private fun arcAll(e: Arc): List<Pair<Double, Double>> {
        var sw = (((e.a1 - e.a0) % 360) + 360) % 360; if (sw == 0.0) sw = 360.0
        return (0..48).map { val a = Math.toRadians(e.a0 + sw * it / 48); (e.cx + e.r * cos(a)) to (e.cy + e.r * sin(a)) }
    }

    private fun xf(e: Ent, t: Tf): Ent {
        if (t === Tf.I) return e
        val uni = abs(hypot(t.a, t.b) - hypot(t.c, t.d)) < 1e-9 * max(1.0, hypot(t.a, t.b)) && t.det > 0
        return when (e) {
            is Ln -> { val p = t.ap(e.x1, e.y1); val q = t.ap(e.x2, e.y2); Ln(p.first, p.second, q.first, q.second, e.layer) }
            is Poly -> Poly(e.pts.map { t.ap(it.first, it.second) }, e.closed, e.layer)
            is Txt -> { val p = t.ap(e.x, e.y); Txt(p.first, p.second, e.h * t.sc, e.s, e.layer) }
            is Circ -> if (uni) { val p = t.ap(e.cx, e.cy); Circ(p.first, p.second, e.r * t.sc, e.layer) }
                else xf(Poly(circPts(e.cx, e.cy, e.r), true, e.layer), t)
            is Arc -> if (uni) { val p = t.ap(e.cx, e.cy); val rot = Math.toDegrees(atan2(t.b, t.a))
                Arc(p.first, p.second, e.r * t.sc, e.a0 + rot, e.a1 + rot, e.layer) }
                else xf(Poly(arcAll(e), false, e.layer), t)
        }
    }

    fun write(ents: List<Ent>, model: Model3D): String {
        val sb = StringBuilder("0\nSECTION\n2\nENTITIES\n")
        fun p(c: Int, v: Any) { sb.append(c).append('\n').append(v).append('\n') }
        for (e in ents) when (e) {
            is Ln -> { p(0, "LINE"); p(8, e.layer); p(10, e.x1); p(20, e.y1); p(11, e.x2); p(21, e.y2) }
            is Circ -> { p(0, "CIRCLE"); p(8, e.layer); p(10, e.cx); p(20, e.cy); p(40, e.r) }
            is Arc -> { p(0, "ARC"); p(8, e.layer); p(10, e.cx); p(20, e.cy); p(40, e.r); p(50, e.a0); p(51, e.a1) }
            is Poly -> { p(0, "LWPOLYLINE"); p(8, e.layer); p(90, e.pts.size); p(70, if (e.closed) 1 else 0)
                e.pts.forEach { p(10, it.first); p(20, it.second) } }
            is Txt -> { p(0, "TEXT"); p(8, e.layer); p(10, e.x); p(20, e.y); p(40, e.h); p(1, e.s) }
        }
        fun rect(layer: String, pts: List<Pair<Double, Double>>) {
            if (pts.size < 3) return
            p(0, "LWPOLYLINE"); p(8, layer); p(90, pts.size); p(70, 1)
            pts.forEach { p(10, it.first); p(20, it.second) }
        }
        for (w in model.walls) rect("WALLS", wallCorners(w))
        for (c in model.cols) { val h = c.size / 2
            rect("COLUMNS", listOf(c.x - h to c.y - h, c.x + h to c.y - h, c.x + h to c.y + h, c.x - h to c.y + h)) }
        for (o in model.ops) { val w = model.walls.firstOrNull { it.id == o.wallId } ?: continue
            rect(if (o.door) "DOORS" else "WINDOWS", openingCorners(w, o)) }
        model.roof?.let { rect("ROOF", it.pts) }
        sb.append("0\nENDSEC\n0\nEOF\n"); return sb.toString()
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var cad: CadView
    private lateinit var view3d: Cad3DView
    private lateinit var status: TextView
    private lateinit var root2d: LinearLayout
    private lateinit var root3d: LinearLayout
    private val toolBtns = LinkedHashMap<Tool, Button>()

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::openFile) }
    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/dxf")) { uri ->
        uri?.let { contentResolver.openOutputStream(it)?.use { o -> o.write(Dxf.write(cad.ents, cad.model).toByteArray()) }; toast("تم الحفظ") }
    }
    private val saveObj = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { contentResolver.openOutputStream(it)?.use { o -> o.write(view3d.toObj().toByteArray()) }; toast("تم تصدير الموديل") }
    }

    private fun openFile(uri: Uri) {
        status.text = "جاري التحميل..."
        Thread {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            runOnUiThread {
                if (bytes == null) { status.text = "تعذر فتح الملف"; return@runOnUiThread }
                if (bytes.size > 6 && String(bytes, 0, 4) == "AC10") {
                    status.text = "الملف DWG"
                    AlertDialog.Builder(this).setTitle("ملف DWG")
                        .setMessage("التطبيق لسه ميقدرش يقرا DWG مباشرة. حوّل الملف لـ DXF الأول وافتحه هنا.")
                        .setPositiveButton("تمام", null).show()
                } else {
                    try {
                        cad.load(Dxf.parse(String(bytes)))
                        val sk = Dxf.skipped.entries.joinToString("، ") { "${it.key}×${it.value}" }
                        status.text = "تم تحميل ${cad.ents.size} عنصر" + (if (sk.isNotEmpty()) "  •  متجاهَل: $sk" else "")
                    } catch (e: Exception) { status.text = "خطأ في قراءة الملف: ${e.message}" }
                }
            }
        }.start()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun btn(t: String, f: () -> Unit) = Button(this).apply {
        text = t; textSize = 12f; isAllCaps = false; minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(4, 22, 4, 22); setBackgroundColor(Color.rgb(225, 225, 225)); setTextColor(Color.BLACK)
        setOnClickListener { f() }
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(3, 3, 3, 3) }
    }

    private fun row(vararg b: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.rgb(240, 240, 245)); b.forEach { addView(it) }
    }

    private fun select(t: Tool) {
        cad.tool = t
        toolBtns.forEach { (k, v) -> v.setBackgroundColor(if (k == t) Color.rgb(120, 170, 255) else Color.rgb(225, 225, 225)) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        cad = CadView(this)
        view3d = Cad3DView(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); setBackgroundColor(Color.DKGRAY); setPadding(16, 10, 16, 10); text = "جديد أو افتح ملف DXF" }
        cad.onInfo = { status.text = it }
        cad.onAskWall = { askWall(it) }
        cad.onAskOpening = { askOpening(it) }

        val top = row(btn("جديد") { newDoc() }, btn("فتح") { openDoc.launch(arrayOf("*/*")) },
            btn("حفظ DXF") { saveDoc.launch("drawing.dxf") }, btn("أبعاد المبنى") { settingsDialog() })
        val n2 = linkedMapOf(Tool.PAN to "تحريك", Tool.LINE to "خط", Tool.CIRCLE to "دائرة", Tool.RECT to "مستطيل", Tool.MEASURE to "قياس", Tool.ERASE to "مسح")
        val nb = linkedMapOf(Tool.WALL to "حائط", Tool.COLUMN to "عمود", Tool.DOOR to "باب", Tool.WINDOW to "شباك")
        (n2 + nb).forEach { (t, n) -> toolBtns[t] = btn(n) { select(t) } }
        val tools = row(*n2.keys.map { toolBtns[it]!! }.toTypedArray())
        val roofBtn = btn("سقف") { status.text = cad.makeRoof() }
        val b3d = btn("عرض 3D") { show3d() }
        b3d.setBackgroundColor(Color.rgb(190, 150, 255))
        val build = row(*nb.keys.map { toolBtns[it]!! }.toTypedArray(), roofBtn, b3d)

        val blue = Color.rgb(120, 170, 255); val grey = Color.rgb(225, 225, 225)
        val orthoBtn = btn("أورثو") {}
        orthoBtn.setOnClickListener { cad.ortho = !cad.ortho; orthoBtn.setBackgroundColor(if (cad.ortho) blue else grey); status.text = if (cad.ortho) "أورثو شغال: خط أفقي أو رأسي فقط" else "أورثو متوقف" }
        val dimsBtn = btn("الأبعاد") {}
        dimsBtn.setOnClickListener { cad.showDims = !cad.showDims; dimsBtn.setBackgroundColor(if (cad.showDims) blue else grey) }
        val actions = row(btn("ملاءمة") { cad.fit() }, btn("تراجع") { cad.undo() }, btn("الطبقات") { layersDialog() }, orthoBtn, dimsBtn)

        root2d = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(cad, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(tools, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(build, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val roofToggle = btn("السقف: ظاهر") {}
        roofToggle.setOnClickListener { view3d.showRoof = !view3d.showRoof; roofToggle.text = if (view3d.showRoof) "السقف: ظاهر" else "السقف: مخفي" }
        val bar3 = row(btn("رجوع للرسم") { show2d() }, btn("منظر علوي") { view3d.topView() }, btn("إعادة") { view3d.reset() },
            roofToggle, btn("تصدير OBJ") { saveObj.launch("model.obj") })
        root3d = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            addView(bar3, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(view3d, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }

        setContentView(FrameLayout(this).apply {
            addView(root2d, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(root3d, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (root3d.visibility == View.VISIBLE) show2d() else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        select(Tool.PAN)
        intent?.data?.let(::openFile)
    }

    private fun show3d() {
        if (cad.model.isEmpty()) { toast("ارسم حوائط أو أعمدة الأول (أداة حائط / عمود)"); return }
        view3d.setModel(cad.model)
        root2d.visibility = View.GONE; root3d.visibility = View.VISIBLE
    }

    private fun show2d() { root3d.visibility = View.GONE; root2d.visibility = View.VISIBLE }

    private fun settingsDialog() {
        val mdl = cad.model
        val fields = listOf<Triple<String, () -> Double, (Double) -> Unit>>(
            Triple("سمك الحائط", { mdl.wallT }, { v -> mdl.wallT = v }),
            Triple("ارتفاع الحائط", { mdl.wallH }, { v -> mdl.wallH = v }),
            Triple("مقاس العمود", { mdl.colSize }, { v -> mdl.colSize = v }),
            Triple("ارتفاع العمود", { mdl.colH }, { v -> mdl.colH = v }),
            Triple("عرض الباب", { mdl.doorW }, { v -> mdl.doorW = v }),
            Triple("ارتفاع الباب", { mdl.doorH }, { v -> mdl.doorH = v }),
            Triple("عرض الشباك", { mdl.winW }, { v -> mdl.winW = v }),
            Triple("ارتفاع الشباك", { mdl.winH }, { v -> mdl.winH = v }),
            Triple("ارتفاع حافة الشباك عن الأرض", { mdl.winSill }, { v -> mdl.winSill = v }),
            Triple("سمك السقف", { mdl.roofTh }, { v -> mdl.roofTh = v }),
            Triple("بروز السقف عن الحوائط", { mdl.roofOver }, { v -> mdl.roofOver = v })
        )
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 16, 32, 16) }
        val edits = fields.map { (label, get, _) ->
            box.addView(TextView(this).apply { text = label })
            EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(get().toString())
            }.also { box.addView(it) }
        }
        fun apply(all: Boolean) {
            fields.forEachIndexed { i, (_, _, set) -> edits[i].text.toString().toDoubleOrNull()?.takeIf { it > 0 }?.let(set) }
            if (all) cad.applyAllSettings()
            toast("تم الحفظ")
        }
        AlertDialog.Builder(this).setTitle("أبعاد المبنى (بوحدات الرسم، الافتراضي سم)")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("حفظ للجديد") { _, _ -> apply(false) }
            .setNeutralButton("حفظ وتطبيق على الكل") { _, _ -> apply(true) }
            .setNegativeButton("إلغاء", null).show()
    }

    private var lastLen = 400.0
    private var lastAng = 0.0

    private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else String.format(Locale.US, "%.2f", d)

    private fun numEt(v: Double, signed: Boolean = false) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or (if (signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
        setText(fmt(v)); setSelectAllOnFocus(true)
    }

    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 14, 0, 0) }

    private fun askWall(start: Pair<Double, Double>) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 16, 40, 8) }
        val lenEt = numEt(lastLen); val angEt = numEt(lastAng, true)
        box.addView(label("نقطة البداية: X=${fmt(start.first)}  Y=${fmt(start.second)}"))
        box.addView(label("الطول")); box.addView(lenEt)
        box.addView(label("الاتجاه بالدرجات (0 = يمين، 90 = فوق، 180 = شمال، 270 = تحت)")); box.addView(angEt)
        val dirs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("→" to 0.0, "↑" to 90.0, "←" to 180.0, "↓" to 270.0).forEach { (t, a) ->
            dirs.addView(Button(this).apply {
                text = t; setOnClickListener { angEt.setText(fmt(a)) }
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            })
        }
        box.addView(dirs)
        fun go(cont: Boolean) {
            val len = lenEt.text.toString().toDoubleOrNull(); val ang = angEt.text.toString().toDoubleOrNull() ?: 0.0
            if (len == null || len <= 0) { toast("اكتب طول صحيح"); askWall(start); return }
            lastLen = len; lastAng = ang
            status.text = cad.addWallPolar(len, ang)
            if (cont) cad.anchor?.let { askWall(it) } else cad.clearAnchor()
        }
        AlertDialog.Builder(this).setTitle("حائط بالمقاس").setView(box)
            .setPositiveButton("ارسم وكمّل") { _, _ -> go(true) }
            .setNeutralButton("ارسم بس") { _, _ -> go(false) }
            .setNegativeButton("إلغاء") { _, _ -> cad.clearAnchor() }
            .setOnCancelListener { cad.clearAnchor() }.show()
    }

    private fun askOpening(r: OpenReq) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 16, 40, 8) }
        val wEt = numEt(r.w); val hEt = numEt(r.h); val sEt = numEt(r.sill); val pEt = numEt(r.pos)
        box.addView(label("طول الحائط = ${fmt(r.wallLen)}  •  ارتفاعه = ${fmt(r.wallH)}"))
        box.addView(label("العرض")); box.addView(wEt)
        box.addView(label("الارتفاع")); box.addView(hEt)
        if (!r.door) { box.addView(label("ارتفاع حافة الشباك عن الأرض")); box.addView(sEt) }
        box.addView(label("مركز الفتحة يبعد عن بداية الحائط")); box.addView(pEt)
        AlertDialog.Builder(this).setTitle(if (r.door) "مقاس الباب" else "مقاس الشباك")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("تمام") { _, _ ->
                val w = wEt.text.toString().toDoubleOrNull(); val h = hEt.text.toString().toDoubleOrNull()
                val s = if (r.door) 0.0 else (sEt.text.toString().toDoubleOrNull() ?: 0.0)
                val p = pEt.text.toString().toDoubleOrNull() ?: r.pos
                if (w == null || h == null || w <= 0 || h <= 0) toast("اكتب مقاسات صحيحة")
                else status.text = cad.addOpening(r.wallId, p, w, h, s, r.door)
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun newDoc() {
        AlertDialog.Builder(this).setTitle("رسم جديد").setMessage("هيتمسح الرسم الحالي. متأكد؟")
            .setPositiveButton("أيوه") { _, _ -> cad.load(emptyList()); cad.currentLayer = "0"; status.text = "رسم جديد" }
            .setNegativeButton("لا", null).show()
    }

    private fun layersDialog() {
        val names = cad.layers().toTypedArray()
        val on = BooleanArray(names.size) { names[it] !in cad.hidden }
        AlertDialog.Builder(this).setTitle("الطبقات (الحالية: ${cad.currentLayer})")
            .setMultiChoiceItems(names, on) { _, i, c -> if (c) cad.hidden.remove(names[i]) else cad.hidden.add(names[i]); cad.invalidate() }
            .setNeutralButton("طبقة جديدة") { _, _ -> newLayer() }
            .setPositiveButton("تمام", null).show()
    }

    private fun newLayer() {
        val et = EditText(this)
        AlertDialog.Builder(this).setTitle("اسم الطبقة الحالية").setView(et)
            .setPositiveButton("تمام") { _, _ -> et.text.toString().ifBlank { null }?.let { cad.currentLayer = it; toast("الطبقة: $it") } }.show()
    }
}
