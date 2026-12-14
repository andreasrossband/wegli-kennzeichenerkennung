package com.rossband.falschparkermelder

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Kennzeichen in Videobildern finden und lesen (Videosuche, 1.334).
 *
 * Zwei kleine Netze, beide als ONNX in den Assets:
 *  - kz_finder.onnx: YOLOv9-tiny, 640x640, findet Kennzeichen im Bild
 *    (open-image-models, MIT). Ausgabe je Treffer: [batch, x1, y1, x2, y2,
 *    klasse, guete] im 640er-Bild mit Rand (letterbox).
 *  - kz_leser.onnx: liest einen Kennzeichen-Ausschnitt, 128x64 RGB uint8,
 *    9 Zeichenplaetze mit je 37 Wahrscheinlichkeiten (fast-plate-ocr, MIT).
 *
 * Gearbeitet wird direkt auf dem NV21-Bild des Decoders: kein Umweg ueber
 * ein 4K-Bitmap je Frame.
 */
class KzSuche(ctx: Context, private val mitXnnpack: Boolean = true) : AutoCloseable {
    /** Rechenweg, fuer das Protokoll (1.346) */
    var weg = "CPU"
        private set

    class Treffer(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val guete: Float) {
        val breite get() = x2 - x1
    }

    class Lesung(val text: String, val sicherheit: Float)

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    /**
     * 1.335: XNNPACK - optimierte Rechenwege fuer ARM, deutlich schneller
     * als der einfache CPU-Weg. Gibt es ihn nicht, bleibt es beim CPU.
     */
    private val optionen = OrtSession.SessionOptions().apply {
        // 1.346 getestet: NNAPI (KI-Chip) war auf dem Pixel 10 zwoelfmal
        // langsamer (997 s statt 85 s) - 1.348 wieder entfernt
        // 1.339: abschaltbar - Rueckfallweg, falls XNNPACK auf einem Geraet scheitert
        val mitXnn = mitXnnpack &&
            try { addXnnpack(mapOf("intra_op_num_threads" to "4")); true } catch (_: Throwable) { false }
        // Mit XNNPACK rechnet dieser selbst parallel - ORT dann einfaedig, sonst
        // streiten sich beide um die Kerne
        try { setIntraOpNumThreads(if (mitXnn) 1 else 4) } catch (_: Exception) {}
        weg = if (mitXnn) "XNNPACK" else "CPU"
    }
    private val finder: OrtSession = env.createSession(ctx.assets.open("kz_finder.onnx").use { it.readBytes() }, optionen)
    private val leser: OrtSession = env.createSession(ctx.assets.open("kz_leser.onnx").use { it.readBytes() }, optionen)
    private val finderEin = finder.inputNames.first()
    private val leserEin = leser.inputNames.first()

    private val groesse = 640
    private val bildPuffer: FloatBuffer = ByteBuffer.allocateDirect(4 * 3 * groesse * groesse)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    /** Wiederverwendet - 4,9 MB je Durchgang neu anzulegen kostet nur Speicherbereinigung */
    private val feld = FloatArray(3 * groesse * groesse)
    private val lesePuffer: ByteBuffer = ByteBuffer.allocateDirect(64 * 128 * 3).order(ByteOrder.nativeOrder())

    /** RGB eines Bildpunkts aus NV21 (BT.601, wie FrameExtractor) */
    private inline fun rgb(nv21: ByteArray, w: Int, h: Int, x: Int, y: Int, aus: (Int, Int, Int) -> Unit) {
        val hell = ((nv21[y * w + x].toInt() and 0xff) - 16).coerceAtLeast(0)
        val uv = w * h + (y shr 1) * w + (x and 1.inv())
        val v = (nv21[uv].toInt() and 0xff) - 128
        val u = (nv21[uv + 1].toInt() and 0xff) - 128
        val y1192 = 1192 * hell
        aus(
            ((y1192 + 1634 * v).coerceIn(0, 262143)) shr 10,
            ((y1192 - 833 * v - 400 * u).coerceIn(0, 262143)) shr 10,
            ((y1192 + 2066 * u).coerceIn(0, 262143)) shr 10
        )
    }

