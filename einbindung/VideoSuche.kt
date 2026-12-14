package com.rossband.falschparkermelder

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Videosuche (1.334): ein Video automatisch nach Kennzeichen durchsuchen.
 *
 * Ablauf wie im Test am 8.12.2026:
 *  1. Fuenf Frames je Sekunde (Hardware-Decoder, ein Durchlauf).
 *  2. Je Frame Kennzeichen suchen - im ganzen Bild und in beiden Haelften,
 *     damit auch kleine, ferne Schilder gefunden werden - und lesen.
 *  3. Gleiche Lesungen aus aufeinanderfolgenden Frames ergeben ein Fahrzeug.
 *  4. Je Fahrzeug das Bild, in dem das Schild moeglichst gross und noch
 *     scharf ist (das groesste ist beim Vorbeifahren oft verwackelt).
 *  5. Ausschnitt um das Kennzeichen: 8-fache Schildbreite, 4:3, das Schild
 *     etwas unter der Mitte - oben mehr Fahrzeug und Umgebung.
 *
 * Unlesbare Treffer neben einem Fahrzeug gehoeren zu ihm (ferne oder
 * randnahe Schilder). Bleiben unlesbare Treffer ueber mindestens drei
 * Frames uebrig, sind sie eine "offene Stelle" - fuer den Pruef-Durchlauf.
 */
object VideoSuche {

    const val PRO_SEKUNDE = 5.0
    const val AUSSCHNITT_FAKTOR = 8.0

    /** Ein Treffer in einem Frame */
    class Fund(
        val ms: Double, val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val guete: Float, val text: String, val sicher: Float, val schaerfe: Double,
        var vorschau: String? = null
    ) {
        val breite get() = x2 - x1
        val mitteX get() = (x1 + x2) / 2
        val mitteY get() = (y1 + y2) / 2
    }

    /** Ein Fahrzeug: Kennzeichen, Zeitraum, gewaehltes Bild */
    class Fahrzeug(
        var kz: String,
        var sicher: Boolean,
        val vonMs: Double,
        val bisMs: Double,
        val fotoMs: Double,
        val box: FloatArray,          // x1, y1, x2, y2 im Frame
        val seite: Int,               // -1 links, 0 Mitte, 1 rechts
        val vorschau: String?,
        var gewaehlt: Boolean = true,
        /** Rahmen ueber die Zeit - fuer den Pruef-Durchlauf: ms, x1, y1, x2, y2 */
        val spur: List<FloatArray> = emptyList(),
        /** 1.351: Schild erkannt, aber nicht lesbar (frueher "offene Stelle") - kz leer */
        val unlesbar: Boolean = false,
        /** 1.351: unlesbare Stelle aktiv verworfen - auch fuer den Pruef-Durchlauf */
        var verworfen: Boolean = false,
        /** 1.354: korrekt geparkt - kommt nicht in die Mappe */
        var korrekt: Boolean = false,
        /** 1.356: schon in die Mappe uebernommen - kommt nicht noch einmal mit */
        var inMappe: Boolean = false,
        /**
         * 1.360: Lage des Schilds auf dem gewaehlten Bild, vom Kennzeichen-Finder
         * gesucht (x1, y1, x2, y2 im Frame). Der Ausschnitt bleibt um [box]
         * gebildet - [schild] sagt nur, wo darin das Kennzeichen steht.
         */
        var schild: FloatArray? = null,
        /** 1.363: abweichende zweite Lesung (Texterkennung mit Lueckenregeln) - Vorschlag in "Bild wählen" */
        var zweitLesung: String? = null,
        /**
         * 1.372: Rohlesung, wenn die Deutung als deutsches Kennzeichen ein
         * Zeichen streichen musste (auslaendisch "AADU027" -> "AA UO 27") -
         * Vorschlag in "Bild wählen"
         */
        var roh: String? = null
    ) {
        /**
         * Darf in die Mappe: Kennzeichen da und bestaetigt (sicher), nicht
         * aussortiert, noch nicht uebernommen. 1.356: ohne Haekchen - was nicht
         * soll, ist "korrekt geparkt" oder verworfen.
         */
        val uebernehmbar get() = !inMappe && kz.isNotBlank() && !verworfen && !korrekt && !unlesbar && sicher
    }

    class Ergebnis(
        val video: String,
        /** Rechenzeit der Suche in Sekunden (1.335) - zum Abstimmen */
        var rechenSek: Int = 0,
        val dauerMs: Long,
        val bildW: Int,
        val bildH: Int,
        val fahrzeuge: MutableList<Fahrzeug>,
        var offen: List<List<FloatArray>>
    ) {
        /** 1.341: durchsuchte Bilder und Treffer - fuer das Protokoll */
        var bilder = 0
        var treffer = 0
        /** NNAPI, XNNPACK oder CPU (1.346) */
        var rechenweg = ""
        /** 1.354: ausgelassene Zeit (Abschnitte mit korrektem Parken) */
        var ausgelassenMs = 0.0
        /** 1.355: Zahl der ausgelassenen Stuecke - fuer die Kopfzeile der Fundliste */
        var auslassZahl = 0
        /** 1.355: Suche endete hier (zu langes Video), sonst null */
        var endeMs: Double? = null
        /** 1.356: die ausgelassenen Zeitraeume selbst - fuer den Pruef-Durchlauf */
        var auslass: List<Abschnitte.Auslass> = emptyList()
    }

