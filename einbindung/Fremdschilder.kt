package com.rossband.falschparkermelder

import android.graphics.Bitmap
import android.graphics.RectF

/**
 * Fremde Kennzeichen auf einem Foto finden und verpixeln (1.364).
 *
 * Der Kennzeichen-Finder der Videosuche findet alle Schilder im Bild. Das
 * eigene (Primaer-)Kennzeichen bleibt: erkannt an seiner bekannten Lage
 * und/oder daran, dass es sich wie das eingetragene Kennzeichen liest. Ist
 * beides unbekannt, gilt das groesste, mittigste Schild als das eigene. Ist
 * etwas bekannt, das eigene aber nicht zu finden oder widerspruechlich,
 * wird gar nicht verpixelt (1.365) - das eigene darf nie verschwinden.
 *
 * Verpixelt wird wie im Editor (SchwaerzenView.male): grobe Kloetze aus dem
 * Bildinhalt, kein Weichzeichner.
 */
object Fremdschilder {

    /** Bitmap als NV21 - so arbeitet der Finder */
    fun nv21(b: Bitmap): Triple<ByteArray, Int, Int> {
        val w = b.width and 1.inv(); val h = b.height and 1.inv()
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val aus = ByteArray(w * h * 3 / 2)
        for (y in 0 until h) for (x in 0 until w) {
            val c = px[y * w + x]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val bl = c and 255
            aus[y * w + x] = ((((66 * r + 129 * g + 25 * bl + 128) shr 8) + 16).coerceIn(0, 255)).toByte()
            if (y and 1 == 0 && x and 1 == 0) {
                val i = w * h + (y shr 1) * w + x
                aus[i] = ((((112 * r - 94 * g - 18 * bl + 128) shr 8) + 128).coerceIn(0, 255)).toByte()
                aus[i + 1] = ((((-38 * r - 74 * g + 112 * bl + 128) shr 8) + 128).coerceIn(0, 255)).toByte()
            }
        }
        return Triple(aus, w, h)
    }

    /**
     * Flaechen der fremden Schilder in Bildpunkten von [b], mit etwas Rand.
     * [eigenBox]: Lage des eigenen Schilds im Bild, wenn bekannt.
     * [eigenKz]: das eingetragene Kennzeichen, wenn bekannt.
     */
    fun finde(k: KzSuche, b: Bitmap, eigenBox: RectF?, eigenKz: String?): List<RectF> {
        val (nv, w, h) = nv21(b)
        val treffer = k.finde(nv, w, h, 0, 0, w, h).filter { it.guete >= 0.35f }
        if (treffer.isEmpty()) return emptyList()
        val fremd: List<KzSuche.Treffer>
        if (eigenBox == null && eigenKz.isNullOrBlank()) {
            // Nichts bekannt: das groesste, mittigste ist das eigene - und
            // verpixelt wird nur, was deutlich kleiner ist
            val best = treffer.maxByOrNull { t ->
                val cx = (t.x1 + t.x2) / 2 / w - 0.5f; val cy = (t.y1 + t.y2) / 2 / h - 0.5f
                (t.x2 - t.x1) * (1f - 0.8f * kotlin.math.sqrt(cx * cx + cy * cy))
            } ?: return emptyList()
            val bb = best.x2 - best.x1
            fremd = treffer.filter { it !== best && (it.x2 - it.x1) < 0.8f * bb }
        } else {
            // 1.365: Verpixelt wird nur, wenn das eigene Schild sicher unter den
            // gefundenen steckt - an seiner Lage oder an seiner Lesung. Wird es
            // nicht gefunden oder widersprechen sich Lage und Lesung, bleibt das
            // ganze Foto unveraendert. Lieber ein fremdes Schild zu viel als das
            // eigene weg.
            val kz = eigenKz?.takeIf { it.isNotBlank() }
            val lesung = HashMap<KzSuche.Treffer, String>()
            if (kz != null) for (t in treffer)
                lesung[t] = try { k.lies(nv, w, h, t).text.trim('_') } catch (_: Throwable) { "" }
            fun abstand(l: String) =
                VideoSuche.lev(Kennzeichen.schluessel(l), Kennzeichen.schluessel(kz!!))
            fun liestSichWieEigenes(t: KzSuche.Treffer): Boolean {
                val l = lesung[t] ?: return false
                return l.length >= 4 && (VideoSuche.gleichGelesen(l, kz!!) || abstand(l) <= 1)
            }
            /** Klar gelesen und klar etwas anderes als das eigene */
            fun liestSichFremd(t: KzSuche.Treffer): Boolean {
                val l = lesung[t] ?: return false
                return l.length >= 5 && !VideoSuche.gleichGelesen(l, kz!!) && abstand(l) >= 3
            }
            val anDerLage = if (eigenBox == null) emptyList() else treffer.filter { t ->
                val cx = (t.x1 + t.x2) / 2; val cy = (t.y1 + t.y2) / 2
                val rx = eigenBox.width() * 0.6f; val ry = eigenBox.height() * 0.8f
                cx >= eigenBox.left - rx && cx <= eigenBox.right + rx &&
                    cy >= eigenBox.top - ry && cy <= eigenBox.bottom + ry
            }
            val anDerLesung = if (kz == null) emptyList() else treffer.filter { liestSichWieEigenes(it) }
            if (kz != null && anDerLage.isNotEmpty()) {
                // Widerspruch 1: an der gespeicherten Stelle liest sich ein
                // Schild klar anders als das eingetragene Kennzeichen
                if (anDerLage.any { liestSichFremd(it) && it !in anDerLesung }) return emptyList()
                // Widerspruch 2: die Lesung zeigt auf ein anderes Schild als die Lage
                if (anDerLesung.isNotEmpty() && anDerLesung.none { it in anDerLage }) return emptyList()
            }
            val eigene = (anDerLage + anDerLesung).toSet()
            if (eigene.isEmpty()) return emptyList()
            fremd = treffer.filter { it !in eigene }
        }
        return fremd.map { t ->
            val rx = (t.x2 - t.x1) * 0.15f; val ry = (t.y2 - t.y1) * 0.35f
            RectF((t.x1 - rx).coerceAtLeast(0f), (t.y1 - ry).coerceAtLeast(0f),
                (t.x2 + rx).coerceAtMost(w.toFloat()), (t.y2 + ry).coerceAtMost(h.toFloat()))
        }
    }

    /** Flaechen ins Bild malen - wie der Editor. Gibt ein (ggf. neues) veraenderbares Bild zurueck */
    fun verpixle(b: Bitmap, flaechen: List<RectF>): Bitmap {
        if (flaechen.isEmpty()) return b
        val ziel = if (b.isMutable) b else b.copy(Bitmap.Config.ARGB_8888, true).also { b.recycle() }
        val leinwand = android.graphics.Canvas(ziel)
        for (f in flaechen) SchwaerzenView.male(leinwand, ziel, false, f, f, beimBearbeiten = false)
        return ziel
    }
}
