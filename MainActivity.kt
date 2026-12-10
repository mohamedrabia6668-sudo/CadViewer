package com.example.cadviewer

import android.app.AlertDialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

object Dxf {
    fun parse(text: String): List<Ent> {
        val l = text.lines()
        val pairs = (0 until l.size - 1 step 2).map { (l[it].trim().toIntOrNull() ?: -1) to l[it + 1].trim() }
        val out = mutableListOf<Ent>()
        var sec = ""; var i = 0
        while (i < pairs.size) {
            val (c, v) = pairs[i]
            if (c == 0) {
                if (v == "SECTION") { sec = pairs.getOrNull(i + 1)?.second ?: ""; i += 2; continue }
                if (v == "ENDSEC") { sec = ""; i++; continue }
                if (sec == "ENTITIES") {
                    var j = i + 1
                    while (j < pairs.size && pairs[j].first != 0) j++
                    build(v, pairs.subList(i + 1, j))?.let(out::add); i = j; continue
                }
            }
            i++
        }
        return out
    }

    private fun build(type: String, b: List<Pair<Int, String>>): Ent? {
        fun g(code: Int) = b.firstOrNull { it.first == code }?.second?.toDoubleOrNull() ?: 0.0
        val layer = b.firstOrNull { it.first == 8 }?.second ?: "0"
        return when (type) {
            "LINE" -> Ln(g(10), g(20), g(11), g(21), layer)
            "CIRCLE" -> Circ(g(10), g(20), g(40), layer)
            "ARC" -> Arc(g(10), g(20), g(40), g(50), g(51), layer)
            "TEXT", "MTEXT" -> Txt(g(10), g(20), g(40).takeIf { it > 0 } ?: 2.5,
                b.firstOrNull { it.first == 1 }?.second ?: "", layer)
            "LWPOLYLINE" -> {
                val pts = mutableListOf<Pair<Double, Double>>(); var x = 0.0
                for ((c, v) in b) { if (c == 10) x = v.toDoubleOrNull() ?: 0.0; if (c == 20) pts.add(x to (v.toDoubleOrNull() ?: 0.0)) }
                Poly(pts, (g(70).toInt() and 1) == 1, layer)
            }
            else -> null
        }
    }

    fun write(ents: List<Ent>): String {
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
        sb.append("0\nENDSEC\n0\nEOF\n"); return sb.toString()
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var cad: CadView
    private lateinit var status: TextView

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::openFile) }
    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/dxf")) { uri ->
        uri?.let { contentResolver.openOutputStream(it)?.use { o -> o.write(Dxf.write(cad.ents).toByteArray()) }; toast("تم الحفظ") }
    }

    private fun openFile(uri: Uri) {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
        if (bytes.size > 6 && String(bytes, 0, 2) == "AC") {
            AlertDialog.Builder(this).setTitle("ملف DWG")
                .setMessage("الملف DWG (صيغة ثنائية مقفولة). حوّله لـ DXF بـ ODA File Converter أو LibreDWG (dwg2dxf) وافتحه هنا.")
                .setPositiveButton("تمام", null).show()
            return
        }
        cad.load(Dxf.parse(String(bytes)))
        status.text = "تم تحميل ${cad.ents.size} عنصر"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        cad = CadView(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); setBackgroundColor(Color.DKGRAY); setPadding(16, 8, 16, 8); text = "افتح ملف DXF" }
        cad.onInfo = { status.text = it }

        val bar = LinearLayout(this)
        fun btn(t: String, f: () -> Unit) = bar.addView(Button(this).apply { text = t; setOnClickListener { f() } })
        btn("فتح") { openDoc.launch(arrayOf("*/*")) }
        btn("حفظ DXF") { saveDoc.launch("drawing.dxf") }
        btn("ملاءمة") { cad.fit() }
        btn("تحريك") { cad.tool = Tool.PAN }
        btn("خط") { cad.tool = Tool.LINE }
        btn("دائرة") { cad.tool = Tool.CIRCLE }
        btn("مستطيل") { cad.tool = Tool.RECT }
        btn("قياس") { cad.tool = Tool.MEASURE }
        btn("مسح") { cad.tool = Tool.ERASE }
        btn("تراجع") { cad.undo() }
        btn("طبقات") { layersDialog() }
        btn("طبقة جديدة") { newLayer() }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            addView(HorizontalScrollView(this@MainActivity).apply { addView(bar) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(cad, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        setContentView(root)
        intent?.data?.let(::openFile)
    }

    private fun layersDialog() {
        val names = cad.layers().toTypedArray()
        if (names.isEmpty()) return toast("مفيش طبقات")
        val on = BooleanArray(names.size) { names[it] !in cad.hidden }
        AlertDialog.Builder(this).setTitle("الطبقات")
            .setMultiChoiceItems(names, on) { _, i, c -> if (c) cad.hidden.remove(names[i]) else cad.hidden.add(names[i]); cad.invalidate() }
            .setPositiveButton("تمام", null).show()
    }

    private fun newLayer() {
        val et = EditText(this)
        AlertDialog.Builder(this).setTitle("اسم الطبقة الحالية").setView(et)
            .setPositiveButton("تمام") { _, _ -> et.text.toString().ifBlank { null }?.let { cad.currentLayer = it; toast("الطبقة: $it") } }.show()
    }
}