    class Stand(val fertigMs: Double, val dauerMs: Long, val fahrzeuge: Int)

    /** Laufender Stand, null wenn keine Suche laeuft */
    val stand = MutableStateFlow<Stand?>(null)
    /** 1.363: Zweite Lesung laeuft - i von n, sonst null */
    val nachlesen = MutableStateFlow<Pair<Int, Int>?>(null)

    /** Letztes Ergebnis (zum aktuellen Video) */
    val ergebnis = MutableStateFlow<Ergebnis?>(null)
    @Volatile var abbrechen = false
    /** Beginn der laufenden Suche (beide Versuche) - fuer die mitlaufende Zeit (1.352) */
    @Volatile var beginnMs = 0L

    /** Der Faden, auf dem die Suche rechnet - fuer das Protokoll, wenn sie steht */
    @Volatile var suchFaden: Thread? = null

    // ------------------------------------------------------------ Ausschnitt

    /**
     * Ausschnitt um ein Kennzeichen: [faktor]-fache Schildbreite, 4:3, das
     * Schild bei 58 % der Hoehe, ins Bild geschoben. Liefert links, oben,
     * Breite, Hoehe.
     */
    fun ausschnitt(x1: Float, y1: Float, x2: Float, y2: Float, w: Int, h: Int,
                   faktor: Double = AUSSCHNITT_FAKTOR): IntArray {
        val pw = (x2 - x1).coerceAtLeast(1f)
        var cw = minOf(w.toDouble(), pw * faktor)
        var ch = cw * 3 / 4
        if (ch > h) { ch = h.toDouble(); cw = ch * 4 / 3 }
        val cx = (x1 + x2) / 2.0
        val cy = (y1 + y2) / 2.0
        val l = (cx - cw / 2).coerceIn(0.0, (w - cw).coerceAtLeast(0.0))
        val t = (cy - ch * 0.58).coerceIn(0.0, (h - ch).coerceAtLeast(0.0))
        return intArrayOf(l.toInt(), t.toInt(), cw.toInt().coerceAtMost(w - l.toInt()), ch.toInt().coerceAtMost(h - t.toInt()))
    }