    /**
     * Kennzeichen im Bereich [bx, by, bw, bh] des Bildes suchen. Koordinaten
     * der Treffer im ganzen Bild.
     */
    fun finde(nv21: ByteArray, w: Int, h: Int, bx: Int, by: Int, bw: Int, bh: Int, mindestGuete: Float = 0.25f): List<Treffer> {
        val r = minOf(groesse.toFloat() / bw, groesse.toFloat() / bh)
        val nw = Math.round(bw * r)
        val nh = Math.round(bh * r)
        val dw = (groesse - nw) / 2f
        val dh = (groesse - nh) / 2f
        val ebene = groesse * groesse
        val grau = 114f / 255f
        bildPuffer.clear()
        for (y in 0 until groesse) {
            val sy = ((y - dh) / r).toInt()
            val innenY = y >= dh && y < dh + nh && sy in 0 until bh
            for (x in 0 until groesse) {
                val i = y * groesse + x
                val sx = ((x - dw) / r).toInt()
                if (innenY && x >= dw && x < dw + nw && sx in 0 until bw) {
                    val px = (bx + sx).coerceIn(0, w - 1)
                    val py = (by + sy).coerceIn(0, h - 1)
                    rgb(nv21, w, h, px, py) { rr, gg, bb ->
                        feld[i] = rr / 255f
                        feld[ebene + i] = gg / 255f
                        feld[2 * ebene + i] = bb / 255f
                    }
                } else {
                    feld[i] = grau; feld[ebene + i] = grau; feld[2 * ebene + i] = grau
                }
            }
        }
        bildPuffer.put(feld)
        bildPuffer.rewind()
        val liste = ArrayList<Treffer>()
        OnnxTensor.createTensor(env, bildPuffer, longArrayOf(1, 3, groesse.toLong(), groesse.toLong())).use { t ->
            finder.run(mapOf(finderEin to t)).use { erg ->
                @Suppress("UNCHECKED_CAST")
                val zeilen = erg[0].value as Array<FloatArray>
                for (z in zeilen) {
                    if (z.size < 7 || z[6] < mindestGuete) continue
                    val x1 = (z[1] - dw) / r + bx
                    val y1 = (z[2] - dh) / r + by
                    val x2 = (z[3] - dw) / r + bx
                    val y2 = (z[4] - dh) / r + by
                    if (x2 - x1 < 8 || y2 - y1 < 4) continue
                    liste.add(Treffer(x1, y1, x2, y2, z[6]))
                }
            }
        }
        return liste
    }

    private val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_"

    /** Ausschnitt eines Treffers lesen (bilinear auf 128x64) */
    fun lies(nv21: ByteArray, w: Int, h: Int, t: Treffer): Lesung {
        val x0 = t.x1.coerceIn(0f, w - 1f); val x1 = t.x2.coerceIn(0f, w - 1f)
        val y0 = t.y1.coerceIn(0f, h - 1f); val y1 = t.y2.coerceIn(0f, h - 1f)
        lesePuffer.clear()
        for (y in 0 until 64) {
            val sy = y0 + (y + 0.5f) / 64f * (y1 - y0)
            for (x in 0 until 128) {
                val sx = x0 + (x + 0.5f) / 128f * (x1 - x0)
                // bilinear aus vier Nachbarn
                val ix = sx.toInt().coerceIn(0, w - 2); val iy = sy.toInt().coerceIn(0, h - 2)
                val fx = (sx - ix).coerceIn(0f, 1f); val fy = (sy - iy).coerceIn(0f, 1f)
                var r = 0f; var g = 0f; var b = 0f
                for ((dx, dy, gew) in arrayOf(
                    Triple(0, 0, (1 - fx) * (1 - fy)), Triple(1, 0, fx * (1 - fy)),
                    Triple(0, 1, (1 - fx) * fy), Triple(1, 1, fx * fy))) {
                    rgb(nv21, w, h, ix + dx, iy + dy) { rr, gg, bb -> r += rr * gew; g += gg * gew; b += bb * gew }
                }
                lesePuffer.put(r.toInt().coerceIn(0, 255).toByte())
                lesePuffer.put(g.toInt().coerceIn(0, 255).toByte())
                lesePuffer.put(b.toInt().coerceIn(0, 255).toByte())
            }
        }
        lesePuffer.rewind()
        OnnxTensor.createTensor(env, lesePuffer, longArrayOf(1, 64, 128, 3), OnnxJavaType.UINT8).use { tensor ->
            leser.run(mapOf(leserEin to tensor)).use { erg ->
                @Suppress("UNCHECKED_CAST")
                val plaetze = (erg[0].value as Array<Array<FloatArray>>)[0]
                val sb = StringBuilder()
                var summe = 0f
                for (p in plaetze) {
                    var best = 0
                    for (k in p.indices) if (p[k] > p[best]) best = k
                    summe += p[best]
                    val c = alphabet.getOrElse(best) { '_' }
                    if (c != '_') sb.append(c)
                }
                return Lesung(sb.toString(), if (plaetze.isEmpty()) 0f else summe / plaetze.size)
            }
        }
    }

    /** Schaerfe im Treffer: Varianz des Laplace-Filters auf der Helligkeit */
    fun schaerfe(nv21: ByteArray, w: Int, h: Int, t: Treffer): Double {
        val x0 = t.x1.toInt().coerceIn(1, w - 2); val x1 = t.x2.toInt().coerceIn(1, w - 2)
        val y0 = t.y1.toInt().coerceIn(1, h - 2); val y1 = t.y2.toInt().coerceIn(1, h - 2)
        if (x1 <= x0 || y1 <= y0) return 0.0
        var s = 0.0; var q = 0.0; var n = 0
        for (y in y0..y1) for (x in x0..x1) {
            fun l(xx: Int, yy: Int) = (nv21[yy * w + xx].toInt() and 0xff)
            val v = (l(x - 1, y) + l(x + 1, y) + l(x, y - 1) + l(x, y + 1) - 4 * l(x, y)).toDouble()
            s += v; q += v * v; n++
        }
        if (n == 0) return 0.0
        val m = s / n
        return q / n - m * m
    }

    override fun close() {
        try { finder.close() } catch (_: Exception) {}
        try { leser.close() } catch (_: Exception) {}
        try { optionen.close() } catch (_: Exception) {}
    }
}