    /** Vorschau eines Ausschnitts direkt aus dem NV21-Bild (640 breit) */
    private fun vorschauAus(nv21: ByteArray, w: Int, h: Int, f: Fund, ziel: File) {
        val a = ausschnitt(f.x1, f.y1, f.x2, f.y2, w, h)
        // 1.346: in voller Aufloesung (hoechstens 1920 breit) - die Uebernahme
        // nimmt dieses Bild direkt, statt jedes Fahrzeug neu aus dem Video zu
        // holen (das dauerte je Fahrzeug Sekunden). Kleine Fundliste-Bilder
        // macht die Liste selbst beim Laden.
        val ow = minOf(a[2], VOLL_MAX).coerceAtLeast(1)
        val oh = (ow.toLong() * a[3] / a[2].coerceAtLeast(1)).toInt().coerceAtLeast(1)
        val px = IntArray(ow * oh)
        for (y in 0 until oh) {
            val sy = (a[1] + (y + 0.5) * a[3] / oh).toInt().coerceIn(0, h - 1)
            for (x in 0 until ow) {
                val sx = (a[0] + (x + 0.5) * a[2] / ow).toInt().coerceIn(0, w - 1)
                val hell = ((nv21[sy * w + sx].toInt() and 0xff) - 16).coerceAtLeast(0)
                val uv = w * h + (sy shr 1) * w + (sx and 1.inv())
                val v = (nv21[uv].toInt() and 0xff) - 128
                val u = (nv21[uv + 1].toInt() and 0xff) - 128
                val yy = 1192 * hell
                val r = (yy + 1634 * v).coerceIn(0, 262143)
                val g = (yy - 833 * v - 400 * u).coerceIn(0, 262143)
                val b = (yy + 2066 * u).coerceIn(0, 262143)
                px[y * ow + x] = -0x1000000 or ((r shl 6) and 0xff0000) or ((g shr 2) and 0xff00) or (b shr 10)
            }
        }
        val bmp = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
        try { ziel.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        finally { bmp.recycle() }
    }

    // ------------------------------------------------------------ Suche

    private fun iou(a: Fund, b: KzSuche.Treffer): Float {
        val x1 = maxOf(a.x1, b.x1); val y1 = maxOf(a.y1, b.y1)
        val x2 = minOf(a.x2, b.x2); val y2 = minOf(a.y2, b.y2)
        val i = maxOf(0f, x2 - x1) * maxOf(0f, y2 - y1)
        val u = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - i
        return if (u > 0) i / u else 0f
    }

    fun ordner(ctx: Context) = File(ctx.cacheDir, "videosuche").apply { mkdirs() }

    /** Hoechstbreite der Ausschnitte in voller Aufloesung (1.346) */
    const val VOLL_MAX = 1920

    /** Ist die Datei ein Ausschnitt in voller Aufloesung (ab 1.346), nicht die alte 640er-Vorschau? */
    fun istVoll(pfad: String?): Boolean {
        if (pfad == null) return false
        // Am Namen erkennbar (kand_v: aus der Suche, kand_s: bildweise gewaehlt) -
        // die Breite allein taugt nicht, ferne Schilder in 1080p ergeben kleine Ausschnitte
        val n = File(pfad).name
        return (n.startsWith("kand_v") || n.startsWith("kand_s")) && File(pfad).exists()
    }

    /**
     * 1.347: Rahmen des Kennzeichens zur Zeit [ms] - aus der Spur der Suche
     * (5 Bilder je Sekunde) dazwischen gerechnet, ausserhalb fortgeschrieben.
     * Ohne Spur der feste Rahmen.
     */
    fun rahmenZu(f: Fahrzeug, ms: Double): FloatArray {
        val sp = f.spur.filter { it.size >= 5 }.sortedBy { it[0] }
        if (sp.isEmpty()) return f.box
        if (sp.size == 1) return floatArrayOf(sp[0][1], sp[0][2], sp[0][3], sp[0][4])
        // Die zwei naechsten Punkte (zum Fortschreiben die beiden am Rand)
        val i = sp.indexOfFirst { it[0] >= ms }
        val (a, b) = when (i) {
            -1 -> Pair(sp[sp.size - 2], sp[sp.size - 1])
            0 -> Pair(sp[0], sp[1])
            else -> Pair(sp[i - 1], sp[i])
        }
        val dt = (b[0] - a[0]).toDouble()
        val t = if (dt > 0) ((ms - a[0]) / dt) else 0.0
        return FloatArray(4) { k -> (a[k + 1] + (b[k + 1] - a[k + 1]) * t).toFloat() }
    }

    /**
     * Das ganze Video durchsuchen. Laeuft lange - aus dem Dienst heraus,
     * nicht auf dem Hauptfaden.
     */
    /**
     * @param mitXnnpack schneller ARM-Rechenweg (aus: einfacher CPU-Weg)
     * @param softwareDecoder Software- statt Hardware-Decoder
     */
    fun suche(ctx: Context, video: Uri, meta: VideoMeta,
              mitXnnpack: Boolean = true, softwareDecoder: Boolean = false,
              auslassen: List<Abschnitte.Auslass> = emptyList(), endeMs: Double? = null): Ergebnis {
        abbrechen = false
        val beginn = System.currentTimeMillis()
        val dir = ordner(ctx)
        dir.listFiles()?.forEach { if (it.name.startsWith("kand_")) it.delete() }
        // 1.335: Vorschauen je Lesung begrenzen - sonst sammeln sich bei langen
        // Videos hunderte MB im Zwischenspeicher. Behalten werden die vier
        // besten (gross und noch scharf), aus ihnen waehlt die Auswertung.
        val kandidaten = HashMap<String, MutableList<Fund>>()
        val maxScharf = HashMap<String, Double>()
        fun wert(f: Fund): Double {
            val m = maxScharf[f.text] ?: f.schaerfe
            return f.breite * minOf(1.0, if (m > 0) f.schaerfe / (0.5 * m) else 1.0)
        }
        val zaehler = Zaehler()
        val funde = ArrayList<Fund>()
        var bildW = 0
        var bildH = 0
        var nr = 0
        // 1.355: Endet die Suche vorher, laeuft der Fortschritt bis dorthin
        val suchDauer = endeMs?.toLong()?.coerceIn(1L, meta.durationMs) ?: meta.durationMs
        stand.value = Stand(0.0, suchDauer, 0)
        var bilder = 0
        var trefferZahl = 0
        var rechenweg = ""
        KzSuche(ctx, mitXnnpack).use { kz ->
            rechenweg = kz.weg
            val fx = FrameExtractor(ctx)
            fx.softwareDecoder = softwareDecoder
            // 1.345: Entpacken und Suchen gleichzeitig. Der Decoder legt jedes
            // gewuenschte Bild in eine kurze Warteschlange (hoechstens zwei -
            // je 17 MB bei 4K) und entpackt schon die folgenden, waehrend ein
            // eigener Faden sucht. Vorher wartete der Decoder auf jede Suche.
            class Bild(val nv21: ByteArray, val w: Int, val h: Int, val posMs: Double)
            val schlange = java.util.concurrent.ArrayBlockingQueue<Bild>(2)
            val ende = Bild(ByteArray(0), 0, 0, -1.0)
            var fehlerImSucher: Throwable? = null
            fun verarbeite(nv21: ByteArray, w: Int, h: Int, posMs: Double) {
                bildW = w; bildH = h
                // 1.354: Abschnitte mit korrektem Parken - die linke oder rechte
                // Bildhaelfte (oder beide) gar nicht erst durchsuchen
                val aus = auslassen.firstOrNull { posMs >= it.vonMs && posMs < it.bisMs }
                val ohneLinks = aus?.links == true
                val ohneRechts = aus?.rechts == true
                if (ohneLinks && ohneRechts) {
                    stand.value = Stand(posMs, suchDauer, zaehler.anzahl())
                    return
                }
                // Ueberlappung der Haelften: ein nahes Schild in der Mitte liegt ganz in einer
                val ueber = (320.0 * w / 2880).toInt()
                val treffer = ArrayList<KzSuche.Treffer>()
                fun dazu(l: List<KzSuche.Treffer>) {
                    for (t in l) {
                        if (treffer.any { o ->
                                val x1 = maxOf(o.x1, t.x1); val y1 = maxOf(o.y1, t.y1)
                                val x2 = minOf(o.x2, t.x2); val y2 = minOf(o.y2, t.y2)
                                val i = maxOf(0f, x2 - x1) * maxOf(0f, y2 - y1)
                                val u = (o.x2 - o.x1) * (o.y2 - o.y1) + (t.x2 - t.x1) * (t.y2 - t.y1) - i
                                u > 0 && i / u > 0.3f
                            }) continue
                        treffer.add(t)
                    }
                }
                // 1.335: nur noch die beiden Haelften (mit Ueberlappung) - sie
                // finden auch die grossen nahen Schilder, das ganze Bild dazu
                // kostete ein Drittel mehr Rechenzeit ohne Gewinn
                bilder++
                if (!ohneLinks) dazu(kz.finde(nv21, w, h, 0, 0, w / 2 + ueber, h))
                if (!ohneRechts) dazu(kz.finde(nv21, w, h, w / 2 - ueber, 0, w - (w / 2 - ueber), h))
                // Ein Schild in der Ueberlappung gehoert zur ausgelassenen Seite
                if (ohneLinks) treffer.removeAll { (it.x1 + it.x2) / 2 < w / 2 }
                if (ohneRechts) treffer.removeAll { (it.x1 + it.x2) / 2 >= w / 2 }
                trefferZahl += treffer.size
                for (t in treffer) {
                    val l = kz.lies(nv21, w, h, t)
                    val f = Fund(posMs, t.x1, t.y1, t.x2, t.y2, t.guete, l.text.trim('_'), l.sicherheit,
                        kz.schaerfe(nv21, w, h, t))
                    // Vorschau nur fuer gut gelesene - aus ihnen wird das Foto gewaehlt
                    if (f.sicher >= 0.9f && f.text.length >= 4) {
                        maxScharf[f.text] = maxOf(maxScharf[f.text] ?: 0.0, f.schaerfe)
                        val liste = kandidaten.getOrPut(f.text) { ArrayList() }
                        val schwaechster = liste.minByOrNull { wert(it) }
                        if (liste.size < 4 || (schwaechster != null && wert(f) > wert(schwaechster))) {
                            val datei = File(dir, "kand_v${nr++}.jpg")
                            try { vorschauAus(nv21, w, h, f, datei); f.vorschau = datei.path } catch (_: Exception) {}
                            liste.add(f)
                            if (liste.size > 4 && schwaechster != null) {
                                liste.remove(schwaechster)
                                schwaechster.vorschau?.let { File(it).delete() }
                                schwaechster.vorschau = null
                            }
                        }
                    }
                    funde.add(f)
                    zaehler.dazu(f)
                }
                stand.value = Stand(posMs, suchDauer, zaehler.anzahl())
            }
            val sucher = Thread({
                try {
                    while (true) {
                        val b = schlange.take()
                        if (b === ende) break
                        if (abbrechen) continue
                        verarbeite(b.nv21, b.w, b.h, b.posMs)
                    }
                } catch (t: Throwable) { fehlerImSucher = t }
            }, "Videosuche-Sucher")
            sucher.priority = Thread.NORM_PRIORITY
            suchFaden = sucher
            sucher.start()
            try {
                fx.durchlaufe(video, meta, PRO_SEKUNDE) { nv21, w, h, posMs ->
                    // 1.355: Ende gesetzt - der Rest des Videos wird gar nicht erst entpackt
                    if (endeMs != null && posMs > endeMs) return@durchlaufe false
                    val b = Bild(nv21, w, h, posMs)
                    // Warten, bis Platz ist - aber nicht ewig, falls der Sucher
                    // ausgestiegen ist
                    while (!abbrechen && fehlerImSucher == null && sucher.isAlive &&
                        !schlange.offer(b, 200, java.util.concurrent.TimeUnit.MILLISECONDS)) { }
                    !abbrechen && fehlerImSucher == null && sucher.isAlive
                }
            } finally {
                // Sucher zu Ende rechnen lassen (bei Abbruch ueberspringt er den Rest)
                while (sucher.isAlive && !schlange.offer(ende, 200, java.util.concurrent.TimeUnit.MILLISECONDS)) { }
                sucher.join()
            }
            fehlerImSucher?.let { throw it }
        }
        // 1.341: Kein einziges Bild durchsucht heisst nicht "nichts gefunden",
        // sondern der Decoder hat versagt - Fehler, damit der Rueckfallweg greift
        if (bilder == 0 && !abbrechen)
            throw IllegalStateException("Der Decoder hat kein einziges Bild geliefert")
        val e = auswerten(funde, bildW, bildH, video.toString(), meta.durationMs)
        e.bilder = bilder
        e.treffer = trefferZahl
        e.rechenweg = rechenweg
        e.rechenSek = ((System.currentTimeMillis() - beginn) / 1000).toInt()
        e.ausgelassenMs = auslassen.sumOf { (minOf(it.bisMs, suchDauer.toDouble()) - maxOf(0.0, it.vonMs)).coerceAtLeast(0.0) }
        e.auslassZahl = Abschnitte.zahl(auslassen.filter { it.vonMs < suchDauer })
        e.auslass = auslassen.filter { it.vonMs < suchDauer }
        e.endeMs = if (suchDauer < meta.durationMs) suchDauer.toDouble() else null
        offenEinreihen(e)
        // Nicht gewaehlte Vorschauen weg
        val behalten = e.fahrzeuge.mapNotNull { it.vorschau }.toSet()
        dir.listFiles()?.forEach { if (it.name.startsWith("kand_") && it.path !in behalten) it.delete() }
        return e
    }

    // ------------------------------------------------------------ Auswertung

    fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var vorher = d[0]; d[0] = i
            for (j in 1..b.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, vorher + if (a[i - 1] == b[j - 1]) 0 else 1)
                vorher = t
            }
        }
        return d[b.length]
    }

    /**
     * Laufende Zaehlung der Fahrzeuge fuer die Anzeige (1.335): dieselbe
     * Regel wie [spuren], aber Fund fuer Fund - vorher wurde alle paar Funde
     * alles neu gerechnet, das wuchs quadratisch mit der Videolaenge.
     */
    private class Zaehler {
        private val offen = ArrayList<MutableList<Fund>>()
        private var fertig = 0
        fun dazu(x: Fund) {
            if (x.guete < 0.3f || x.text.length < 4 || x.sicher < 0.6f) return
            // Abgeschlossene Spuren (ueber 1,2 s alt) zaehlen und vergessen
            val iter = offen.iterator()
            while (iter.hasNext()) {
                val s = iter.next()
                if (x.ms - s.last().ms > 1200) { if (s.size >= 3) fertig++; iter.remove() }
            }
            val ziel = offen.firstOrNull { s ->
                s.last().ms != x.ms && s.takeLast(3).minOf { VideoSuche.lev(x.text, it.text) } <= 2
            }
            if (ziel != null) ziel.add(x) else offen.add(mutableListOf(x))
        }
        fun anzahl() = fertig + offen.count { it.size >= 3 }
    }

    /** Lesbare Treffer zu Spuren (Fahrzeugen) zusammenfassen */
    private fun spuren(alle: List<Fund>): List<MutableList<Fund>> {
        val gut = alle.filter { it.guete >= 0.3f && it.text.length >= 4 && it.sicher >= 0.6f }.sortedBy { it.ms }
        val sp = ArrayList<MutableList<Fund>>()
        for (x in gut) {
            var ziel: MutableList<Fund>? = null
            for (s in sp) {
                val l = s.last()
                if (x.ms - l.ms > 1200 || l.ms == x.ms) continue
                if (s.takeLast(3).minOf { lev(x.text, it.text) } <= 2) { ziel = s; break }
            }
            if (ziel != null) ziel.add(x) else sp.add(mutableListOf(x))
        }
        return sp.filter { it.size >= 3 }
    }

    private fun auswerten(alle: List<Fund>, w: Int, h: Int, video: String, dauer: Long): Ergebnis {
        val sp = spuren(alle)
        val inSpur = HashSet<Fund>().apply { sp.forEach { addAll(it) } }
        // Spuren um unlesbare Treffer ergaenzen (fern, am Rand)
        val punkte = sp.map { s -> s.map { floatArrayOf(it.ms.toFloat(), it.x1, it.y1, it.x2, it.y2) }.toMutableList() }
        val rest = alle.filter { it !in inSpur && it.guete >= 0.25f }.toMutableList()
        var geaendert = true
        while (geaendert) {
            geaendert = false
            val iter = rest.iterator()
            while (iter.hasNext()) {
                val x = iter.next()
                var zu = -1
                for ((k, p) in punkte.withIndex()) {
                    val naechst = p.minByOrNull { q -> kotlin.math.abs(q[0] - x.ms.toFloat()) } ?: continue
                    if (kotlin.math.abs(naechst[0] - x.ms.toFloat()) > 610f || naechst[0] == x.ms.toFloat()) continue
                    val bw = naechst[3] - naechst[1]
                    val dx = kotlin.math.abs((naechst[1] + naechst[3]) / 2 - x.mitteX)
                    val dy = kotlin.math.abs((naechst[2] + naechst[4]) / 2 - x.mitteY)
                    if (dx < maxOf(2.5f * bw, 120f * w / 2880) && dy < maxOf(1.5f * bw, 80f * w / 2880)) { zu = k; break }
                }
                if (zu >= 0) {
                    punkte[zu].add(floatArrayOf(x.ms.toFloat(), x.x1, x.y1, x.x2, x.y2))
                    iter.remove(); geaendert = true
                }
            }
        }
        // Uebrige unlesbare ueber mindestens drei Frames: offene Stellen
        val gruppen = ArrayList<MutableList<Fund>>()
        for (x in rest.sortedBy { it.ms }) {
            val g = gruppen.firstOrNull { gg ->
                val l = gg.last()
                val bw = l.breite
                x.ms - l.ms in 1.0..610.0 &&
                    kotlin.math.abs(l.mitteX - x.mitteX) < maxOf(2.5f * bw, 120f * w / 2880) &&
                    kotlin.math.abs(l.mitteY - x.mitteY) < maxOf(1.5f * bw, 80f * w / 2880)
            }
            if (g != null) g.add(x) else gruppen.add(mutableListOf(x))
        }
        val offen = gruppen.filter { it.size >= 3 }.map { g -> g.map { floatArrayOf(it.ms.toFloat(), it.x1, it.y1, it.x2, it.y2) } }

        val fahrzeuge = ArrayList<Fahrzeug>()
        for ((k, s) in sp.withIndex()) {
            // Lesung: gewichtete Abstimmung, gueltige Kennzeichen zaehlen mehr
            val stimmen = HashMap<String, Float>()
            for (x in s) {
                val gueltig = Kennzeichen.ausTexterkennung(x.text) != null
                stimmen[x.text] = (stimmen[x.text] ?: 0f) + x.sicher * (1 + x.text.length / 10f) * (if (gueltig) 1.5f else 1f)
            }
            var lesung = stimmen.maxByOrNull { it.value }!!.key
            // Eine Stelle laenger und sonst gleich ("MRR358" / "MRR3584"): die
            // laengere, wenn sie wenigstens halb so viele Stimmen hat - sonst
            // gewinnt ein haeufig verschlucktes letztes Zeichen
            val laenger = stimmen.entries.filter {
                it.key.length == lesung.length + 1 && (it.key.startsWith(lesung) || it.key.endsWith(lesung)) &&
                    it.value >= 0.5f * stimmen[lesung]!!
            }.maxByOrNull { it.value }
            if (laenger != null) lesung = laenger.key
            val format = Kennzeichen.ausTexterkennung(lesung)
            val treffer = s.count { it.text == lesung }
            // 1.362: mehrdeutig teilbar (ND HQ / NDH Q) - immer pruefen lassen
            // 1.372: musste die Deutung ein Zeichen streichen, nie sicher (auslaendische Schilder)
            val umgedeutet = format != null && Kennzeichen.umgedeutet(lesung, format)
            val sicher = format != null && treffer >= 2 && s.filter { it.text == lesung }.maxOf { it.sicher } >= 0.95f &&
                !Kennzeichen.mehrdeutig(lesung) && !umgedeutet

            // Foto: moeglichst grosses Schild unter den noch scharfen, gut gelesenen
            val maxScharf = s.maxOf { it.schaerfe }
            val kand = s.filter { it.schaerfe >= 0.5 * maxScharf && it.sicher >= 0.9f && it.vorschau != null }
                .ifEmpty { s.filter { it.vorschau != null } }.ifEmpty { s }
            val wahl = kand.maxByOrNull { it.breite }!!
            val seite = when {
                wahl.mitteX < w * 0.4f -> -1
                wahl.mitteX > w * 0.6f -> 1
                else -> 0
            }
            fahrzeuge.add(Fahrzeug(
                kz = format ?: lesung,
                sicher = sicher,
                vonMs = punkte[k].minOf { it[0].toDouble() },
                bisMs = punkte[k].maxOf { it[0].toDouble() },
                fotoMs = wahl.ms,
                box = floatArrayOf(wahl.x1, wahl.y1, wahl.x2, wahl.y2),
                seite = seite,
                vorschau = wahl.vorschau,
                spur = punkte[k].sortedBy { it[0] },
                roh = if (umgedeutet) lesung else null
            ))
        }
        // Gleiches Kennzeichen in einer Fahrt (Hin- und Rueckweg): ein Eintrag
        // reicht in der Liste nicht - beide Fotos sind fuer die Dauer wichtig.
        // Sie bleiben getrennt; die Mappe legt sie ueber das Kennzeichen zusammen.
        return Ergebnis(video, 0, dauer, w, h, fahrzeuge.sortedBy { it.vonMs }.toMutableList(), offen)
    }

    // ------------------------------------------------------------ Zweite Lesung

    /** Vergleich ohne Luecken und Umlaute - das Lesenetz der Suche kennt beides nicht */
    fun gleichGelesen(a: String, b: String): Boolean {
        fun n(t: String) = Kennzeichen.schluessel(t).replace('Ä', 'A').replace('Ö', 'O').replace('Ü', 'U')
        return n(a) == n(b)
    }

    /**
     * 1.363: Jedes gefundene Fahrzeug ein zweites Mal lesen - mit der
     * Texterkennung des Video-zu-weg.li-Wegs auf dem gewaehlten Foto. Sie sieht
     * Luecken, Plaketten und Umlaute (TÖL A 382 statt TO LA 382), das schnelle
     * Lesenetz der Suche nicht. Stimmen beide ueberein, gilt die Aufteilung der
     * Texterkennung und das Kennzeichen als bestaetigt; widersprechen sie sich,
     * kommt es auf "prüfen" und die zweite Lesung wird als Vorschlag gemerkt.
     */
    suspend fun zweitLesung(e: Ergebnis, fortschritt: (Int, Int) -> Unit) {
        val leser = KzLeser()
        val liste = e.fahrzeuge.filter { !it.unlesbar && it.kz.isNotBlank() && it.vorschau != null }
        for ((i, f) in liste.withIndex()) {
            if (abbrechen) return
            fortschritt(i + 1, liste.size)
            val pfad = f.vorschau ?: continue
            val bmp = try {
                val masse = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(pfad, masse)
                var teiler = 1
                while (masse.outWidth / (teiler * 2) >= 1280) teiler *= 2
                android.graphics.BitmapFactory.decodeFile(pfad,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = teiler })
            } catch (_: Throwable) { null } ?: continue
            val zweit = try { leser.erkenneKennzeichen(bmp) } catch (_: Throwable) { null } finally { bmp.recycle() }
            if (zweit.isNullOrBlank()) continue
            if (gleichGelesen(zweit, f.kz)) {
                f.kz = zweit
                // 1.372: Musste die Deutung ein Zeichen streichen, bleibt es beim Pruefen
                f.sicher = f.roh == null
                f.zweitLesung = null
            } else {
                f.sicher = false
                f.zweitLesung = zweit
            }
        }
    }

    // ------------------------------------------------------------ Ablage

    private fun datei(ctx: Context) = File(ctx.filesDir, "videosuche.json")

    fun speichere(ctx: Context, e: Ergebnis) {
        fun spur(l: List<FloatArray>) = JSONArray().apply { l.forEach { p -> put(JSONArray().apply { p.forEach { v -> put(v.toDouble()) } }) } }
        val o = JSONObject()
            .put("video", e.video).put("rechen", e.rechenSek).put("dauer", e.dauerMs).put("w", e.bildW).put("h", e.bildH)
            .put("fahrzeuge", JSONArray().apply {
                e.fahrzeuge.forEach { f ->
                    put(JSONObject().put("kz", f.kz).put("sicher", f.sicher).put("von", f.vonMs).put("bis", f.bisMs)
                        .put("foto", f.fotoMs).put("box", spur(listOf(f.box)).getJSONArray(0)).put("seite", f.seite)
                        .put("vorschau", f.vorschau ?: "").put("gewaehlt", f.gewaehlt).put("spur", spur(f.spur))
                        .put("unlesbar", f.unlesbar).put("verworfen", f.verworfen).put("korrekt", f.korrekt)
                        .put("inMappe", f.inMappe)
                        .apply { f.schild?.let { put("schild", spur(listOf(it)).getJSONArray(0)) } }
                        .apply { f.zweitLesung?.let { put("zweit", it) } }
                        .apply { f.roh?.let { put("roh", it) } })
                }
            })
            .put("offen", JSONArray().apply { e.offen.forEach { put(spur(it)) } })
            .put("ausgelassen", e.ausgelassenMs).put("auslassZahl", e.auslassZahl)
            .put("auslass", JSONArray().apply { e.auslass.forEach { a ->
                put(JSONObject().put("von", a.vonMs).put("bis", a.bisMs).put("l", a.links).put("r", a.rechts).put("name", a.name).put("id", a.id)) } })
            .apply { e.endeMs?.let { put("ende", it) } }
        try { datei(ctx).writeText(o.toString()) } catch (_: Exception) {}
        ergebnis.value = e
    }

    /**
     * 1.351: Unlesbare Stellen als Eintraege der Fundliste (unlesbar, ohne
     * Kennzeichen, nicht gewaehlt) - in Zeitfolge zwischen die gelesenen.
     * Foto-Zeit ist das Bild mit dem breitesten Schild.
     */
    fun offenEinreihen(e: Ergebnis): Boolean {
        if (e.offen.isEmpty()) return false
        for (sp in e.offen) {
            val p = sp.filter { it.size >= 5 }.sortedBy { it[0] }
            if (p.isEmpty()) continue
            val breit = p.maxByOrNull { it[3] - it[1] }!!
            val mitte = (breit[1] + breit[3]) / 2f / e.bildW.coerceAtLeast(1)
            val seite = if (mitte < 0.4f) -1 else if (mitte > 0.6f) 1 else 0
            e.fahrzeuge.add(Fahrzeug("", false, p.first()[0].toDouble(), p.last()[0].toDouble(),
                breit[0].toDouble(), floatArrayOf(breit[1], breit[2], breit[3], breit[4]), seite,
                null, false, p, unlesbar = true))
        }
        e.fahrzeuge.sortBy { it.vonMs }
        e.offen = emptyList()
        return true
    }

    /** Gespeichertes Ergebnis - nur, wenn es zu diesem Video gehoert */
    fun lade(ctx: Context, video: Uri?): Ergebnis? {
        if (video == null) return null
        ergebnis.value?.let { if (it.video == video.toString()) return it }
        return try {
            val o = JSONObject(datei(ctx).readText())
            if (o.optString("video") != video.toString()) return null
            fun arr(a: JSONArray) = FloatArray(a.length()) { a.optDouble(it).toFloat() }
            fun spur(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { arr(a.getJSONArray(it)) }
            val fz = o.getJSONArray("fahrzeuge")
            val liste = (0 until fz.length()).map { i ->
                val f = fz.getJSONObject(i)
                Fahrzeug(f.getString("kz"), f.optBoolean("sicher"), f.optDouble("von"), f.optDouble("bis"),
                    f.optDouble("foto"), arr(f.getJSONArray("box")), f.optInt("seite"),
                    f.optString("vorschau").ifBlank { null }, f.optBoolean("gewaehlt", true), spur(f.optJSONArray("spur")),
                    f.optBoolean("unlesbar"), f.optBoolean("verworfen"), f.optBoolean("korrekt"),
                    // Aeltere Ergebnisse (ohne Feld): uebernommen ist, was keinen Haken mehr
                    // hat UND dessen Kennzeichen in der Mappe liegt (1.357) - ein von Hand
                    // entfernter Haken allein heisst noch nicht "in der Mappe"
                    if (f.has("inMappe")) f.optBoolean("inMappe")
                    else !f.optBoolean("gewaehlt", true) && !f.optBoolean("unlesbar") &&
                        f.optString("kz").isNotBlank() && Mappe.eintraege.any { m ->
                            m.kennzeichen?.let { Kennzeichen.schluessel(it) } == Kennzeichen.schluessel(f.optString("kz")) },
                    f.optJSONArray("schild")?.let { arr(it) },
                    f.optString("zweit").ifBlank { null },
                    f.optString("roh").ifBlank { null })
            }.toMutableList()
            // 1.357: Im Pruef-Durchlauf nachgetragen, aber nie bestaetigt (App
            // dazwischen beendet): ohne Kennzeichen und nicht unlesbar - weg damit
            liste.removeAll { it.kz.isBlank() && !it.unlesbar }
            // 1.362: "korrekt geparkt" gibt es nicht mehr eigens - zaehlt als verworfen
            liste.forEach { if (it.korrekt) { it.korrekt = false; it.verworfen = true } }
            val off = o.optJSONArray("offen")
            val e = Ergebnis(o.getString("video"), o.optInt("rechen"), o.optLong("dauer"), o.optInt("w"), o.optInt("h"), liste,
                if (off == null) emptyList() else (0 until off.length()).map { spur(off.getJSONArray(it)) })
            e.ausgelassenMs = o.optDouble("ausgelassen", 0.0)
            e.auslassZahl = o.optInt("auslassZahl")
            e.endeMs = if (o.has("ende")) o.optDouble("ende") else null
            e.auslass = o.optJSONArray("auslass")?.let { a -> (0 until a.length()).map { k ->
                val x = a.getJSONObject(k)
                Abschnitte.Auslass(x.optDouble("von"), x.optDouble("bis"), x.optBoolean("l"), x.optBoolean("r"), x.optString("name"), x.optLong("id"))
            } } ?: emptyList()
            ergebnis.value = e
            // Aeltere Ergebnisse: offene Stellen einmalig einreihen
            if (offenEinreihen(e)) speichere(ctx, e)
            e
        } catch (_: Exception) { null }
    }
}
