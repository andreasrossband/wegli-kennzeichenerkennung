package com.rossband.falschparkermelder

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Kennzeichen aus Fotos lesen - fuer Meldebildschirm (Zuschnitt, Mappe) und
 * Haenger-Weg. Vorher steckte alles im Meldebildschirm; der Haenger braucht
 * dieselbe Erkennung an zwei Stellen (Fotoansicht und Kennzeichen-Fenster).
 *
 * Haelt den Stand der letzten Lesung (Rohtext, Einigkeit der beiden
 * Durchgaenge) - deshalb je Bildschirm ein eigener Leser.
 */
class KzLeser {

    /** Rohtext der letzten Erkennung (Zeichen, bunte markiert) - fuer die Statuszeile */
    var rohErkennung: String = ""

    /**
     * Luecken (‖) und ueberbreite Kaesten ([X]) in den Rohzeilen zeigen.
     * BEWUSST AN, AUCH IM AAB (Entscheidung 16.11.2026): Tester-Screenshots von
     * Fehllesungen zeigen so gleich, was die Plakettenregeln gesehen haben.
     * Am erkannten Kennzeichen aendert es nichts. Nicht vor dem AAB abschalten.
     */
    private val KZ_DEBUG = true


    fun beschreibeRoh(titel: String, t: com.google.mlkit.vision.text.Text?, farbe: Bitmap?): String {
        if (t == null) return "$titel: –"
        // Nur Zeilen, die wie ein Kennzeichen aussehen: 3 bis 12 Zeichen, Buchstaben
        // und Ziffern - Werbung auf dem Fahrzeug ("Photovoltaik ...") bleibt draussen.
        // Die Erkennung selbst bekommt weiterhin alles.
        val zeilen = t.textBlocks.flatMap { it.lines }.mapNotNull { z ->
            val sy = z.elements.flatMap { it.symbols }
                .filter { it.boundingBox != null && it.text.isNotBlank() }
                .sortedBy { it.boundingBox!!.left }
            val alle = sy.joinToString("") { it.text }
            if (sy.size !in 3..12 || alle.none { it.isDigit() } || alle.none { it.isLetter() }) null
            else {
                // Fehlersuche Plaketten: "‖" = erkannte Luecke (ueber 60 % der
                // mittleren Zeichenbreite), [X] = ueberbreiter Kasten (ueber 1,6-fach)
                val breiten = sy.map { it.boundingBox!!.width() }.sorted()
                val mittel = breiten[breiten.size / 2].coerceAtLeast(1)
                val sb = StringBuilder()
                sy.forEachIndexed { i, it ->
                    if (i > 0) {
                        val abstand = it.boundingBox!!.left - sy[i - 1].boundingBox!!.right
                        sb.append(if (KZ_DEBUG && abstand > mittel * 0.6) " ‖ " else " ")
                    }
                    val bunt = farbe != null && !farbe.isRecycled && try { buntAnteil(farbe, it.boundingBox!!) >= 0.07f } catch (_: Throwable) { false }
                    val breit = KZ_DEBUG && it.boundingBox!!.width() > mittel * 1.6
                    // Fehlersuche: als O/0 gelesen, aber mit Q-Schwanz
                    val q = KZ_DEBUG && farbe != null && !farbe.isRecycled && it.text in setOf("O", "0", "o") &&
                        sy.take(i).none { v -> v.text.length == 1 && v.text[0] in '1'..'9' } &&
                        sy.drop(i + 1).any { v -> v.text.length == 1 && v.text[0] in '1'..'9' } &&
                        try { hatQSchwanz(farbe, it.boundingBox!!) } catch (_: Throwable) { false }
                    // 1.296: sonst die Messwerte dahinter - "O(r7/l5)": rechts unten 7 %,
                    // links 5 % dunkel; fuer ein Q braucht es rechts ueber 10 und das 1,6-Fache
                    val qMess = if (!KZ_DEBUG || q || farbe == null || farbe.isRecycled || it.text !in setOf("O", "0", "o", "Q")) ""
                        else try { qMasse(farbe, it.boundingBox!!)?.let { m -> "(r${m[0]}/l${m[1]} e${m[2]}/${m[3]})" } ?: "" } catch (_: Throwable) { "" }
                    // 1.297: Hoehe der Zeichen vor der Nummer in Prozent der
                    // Ziffern, wenn unter 85 % - "e(h55)"
                    val zifH = sy.filter { v -> v.text.length == 1 && v.text[0].isDigit() }
                        .map { v -> v.boundingBox!!.height() }.sorted().let { l -> if (l.isEmpty()) 0 else l[l.size / 2] }
                    val vorZahl = sy.take(i + 1).none { v -> v.text.length == 1 && v.text[0] in '1'..'9' }
                    val hMess = if (!KZ_DEBUG || zifH <= 0 || !vorZahl) "" else
                        (it.boundingBox!!.height() * 100 / zifH).let { pr -> if (pr < 85) "(h$pr)" else "" }
                    val zt = (if (q) it.text + "→Q" else it.text + qMess) + hMess
                    val zeichen = if (breit) "[$zt]" else zt
                    // Bunt: unterstrichen statt "(bunt)" - Marken, rohAnzeige macht daraus den Strich
                    sb.append(if (bunt) "\u0001" + zeichen + "\u0002" else zeichen)
                }
                sb.toString()
            }
        }.take(3)
        return "$titel: " + (if (zeilen.isEmpty()) "–" else zeilen.joinToString(" | "))
    }

    /**
     * Kennzeichen aus einem Foto lesen - dieselben zwei Durchgaenge wie beim
     * Zuschneiden (ganzes Bild, dann das Schild allein ohne Plaketten), aber
     * ohne Bezug zu einem Zuschneide-Fenster. null, wenn keins gefunden wurde.
     */
    /**
     * [nameErst]/[nameNah]: wie die beiden Lesungen in der Diagnose heissen.
     * Die erste liest das ganze uebergebene Bild, die zweite nur das darin
     * gefundene Schild, vergroessert. nameNah = null: zweite Lesung ohne Zeile.
     */
    suspend fun erkenneKennzeichen(bmp: Bitmap, nameErst: String = "Ganzes Foto",
                                           nameNah: String? = "Ausschnitt"): String? {
        if (bmp.isRecycled || bmp.width <= 0) return null
        val breite = minOf(bmp.width, 1600)
        val kopie = try {
            Bitmap.createScaledBitmap(bmp, breite, (bmp.height.toLong() * breite / bmp.width).toInt().coerceAtLeast(1), true)
                .let { if (it === bmp) bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false) else it }
        } catch (_: Throwable) { return null }
        val mass = bmp.width.toFloat() / kopie.width
        val erkenner = com.google.mlkit.vision.text.TextRecognition.getClient(
            com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
        suspend fun lies(b: Bitmap): com.google.mlkit.vision.text.Text? =
            kotlinx.coroutines.suspendCancellableCoroutine { k ->
                erkenner.process(com.google.mlkit.vision.common.InputImage.fromBitmap(b, 0))
                    .addOnSuccessListener { if (k.isActive) k.resume(it) }
                    .addOnFailureListener { if (k.isActive) k.resume(null) }
            }
        rohErkennung = ""
        letzteLesungen = emptyList()
        return try {
            val erst = lies(kopie)
            rohErkennung = beschreibeRoh(nameErst, erst, kopie)
            var fund = erst?.let { kennzeichenFeld(it, kopie) }
            // Schild am EU-Band gefunden: ein Autokennzeichen, kein Versicherungskennzeichen
            var euSchild = false
            val box = fund?.first ?: erst?.let { schildFeldLose(it) }
            var r: android.graphics.Rect? = box?.let {
                android.graphics.Rect((it.left * mass).toInt(), (it.top * mass).toInt(),
                    (it.right * mass).toInt(), (it.bottom * mass).toInt())
            }
            if (r == null) {
                // Kleines, schräges Schild (1.287): im ganzen Bild liest die
                // Texterkennung es oft gar nicht als Zeile. Dann das Foto in
                // sechs sich überlappenden Kacheln vergrößert lesen.
                // Seit 1.288 VOR dem Versicherungskennzeichen: sonst machte
                // irgendein Aufkleber ("AWLS28" -> "82S LWA") das Rennen.
                // 1.289: zuerst gezielt am blauen EU-Band suchen, dann Kacheln.
                val band = bandSuche(bmp) { b -> lies(b) }
                if (band != null && band.second.isNotEmpty() && bandGedreht) {
                    // Erst gerade gedreht lesbar: die ungedrehte Schild-Lesung
                    // unten wuerde es nur wieder schief lesen
                    rohErkennung += "\n" + band.third
                    letzteLesungen = listOf(band.second)
                    letzteEinigkeit = 0
                    return band.second
                }
                val k = if (band != null && band.second.isEmpty()) {
                    // Schild am Band gefunden, aber noch nicht gelesen: weiter
                    // mit der Schild-Lesung unten (Plaketten weiss, Graustufe)
                    r = band.first
                    euSchild = true
                    rohErkennung += "\n" + band.third
                    null
                } else band ?: kachelSuche(bmp) { b -> lies(b) }
                if (r != null) {
                    // schon gesetzt
                } else if (k != null) {
                    r = k.first
                    fund = Pair(k.first, k.second)
                    rohErkennung += "\n" + k.third
                } else {
                    // In derselben Zeile wie "EU-Band" - die Fenster zeigen nur wenige Zeilen
                    if (KZ_DEBUG) rohErkennung += " · Kacheln: –"
                    // Vielleicht ein Versicherungskennzeichen (Roller, Mofa): "471 DZV"
                    erst?.let { versicherung(it) }?.let { v ->
                        if (nameNah != null) rohErkennung += "\n$nameNah: –"
                        letzteLesungen = listOf(v)
                        return v
                    }
                }
            }
            if (r == null) {
                // Kein Schild gefunden: die zweite Lesung lief nicht - so steht es da
                if (nameNah != null) rohErkennung += "\n$nameNah: –"
                return null
            }
            val schild: android.graphics.Rect = r
            val nah = withContext(Dispatchers.Default) { schildFuerErkennung(bmp, schild) }
            // Fehlersuche: das Bild der Schild-Lesung ("Ausschnitt"), immer
            if (nah != null) merkeBild("KZ_7_ausschnitt", nah)
            letzteEinigkeit = 0
            letzteLesungen = listOfNotNull(fund?.second)
            if (nah == null) fund?.second
            else try {
                val zweitText = lies(nah)
                if (nameNah != null) rohErkennung += "\n" + beschreibeRoh(nameNah, zweitText, nahFarbe)
                val zweit = zweitText?.let { kennzeichenFeld(it, nahFarbe)?.second }
                letzteEinigkeit = einigkeit(fund?.second, zweit)
                letzteLesungen = listOfNotNull(fund?.second, zweit)
                besseresKennzeichen(zweit, fund?.second)
                    // Kein Autokennzeichen: Versicherungskennzeichen? Erst im Schild, dann im ganzen Foto
                    ?: (zweitText?.let { versicherung(it) } ?: if (euSchild) null else erst?.let { versicherung(it) })
                        ?.also { letzteLesungen = listOf(it) }
            } finally { nah.recycle(); gibNahFarbeFrei() }
        } catch (_: Exception) { null }
        finally { kopie.recycle() }
    }

    /**
     * EU-Band-Suche (1.289, wie WegliSchild im Web): ohne Texterkennung die
     * Form des Schilds finden - blaues Band, hoeher als breit, rechts daneben
     * helle Flaeche mit dunkler Schrift. Dort grosszuegig ausschneiden (ein
     * schraeg fotografiertes Schild faellt nach rechts ab), vergroessern und
     * lesen. Ergebnis wie bei der Kachelsuche.
     */
    private suspend fun bandSuche(
        bmp: Bitmap, lies: suspend (Bitmap) -> com.google.mlkit.vision.text.Text?
    ): Triple<android.graphics.Rect, String, String>? {
        val band = withContext(Dispatchers.Default) { euBand(bmp) } ?: run {
            if (KZ_DEBUG) rohErkennung += "\nEU-Band: –"
            return null
        }
        val bh = band.height()
        val quelle = android.graphics.Rect(
            (band.left - bh * 0.4f).toInt().coerceAtLeast(0),
            (band.top - bh * 0.7f).toInt().coerceAtLeast(0),
            (band.left + bh * 5.2f).toInt().coerceAtMost(bmp.width),
            (band.bottom + bh * 1.6f).toInt().coerceAtMost(bmp.height))
        if (quelle.width() < 16 || quelle.height() < 8) return null
        val teil = ausschnittFuerErkennung(bmp, quelle) ?: return null
        try {
            // Fehlersuche (1.293): was ML Kit bekommt, als Bild unter
            // Bilder/Wegli-Melder/Debug - bei jedem "Erkennen" ueberschrieben
            if (KZ_DEBUG && ablage != null) {
                try { Bitmap.createBitmap(bmp, quelle.left, quelle.top, quelle.width(), quelle.height()) }
                catch (_: Throwable) { null }?.let { q -> try { merkeBild("KZ_0_original", q) } finally { if (q !== bmp) q.recycle() } }
                merkeBild("KZ_1_band", teil)
            }
            val text = lies(teil)
            val masse = if (KZ_DEBUG) " (Band ${bh} px hoch · Ausschnitt ${quelle.width()}×${quelle.height()} → ${teil.width}×${teil.height})" else ""
            val zeile = beschreibeRoh("EU-Band", text, teil) + masse
            // Nicht lesbar ("[H] ' T S 1 6 3 8 5": Plakette und M verschmolzen) -
            // das Schild ist trotzdem gefunden: der Ausschnitt mit weiss
            // gemachten Plaketten liest es dann (1.290). Leere Lesung = nur Lage.
            // Lage fuer die Schild-Lesung: Schild ist etwa 4,7-mal so lang wie
            // hoch; nach unten etwas Reserve fuer schraeg Fotografiertes
            val platte = android.graphics.Rect(band.left, (band.top - bh * 0.1f).toInt().coerceAtLeast(0),
                (band.left + bh * 4.8f).toInt().coerceAtMost(bmp.width),
                (band.bottom + bh * 0.7f).toInt().coerceAtMost(bmp.height))
            bandGedreht = false
            val f = text?.let { kennzeichenFeld(it, teil) } ?: run {
                // 1.291/1.292: gerade gedreht und mit weiss gemachten Plaketten
                // lesen, alle Drehungen, dann waehlen. Gewinnt, was am oeftesten
                // gelesen wurde, bei Gleichstand das hier haeufigere Ortskuerzel
                // (M vor E), dann die kleinere Drehung.
                // 1.293: zuerst der Weg des manuellen Zooms (der "M TS 6385"
                // las): die Textzeile im Band-Ausschnitt suchen und genau diese
                // Zeile auf Schrifthoehe vergroessert lesen.
                val gelesen = ArrayList<Pair<Float, String>>()
                val kurz = StringBuilder()
                fun notiere(name: String, g: String?, t: com.google.mlkit.vision.text.Text?, farbe: Bitmap?) {
                    if (!KZ_DEBUG) return
                    kurz.append("\n").append(name).append(": ")
                    if (g != null) kurz.append(g.replace(" ", " "))
                    else kurz.append("✗ ").append(beschreibeRoh("", t, farbe).removePrefix(": "))
                }
                val zeilenBox = text?.let { schildFeldLose(it) }
                if (zeilenBox == null) { if (KZ_DEBUG) kurz.append("\nZoom-Weg: keine Zeile") }
                else {
                    val nahB = schildFuerErkennung(teil, zeilenBox)
                    if (nahB != null) try {
                        merkeBild("KZ_2_zoomweg", nahB)
                        val t = lies(nahB)
                        val g = t?.let { kennzeichenFeld(it, nahFarbe) }?.second
                        if (g != null) gelesen.add(0f to g)
                        notiere("Zoom-Weg", g, t, nahFarbe)
                    } finally { nahB.recycle(); gibNahFarbeFrei() }
                }
                for ((nr, winkel) in listOf(-8f, 8f, -16f, 16f).withIndex()) {
                    val w = if (winkel > 0) "+${winkel.toInt()}" else "${winkel.toInt()}"
                    val gedreht = drehe(teil, winkel) ?: continue
                    val nahB = try {
                        schildFuerErkennung(gedreht, android.graphics.Rect(0, 0, gedreht.width, gedreht.height))
                    } finally { gedreht.recycle() } ?: continue
                    try {
                        merkeBild("KZ_${nr + 3}_${w}grad", nahB)
                        val t = lies(nahB)
                        val g = t?.let { kennzeichenFeld(it, nahFarbe) }?.second
                        if (g != null) gelesen.add(winkel to g)
                        notiere("$w°", g, t, nahFarbe)
                    } finally { nahB.recycle(); gibNahFarbeFrei() }
                }
                if (gelesen.isNotEmpty()) {
                    val beste = gelesen.groupBy { Kennzeichen.schluessel(it.second) }.values
                        .maxWith(compareBy<List<Pair<Float, String>>>({ it.size },
                            { Kennzeichen.vorrang(it.first().second.substringBefore(' ')) },
                            { -kotlin.math.abs(it.first().first) }))
                        .first().second
                    bandGedreht = true
                    return Triple(platte, beste, zeile + kurz)
                }
                return Triple(platte, "", zeile + kurz)
            }
            val s = quelle.width().toFloat() / teil.width
            val imFoto = android.graphics.Rect(
                quelle.left + (f.first.left * s).toInt(), quelle.top + (f.first.top * s).toInt(),
                quelle.left + (f.first.right * s).toInt(), quelle.top + (f.first.bottom * s).toInt())
            return Triple(imFoto, f.second, zeile)
        } finally { if (teil !== bmp) teil.recycle() }
    }

    /** true, wenn die letzte Band-Lesung erst gedreht gelang - dann gilt sie allein */
    private var bandGedreht = false

    companion object {
        /** 1.354: Zwischenbilder unter Bilder/Wegli-Melder/Debug - nur zur Fehlersuche einschalten */
        const val BILDER_DEBUG = false

        /**
         * 1.354: Einmal die alten Fehlersuch-Bilder wegraeumen. Loescht nur, was die
         * App selbst angelegt hat - nach einer Neuinstallation gehoeren die Bilder
         * Android nicht mehr der App, dann bleiben sie stehen.
         */
        fun raeumeDebugBilderAuf(ctx: android.content.Context) {
            val p = ctx.getSharedPreferences("einmalig", android.content.Context.MODE_PRIVATE)
            if (p.getBoolean("debug_bilder_weg", false)) return
            Thread {
                try {
                    val cr = ctx.contentResolver
                    val sammlung = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    val pfad = android.os.Environment.DIRECTORY_PICTURES + "/Wegli-Melder/Debug/"
                    val ids = ArrayList<Long>()
                    cr.query(sammlung, arrayOf(android.provider.MediaStore.Images.Media._ID),
                        "${android.provider.MediaStore.Images.Media.RELATIVE_PATH} = ?", arrayOf(pfad), null)?.use {
                        while (it.moveToNext()) ids.add(it.getLong(0))
                    }
                    for (id in ids) try {
                        cr.delete(android.content.ContentUris.withAppendedId(sammlung, id), null, null)
                    } catch (_: Throwable) { }
                } catch (_: Throwable) { }
                p.edit().putBoolean("debug_bilder_weg", true).apply()
            }.start()
        }

        /** App-Kontext fuer die Fehlersuche-Bilder; setzt App.onCreate */
        @JvmStatic var ablage: android.content.Context? = null

        private val laufend = java.util.WeakHashMap<android.widget.TextView, Runnable>()

        /**
         * "Kennzeichen-Erkennung..." mit laufenden Punkten (1.295): zeigt, dass
         * die App arbeitet. Die Punkte erscheinen nacheinander; die noch
         * fehlenden sind nur durchsichtig, der Text wackelt also nicht. Hoert
         * von selbst auf, sobald etwas anderes in [tv] steht.
         */
        fun zeigeArbeit(tv: android.widget.TextView, text: String = "Kennzeichen-Erkennung") {
            laufend.remove(tv)?.let { tv.removeCallbacks(it) }
            val voll = "$text..."
            var schritt = 1
            fun setze() {
                val sp = android.text.SpannableString(voll)
                if (schritt < 3) sp.setSpan(android.text.style.ForegroundColorSpan(android.graphics.Color.TRANSPARENT),
                    text.length + schritt, voll.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                tv.text = sp
            }
            setze()
            val r = object : Runnable {
                override fun run() {
                    if (laufend[tv] !== this) return
                    if (!tv.isAttachedToWindow || tv.text.toString() != voll) { laufend.remove(tv); return }
                    schritt = (schritt + 1) % 4
                    setze()
                    tv.postDelayed(this, 400)
                }
            }
            laufend[tv] = r
            tv.postDelayed(r, 400)
        }
    }

    /**
     * Fehlersuche (1.293): Bild als PNG unter Bilder/Wegli-Melder/Debug.
     * Gleicher Name = dieselbe Datei, sie wird ueberschrieben. Heisst nie
     * WegliMelder_..., "Ordner jetzt leeren" laesst sie also stehen.
     */
    private suspend fun merkeBild(name: String, b: Bitmap) {
        // 1.354: aus - die Bilder tauchten immer wieder in Google Fotos auf
        if (!BILDER_DEBUG || !KZ_DEBUG || b.isRecycled) return
        val ctx = ablage ?: return
        withContext(Dispatchers.IO) {
            try {
                val cr = ctx.contentResolver
                val sammlung = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val pfad = android.os.Environment.DIRECTORY_PICTURES + "/Wegli-Melder/Debug/"
                val datei = "$name.png"
                val alt = try {
                    cr.query(sammlung, arrayOf(android.provider.MediaStore.Images.Media._ID),
                        "${android.provider.MediaStore.Images.Media.DISPLAY_NAME} = ? AND " +
                            "${android.provider.MediaStore.Images.Media.RELATIVE_PATH} = ?",
                        arrayOf(datei, pfad), null)?.use {
                        if (it.moveToFirst()) android.content.ContentUris.withAppendedId(sammlung, it.getLong(0)) else null
                    }
                } catch (_: Throwable) { null }
                val geschrieben = alt != null && try {
                    cr.openOutputStream(alt, "wt")?.use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } ?: false
                } catch (_: Throwable) { false }
                if (!geschrieben) {
                    val werte = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, datei)
                        put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, pfad)
                    }
                    cr.insert(sammlung, werte)?.let { uri ->
                        cr.openOutputStream(uri)?.use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    }
                }
            } catch (_: Throwable) { }
        }
    }

    /** Bild um [winkel] Grad drehen (positiv = im Uhrzeigersinn), Ecken weiss */
    private fun drehe(b: Bitmap, winkel: Float): Bitmap? = try {
        val m = android.graphics.Matrix().apply { setRotate(winkel) }
        val ecken = android.graphics.RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
        m.mapRect(ecken)
        val aus = Bitmap.createBitmap(ecken.width().toInt().coerceAtLeast(1),
            ecken.height().toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(aus)
        c.drawColor(android.graphics.Color.WHITE)
        m.postTranslate(-ecken.left, -ecken.top)
        c.drawBitmap(b, m, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        aus
    } catch (_: Throwable) { null }

    /** Blaues EU-Band im Foto (Pixel des Originals) oder null */
    fun euBand(bild: Bitmap): android.graphics.Rect? = try {
        val s = minOf(1f, 960f / bild.width)
        val w = maxOf(1, (bild.width * s).toInt()); val h = maxOf(1, (bild.height * s).toInt())
        val klein = Bitmap.createScaledBitmap(bild, w, h, true)
        val px = IntArray(w * h)
        klein.getPixels(px, 0, w, 0, 0, w, h)
        if (klein !== bild) klein.recycle()
        val n = w * h
        val blau = BooleanArray(n); val grau = BooleanArray(n); val lum = IntArray(n)
        val histo = IntArray(256); var grauZahl = 0
        for (i in 0 until n) {
            val c = px[i]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            val y = (299 * r + 587 * g + 114 * b) / 1000
            lum[i] = y
            if (b - r > 50 && b - g > 25 && b > 70) blau[i] = true
            if (mx - mn < 45) { grau[i] = true; histo[y]++; grauZahl++ }
        }
        // Helligkeit, ueber der ein Viertel der farblosen Punkte liegt
        var hellT = 200
        if (grauZahl > 0) { var summe = 0; for (t in 0 until 256) { summe += histo[t]; if (summe >= grauZahl * 0.75) { hellT = t; break } } }
        val weissAb = maxOf(110.0, hellT * 0.85); val dunkelBis = hellT * 0.5
        fun anteil(art: Int, x0: Int, y0: Int, x1: Int, y1: Int): Double {
            var z = 0; var a = 0
            for (yy in y0 until y1) for (xx in x0 until x1) {
                val i = yy * w + xx; a++
                val treffer = when (art) {
                    0 -> grau[i] && lum[i] >= weissAb
                    1 -> grau[i] && lum[i] < dunkelBis
                    else -> blau[i]
                }
                if (treffer) z++
            }
            return if (a > 0) z.toDouble() / a else 0.0
        }
        val marke = IntArray(n); val stapel = IntArray(n)
        var nr = 0; var bester: android.graphics.Rect? = null; var besterWert = -1.0
        for (start in 0 until n) {
            if (!blau[start] || marke[start] != 0) continue
            nr++
            var sp = 0; var x0 = w; var y0 = h; var x1 = -1; var y1 = -1; var flaeche = 0
            stapel[sp++] = start; marke[start] = nr
            while (sp > 0) {
                val i = stapel[--sp]; val x = i % w; val y = i / w
                flaeche++
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                if (x > 0 && blau[i - 1] && marke[i - 1] == 0) { marke[i - 1] = nr; stapel[sp++] = i - 1 }
                if (x < w - 1 && blau[i + 1] && marke[i + 1] == 0) { marke[i + 1] = nr; stapel[sp++] = i + 1 }
                if (y > 0 && blau[i - w] && marke[i - w] == 0) { marke[i - w] = nr; stapel[sp++] = i - w }
                if (y < h - 1 && blau[i + w] && marke[i + w] == 0) { marke[i + w] = nr; stapel[sp++] = i + w }
            }
            x1++; y1++
            val bh = y1 - y0; val bw = x1 - x0
            if (bh < 6 || bh < 1.3 * bw || bh > 4.5 * bw || flaeche < 0.5 * bh * bw) continue
            val xa = x1; val xb = minOf(w, x1 + Math.round(4.3 * bh).toInt())
            if (xb - xa < 2 * bh) continue
            val rw = anteil(0, xa, y0, xb, y1); val rd = anteil(1, xa, y0, xb, y1)
            if (rw < 0.3 || rd <= 0.05 || rd >= 0.5) continue
            // Links daneben kein Blau mehr - sonst ist es ein Schild oder Plakat
            if (x0 > 0 && anteil(2, maxOf(0, x0 - bw * 2), y0, x0, y1) > 0.25) continue
            val yc = (y0 + y1) / 2.0 / h
            if (yc < 0.2) continue
            val wert = rw + minOf(rd, 0.3) + 0.004 * bh + 0.3 * yc
            if (wert > besterWert) {
                besterWert = wert
                bester = android.graphics.Rect((x0 / s).toInt(), (y0 / s).toInt(), (x1 / s).toInt(), (y1 / s).toInt())
            }
        }
        bester
    } catch (_: Throwable) { null }

    /**
     * Kachelsuche (1.287): das Foto in 3 x 2 Kacheln zerlegen, die sich je zur
     * Haelfte ueberlappen (ein Schild liegt so immer ganz in einer Kachel),
     * jede auf 1200 bis 1600 px Breite bringen und lesen. Die erste Kachel mit
     * einem Kennzeichen gewinnt. Ergebnis: Schild im Originalfoto, Lesung und
     * Diagnosezeile - oder null. Laeuft nur, wenn das ganze Foto nichts fand.
     */
    private suspend fun kachelSuche(
        bmp: Bitmap, lies: suspend (Bitmap) -> com.google.mlkit.vision.text.Text?
    ): Triple<android.graphics.Rect, String, String>? {
        val kw = bmp.width / 2
        val kh = (bmp.height * 0.6f).toInt()
        if (kw < 64 || kh < 64) return null
        val xs = listOf(0, bmp.width / 4, bmp.width - kw)
        val ys = listOf(0, bmp.height - kh)
        var n = 0
        // Unten zuerst: Kennzeichen sitzen meist in der unteren Bildhaelfte
        for (y in ys.reversed()) for (x in xs) {
            n++
            val quelle = android.graphics.Rect(x, y, x + kw, y + kh)
            val teil = try {
                val roh = Bitmap.createBitmap(bmp, quelle.left, quelle.top, quelle.width(), quelle.height())
                val ziel = quelle.width().coerceIn(1200, 1600)
                if (roh.width == ziel) roh else Bitmap.createScaledBitmap(roh, ziel,
                    (roh.height.toLong() * ziel / roh.width).toInt().coerceAtLeast(1), true)
                    .also { if (it !== roh) roh.recycle() }
            } catch (_: Throwable) { null } ?: continue
            try {
                val text = lies(teil) ?: continue
                val f = kennzeichenFeld(text, teil) ?: continue
                val s = quelle.width().toFloat() / teil.width
                val imFoto = android.graphics.Rect(
                    quelle.left + (f.first.left * s).toInt(), quelle.top + (f.first.top * s).toInt(),
                    quelle.left + (f.first.right * s).toInt(), quelle.top + (f.first.bottom * s).toInt())
                return Triple(imFoto, f.second, beschreibeRoh("Kachel $n/6", text, teil))
            } finally { teil.recycle() }
        }
        return null
    }

    /**
     * Wie einig waren sich die beiden Durchgaenge der letzten Erkennung?
     * 2 = gleiches Kennzeichen, 1 = gleiche Zahl, 0 = uneins oder nur einer.
     * Damit entscheidet die Fotoansicht zwischen Ausschnitt und ganzem Foto.
     */
    var letzteEinigkeit = 0

    /** Alle Einzellesungen (ganzes Bild, Schild) der letzten Erkennung - fuer die Mehrheit */
    var letzteLesungen: List<String> = emptyList()

    fun einigkeit(a: String?, b: String?): Int {
        if (a == null || b == null) return 0
        if (Kennzeichen.schluessel(a) == Kennzeichen.schluessel(b)) return 2
        val za = a.split(' ').lastOrNull()
        val zb = b.split(' ').lastOrNull()
        return if (za != null && za == zb) 1 else 0
    }

    /**
     * Welcher der beiden Lesedurchgaenge gilt? Der zweite (Schild allein,
     * ohne Plaketten), ausser er hat keine Trennung zwischen Ortskuerzel und
     * Buchstaben gefunden ("MPJ 715") und der erste schon.
     */
    fun besseresKennzeichen(zweit: String?, erst: String?): String? =
        plakettenS(besseresKennzeichenRoh(zweit, erst))

    /**
     * "MS NG 5106": die Plakette (oder zwei uebereinanderliegende) wurde als S gelesen und an
     * das M gehaengt. Ein M-Kennzeichen mit zwei Buchstaben dahinter ist hier viel haeufiger als
     * Muenster (MS) - also das S streichen. Der Vorschlag bleibt im Feld aenderbar.
     */
    fun plakettenS(k: String?): String? {
        val t = k?.split(' ') ?: return k
        if (t.size == 3 && t[0] == "MS" && t[1].length == 2) return "M ${t[1]} ${t[2]}"
        return k
    }

    fun besseresKennzeichenRoh(zweit: String?, erst: String?): String? {
        fun getrennt(k: String?) = k != null && k.split(' ').size == 3
        widerspruchAlsPlakette(zweit, erst)?.let { return it }
        // Beide getrennt, gleiche Ziffern, aber anderer Ortscode: der haeufigere
        // Code gewinnt (M vor A) - der Zuschnitt verschmilzt "M" und Plakette
        // gern zu einem "A"
        if (zweit != null && erst != null && getrennt(zweit) && getrennt(erst)) {
            val z = zweit.split(' ')
            val e = erst.split(' ')
            if (z[2] == e[2] && z[0] != e[0] && Kennzeichen.vorrang(e[0]) > Kennzeichen.vorrang(z[0]))
                return erst
        }
        return when {
            zweit == null -> erst
            erst == null -> zweit
            getrennt(zweit) || !getrennt(erst) -> zweit
            else -> erst
        }
    }

    /**
     * Die beiden Lesungen ("Foto" und "Nah") widersprechen sich genau an einer
     * Stelle direkt hinter dem Ortskuerzel, sonst stimmt alles: Dort sitzen die
     * Plaketten. Ein echter Buchstabe wird in beiden Durchgaengen gleich gelesen,
     * zwei Kreise uebereinander mal als S, mal als A, 8 oder &. Nachts sind sie
     * oft grau - dann hilft die Farbe nicht ("M SD 4073" / "M AD 4073" ->
     * "M D 4073"). Gilt nur, wenn ohne diese Stelle ein gueltiges Kennzeichen
     * bleibt.
     */
    fun widerspruchAlsPlakette(zweit: String?, erst: String?): String? {
        val z = zweit?.split(' ') ?: return null
        val e = erst?.split(' ') ?: return null
        if (z.size != 3 || e.size != 3 || z[2] != e[2]) return null
        // Nur Zeichen, als die Plaketten erfahrungsgemaess gelesen werden -
        // "M ED" / "M FD" ist ein verlesener echter Buchstabe, keine Plakette
        val plakettig = "SABOQG"
        fun beide(a: Char, b: Char) = a in plakettig && b in plakettig
        // Erster Buchstabe der Gruppe hinter gleichem Kuerzel: "SD" / "AD"
        if (z[0] == e[0] && z[1].length == e[1].length && z[1].length >= 2 &&
            z[1][0] != e[1][0] && beide(z[1][0], e[1][0]) && z[1].substring(1) == e[1].substring(1)) {
            val rest = z[1].substring(1)
            if (Ortskuerzel.gibt(z[0]) && rest.length in 1..2) return "${z[0]} $rest ${z[2]}"
        }
        // Eine Lesung hat die Plakette schon weggelassen, die andere liest sie als
        // Buchstaben mit: "M D 4073" / "M AD 4073" -> "M D 4073". Gleiches Kuerzel,
        // gleiche Zahl, die laengere Gruppe ist die kuerzere mit einem
        // plakettentypischen Zeichen davor.
        if (z[0] == e[0] && Ortskuerzel.gibt(z[0])) {
            val (kurz, lang) = if (z[1].length < e[1].length) z[1] to e[1] else e[1] to z[1]
            if (lang.length == kurz.length + 1 && kurz.isNotEmpty() &&
                lang.substring(1) == kurz && lang[0] in plakettig) return "${z[0]} $kurz ${z[2]}"
        }
        // Letztes Zeichen des Kuerzels: "MS D" / "MA D" -> "M D"
        if (z[1] == e[1] && z[0].length == e[0].length && z[0].length >= 2 &&
            z[0].dropLast(1) == e[0].dropLast(1) && z[0].last() != e[0].last() && beide(z[0].last(), e[0].last())) {
            val kurz = z[0].dropLast(1)
            if (Ortskuerzel.gibt(kurz)) return "$kurz ${z[1]} ${z[2]}"
        }
        return null
    }

    /**
     * Notfalls die Lage des Schildes ohne gueltigen Text: eine Zeile mit
     * Buchstaben vorn und mindestens zwei Ziffern dahinter, 5 bis 11 Zeichen.
     * Reicht fuer den zweiten, genaueren Lauf.
     */
    fun schildFeldLose(ergebnis: com.google.mlkit.vision.text.Text): android.graphics.Rect? {
        val muster = Regex("""^[A-ZÄÖÜ].*\d{2,}[EH]?$""")
        return ergebnis.textBlocks.flatMap { it.lines }.mapNotNull { z ->
            val t = z.text.uppercase(Locale.GERMANY).filter { it.isLetterOrDigit() }
            val box = z.boundingBox
            if (box != null && t.length in 5..11 && muster.matches(t)) box else null
        }.maxByOrNull { it.width() * it.height() }
    }

    /**
     * Das Kennzeichen fuer den zweiten Lesedurchgang aufbereiten.
     *
     * Ausschnitt rund um das Schild, so vergroessert, dass die Zeichen gut
     * 100 Punkte hoch sind, in Graustufen. Die Plaketten sind bunt
     * (HU-Plakette, Landeswappen) und werden weiss, ebenso das blaue EU-Band.
     */
    /** Der Schildausschnitt der letzten Aufbereitung in Originalfarben - fuer die Plakettensuche */
    var nahFarbe: Bitmap? = null

    /** Farbausschnitt nach der Erkennung gleich freigeben - bei grossen Fotos spart das Speicher */
    fun gibNahFarbeFrei() {
        nahFarbe?.let { if (!it.isRecycled) it.recycle() }
        nahFarbe = null
    }

    /**
     * Hat ein als "O"/"0" gelesenes Zeichen den Schwanz eines Q? Die
     * Texterkennung liest das Q der Kennzeichenschrift fast immer als O ("M QE
     * 941" wurde in allen drei Lesungen zu "M OE 941"). Ein O ist links und
     * rechts gleich; beim Q kreuzt unten rechts der Schwanz den Ring. Gezaehlt
     * werden dunkle Punkte im unteren Viertel, rechte gegen linke Haelfte.
     */
    fun hatQSchwanz(b: Bitmap, box: android.graphics.Rect): Boolean =
        qMasse(b, box)?.let { m ->
            (m[0] > 10 && m[0] * 10 > m[1] * 16) ||
                // 1.297: Ecken unten. Bei "M QE 941" war das untere Viertel auf
                // beiden Seiten dunkel (r46/l55) - der Ring selbst. Der Schwanz
                // ragt aber unter den Ring in die rechte untere Ecke der Box,
                // die linke untere Ecke ist beim Q fast leer.
                (m[2] > 12 && m[2] > m[3] * 2)
        } ?: false

    /**
     * Messwerte fuer [hatQSchwanz] (1.296 auch fuer die Fehlersuche): dunkle
     * Punkte im unteren Viertel rechts und links, je in Prozent der halben
     * Flaeche. null, wenn die Box zu klein oder ohne Kontrast ist.
     */
    fun qMasse(b: Bitmap, box: android.graphics.Rect): IntArray? = try {
        val l = box.left.coerceIn(0, b.width - 1)
        val o = box.top.coerceIn(0, b.height - 1)
        val r = box.right.coerceIn(l + 1, b.width)
        val u = box.bottom.coerceIn(o + 1, b.height)
        val w = r - l
        val h = u - o
        if (w < 6 || h < 8) null
        else {
            val px = IntArray(w * h)
            b.getPixels(px, 0, w, l, o, w, h)
            fun hell(c: Int) = (android.graphics.Color.red(c) * 3 + android.graphics.Color.green(c) * 6 +
                android.graphics.Color.blue(c)) / 10
            var min = 255; var max = 0
            for (c in px) { val v = hell(c); if (v < min) min = v; if (v > max) max = v }
            if (max - min < 40) null
            else {
                val grenze = (min + max) / 2
                val y0 = (h * 0.72f).toInt()
                var links = 0; var rechts = 0
                for (y in y0 until h) for (x in 0 until w) {
                    if (hell(px[y * w + x]) >= grenze) continue
                    if (x < w * 0.45f) links++ else if (x > w * 0.55f) rechts++
                }
                val flaeche = ((h - y0) * w * 0.45f).coerceAtLeast(1f)
                // Ecken: unterste 18 %, aeussere 35 % der Breite
                val y1 = (h * 0.82f).toInt()
                var eL = 0; var eR = 0
                for (y in y1 until h) for (x in 0 until w) {
                    if (hell(px[y * w + x]) >= grenze) continue
                    if (x < w * 0.35f) eL++ else if (x > w * 0.65f) eR++
                }
                val ecke = ((h - y1) * w * 0.35f).coerceAtLeast(1f)
                intArrayOf((rechts * 100 / flaeche).toInt(), (links * 100 / flaeche).toInt(),
                    (eR * 100 / ecke).toInt(), (eL * 100 / ecke).toInt())
            }
        }
    } catch (_: Throwable) { null }

    /**
     * Zeichen einer Zeile (von links nach rechts), O/0 mit Q-Schwanz als "Q".
     * [farbe] ist das Bild, in dessen Koordinaten die Kaesten liegen (ohne
     * Bild: unveraendert). Nur bei den Buchstaben: vor dem Zeichen steht noch
     * keine Ziffer 1-9, dahinter kommt eine. Eine "0" in der Nummer mit
     * Schmutz oder Schraube unten rechts bleibt so eine 0.
     */
    fun zeichenMitQ(sy: List<com.google.mlkit.vision.text.Text.Symbol>, farbe: Bitmap?): List<String> {
        val texte = sy.map { it.text }
        fun ziffer(t: String) = t.length == 1 && t[0] in '1'..'9'
        return sy.mapIndexed { i, s ->
            val t = texte[i]
            val beiBuchstaben = texte.take(i).none { ziffer(it) } && texte.drop(i + 1).any { ziffer(it) }
            if (farbe != null && !farbe.isRecycled && beiBuchstaben && (t == "O" || t == "0" || t == "o") &&
                s.boundingBox?.let { hatQSchwanz(farbe, it) } == true) "Q" else t
        }
    }

    /** Zeilentext wie von der Erkennung, aber mit Q statt O, wo der Schwanz zu sehen ist */
    fun zeileMitQ(zeile: com.google.mlkit.vision.text.Text.Line, farbe: Bitmap?): String {
        if (farbe == null) return zeile.text
        return try {
            // Ueber die ganze Zeile pruefen (Buchstaben vor der Nummer), dann
            // wieder in die Woerter der Erkennung aufteilen
            val woerter = zeile.elements.map { it.symbols }
            if (woerter.any { it.isEmpty() }) return zeile.text
            val neu = zeichenMitQ(woerter.flatten(), farbe)
            var i = 0
            woerter.joinToString(" ") { w -> w.indices.joinToString("") { neu[i++] } }
        } catch (_: Throwable) { zeile.text }
    }

    /**
     * Anteil bunter Punkte im Rechteck. Die runden Plaketten (HU, Landeswappen) sind farbig,
     * Buchstaben schwarz auf weiss: so lassen sich beide unabhaengig davon trennen, als
     * welches Zeichen die Texterkennung die Plakette gelesen hat.
     */
    fun buntAnteil(b: Bitmap, box: android.graphics.Rect): Float = try {
        val l = box.left.coerceIn(0, b.width - 1)
        val o = box.top.coerceIn(0, b.height - 1)
        val r = box.right.coerceIn(l + 1, b.width)
        val u = box.bottom.coerceIn(o + 1, b.height)
        val schritt = maxOf(1, minOf(r - l, u - o) / 12)
        var alle = 0
        var bunt = 0
        var y = o
        while (y < u) {
            var x = l
            while (x < r) {
                val c = b.getPixel(x, y)
                val rr = (c shr 16) and 0xFF
                val gg = (c shr 8) and 0xFF
                val bb = c and 0xFF
                val hoechst = maxOf(rr, gg, bb)
                val chroma = hoechst - minOf(rr, gg, bb)
                alle++
                if (hoechst > 50 && chroma * 100 > hoechst * 28) bunt++
                x += schritt
            }
            y += schritt
        }
        if (alle == 0) 0f else bunt.toFloat() / alle
    } catch (_: Throwable) { 0f }

    fun schildFuerErkennung(bmp: Bitmap, box: android.graphics.Rect): Bitmap? = try {
        val bw = box.width().coerceAtLeast(1)
        val bh = box.height().coerceAtLeast(1)
        val l = (box.left - bw * 0.12f).toInt().coerceIn(0, bmp.width - 1)
        val o = (box.top - bh * 0.6f).toInt().coerceIn(0, bmp.height - 1)
        val r = (box.right + bw * 0.12f).toInt().coerceIn(l + 1, bmp.width)
        val u = (box.bottom + bh * 0.6f).toInt().coerceIn(o + 1, bmp.height)
        val aus = Bitmap.createBitmap(bmp, l, o, r - l, u - o)
        val f = minOf(130f / bh, 1600f / aus.width.coerceAtLeast(1)).coerceAtLeast(1f)
        val gross = if (f > 1.05f)
            Bitmap.createScaledBitmap(aus, (aus.width * f).toInt().coerceAtLeast(1),
                (aus.height * f).toInt().coerceAtLeast(1), true)
        else aus
        val w = gross.width
        val h = gross.height
        val px = IntArray(w * h)
        gross.getPixels(px, 0, w, 0, 0, w, h)
        gibNahFarbeFrei()
        nahFarbe = try { Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888) } catch (_: Throwable) { null }
        if (gross !== bmp && gross !== aus) gross.recycle()
        if (aus !== bmp) aus.recycle()

        // Farbige Punkte (Plaketten, EU-Band) werden weiss, der Rest Graustufe,
        // auf den vollen Umfang gestreckt. Bewusst keine harte Schwarz-Weiss-
        // Schwelle: Beruehren die Zeichen den Schildrand, hat die beim
        // Lieferwagen "M JK 2973" die ganze Schrift mit weggenommen.
        val hell = IntArray(w * h)
        val bunt = BooleanArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val rr = (c shr 16) and 0xFF
            val gg = (c shr 8) and 0xFF
            val bb = c and 0xFF
            // Auch blasse, dunkle Plaketten (braun, Gold, Dunkelrot) weg: farbig = Farbanteil
            // ueber 30 % bei nicht-schwarzem Punkt. Schwarze Schrift hat kaum Farbe.
            val hoechst = maxOf(rr, gg, bb)
            val farbe = hoechst - minOf(rr, gg, bb)
            bunt[i] = farbe > 40 || (hoechst > 45 && farbe * 10 > hoechst * 3)
            hell[i] = (rr * 299 + gg * 587 + bb * 114) / 1000
        }
        // 1.294: Die Farbmaske nur fuer Flaechen, nicht fuer Krümel. Bei
        // "M TS 6385" hatten die schwarzen Zeichen Farbsaeume (Kamera, JPEG,
        // Hochrechnen) - deren Punkte wurden weiss, die Zeichen voller Loecher.
        // Oeffnen (erst schrumpfen, dann wachsen) laesst nur Flaechen ab etwa
        // zwei Prozent der Bildhoehe stehen: Plaketten, EU-Band. Danach noch
        // etwas wachsen, damit kein dunkler Ring um die Plakette bleibt - der
        // verschmolz sonst mit dem M ("[H]", "[A]").
        val rad = (minOf(w, h) / 100).coerceIn(2, 7)
        val maske = wachse(schrumpfe(bunt, w, h, rad), w, h, rad + (rad + 1) / 2)
        // Strecken auf 1 % / 99 % statt dunkelster/hellster Punkt: einzelne
        // Ausreisser stauchen sonst den Kontrast der Schrift
        val hist = IntArray(256)
        var n = 0
        for (i in hell.indices) if (!maske[i]) { hist[hell[i]]++; n++ }
        var dunkelste = 0
        var hellste = 255
        if (n > 0) {
            var sum = 0
            for (v in 0..255) { sum += hist[v]; if (sum * 100 >= n) { dunkelste = v; break } }
            sum = 0
            for (v in 255 downTo 0) { sum += hist[v]; if (sum * 100 >= n) { hellste = v; break } }
        }
        val spanne = (hellste - dunkelste).coerceAtLeast(1)
        val aus2 = IntArray(w * h) { i ->
            val g = if (maske[i]) 255 else ((hell[i] - dunkelste) * 255 / spanne).coerceIn(0, 255)
            (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        Bitmap.createBitmap(aus2, w, h, Bitmap.Config.ARGB_8888)
    } catch (_: Throwable) { null }

    /** Binaere Maske schrumpfen: wahr bleibt nur, wo das ganze Quadrat (Radius [r]) wahr ist */
    private fun schrumpfe(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray =
        quadrat(m, w, h, r, alle = true)

    /** Binaere Maske wachsen lassen: wahr, wo im Quadrat (Radius [r]) irgendetwas wahr ist */
    private fun wachse(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray =
        quadrat(m, w, h, r, alle = false)

    /** Zeilen-, dann Spaltendurchgang mit laufender Summe - linear in der Bildgroesse */
    private fun quadrat(m: BooleanArray, w: Int, h: Int, r: Int, alle: Boolean): BooleanArray {
        val zw = BooleanArray(w * h)
        for (y in 0 until h) {
            val o = y * w
            var sum = 0
            for (x in 0 until minOf(r, w)) if (m[o + x]) sum++
            for (x in 0 until w) {
                if (x + r < w && m[o + x + r]) sum++
                if (x - r - 1 >= 0 && m[o + x - r - 1]) sum--
                val breite = minOf(x + r, w - 1) - maxOf(x - r, 0) + 1
                zw[o + x] = if (alle) sum == breite else sum > 0
            }
        }
        val aus = BooleanArray(w * h)
        for (x in 0 until w) {
            var sum = 0
            for (y in 0 until minOf(r, h)) if (zw[y * w + x]) sum++
            for (y in 0 until h) {
                if (y + r < h && zw[(y + r) * w + x]) sum++
                if (y - r - 1 >= 0 && zw[(y - r - 1) * w + x]) sum--
                val hoehe = minOf(y + r, h - 1) - maxOf(y - r, 0) + 1
                aus[y * w + x] = if (alle) sum == hoehe else sum > 0
            }
        }
        return aus
    }

    /**
     * Rahmenkante als Zeichen (1.294): Bei schraeg fotografierten Schildern
     * liest die Texterkennung den schwarzen Rand des Kennzeichenhalters als
     * "1" oder "I" ("T S 1 6 3 8 5" - fuenf Ziffern, also ungueltig). So eine
     * Kante ist schmal und deutlich hoeher als die Schrift. Ohne sie: der Text
     * der Zeile, sonst null (nichts entfernt).
     */
    fun ohneRahmen(zeile: com.google.mlkit.vision.text.Text.Line): String? = try {
        val sy = zeile.elements.flatMap { it.symbols }
            .filter { it.boundingBox != null && it.text.isNotBlank() }
            .sortedBy { it.boundingBox!!.left }
        if (sy.size < 4) null else {
            val mh = sy.map { it.boundingBox!!.height() }.sorted()[sy.size / 2]
            fun rand(s: com.google.mlkit.vision.text.Text.Symbol) =
                s.text in setOf("1", "I", "l", "|", "!", "'", "]", "[") && s.boundingBox!!.height() > mh * 1.25f
            var a = 0
            var e = sy.size
            if (rand(sy[0])) a = 1
            if (rand(sy[e - 1])) e--
            if (a == 0 && e == sy.size) null
            else {
                // Luecken wie gelesen: ueber 60 % der mittleren Zeichenbreite = Leerzeichen
                val teil = sy.subList(a, e)
                val mb = teil.map { it.boundingBox!!.width() }.sorted()[teil.size / 2].coerceAtLeast(1)
                val sb = StringBuilder()
                teil.forEachIndexed { i, z ->
                    if (i > 0 && z.boundingBox!!.left - teil[i - 1].boundingBox!!.right > mb * 0.6f) sb.append(' ')
                    sb.append(z.text)
                }
                sb.toString()
            }
        }
    } catch (_: Throwable) { null }

    /**
     * Wo im Bild steht ein deutsches Kennzeichen? Zeilen wie "M DR 7448",
     * "LI TS 39" oder "MDR7448" - Plakette, EU-Band ("D") und Satzzeichen
     * werden vorher entfernt. Bei mehreren gewinnt das groesste Feld, also
     * meist das Fahrzeug, auf das zugeschnitten wurde.
     */
    fun kennzeichenFeld(ergebnis: com.google.mlkit.vision.text.Text, farbe: Bitmap? = null): Pair<android.graphics.Rect, String>? {
        // Einzelne Zeilen, dazu jeder Block als Ganzes: Steht die Ziffernfolge
        // als eigene Zeile da, findet sich das Kennzeichen nur zusammengesetzt.
        // Zeilen, in denen die Plaketten als Zeichen gelesen wurden ("MS BB"
        // statt "M BB"), gehen bereinigt in die Suche - auch im Block
        val kandidaten = ergebnis.textBlocks.flatMap { block ->
            val zeilen = block.lines.map { (ohnePlaketteAlsZeichen(it, farbe) ?: zeileMitQ(it, farbe)) }
            block.lines.mapIndexed { i, z -> z.boundingBox to zeilen[i] } +
                listOf(block.boundingBox to zeilen.joinToString(" ")) +
                // Ohne mitgelesene Rahmenkante (1.294) - nur als Zusatz, die
                // Zeile wie gelesen bleibt Kandidat
                block.lines.mapNotNull { z -> ohneRahmen(z)?.let { z.boundingBox to it } }
        }
        return kandidaten.mapNotNull { (box, text) ->
            if (box == null) null
            else Kennzeichen.ausTexterkennung(text)?.let { box to it }
        }.maxByOrNull { it.first.width() * it.first.height() }
    }

    /**
     * Plaketten, als Buchstabe gelesen. Zwischen Ortskuerzel und
     * Erkennungsbuchstaben steht auf jedem Schild die Plakettenluecke. Hat die
     * Texterkennung die beiden runden Plaketten als Zeichen gelesen (meist
     * "S", auch "O", "0", "8"), fehlt diese Luecke: alle Zeichen vor der Zahl
     * stehen im normalen Buchstabenabstand. Dann ist eines davon die
     * Plakette - das, nach dessen Wegfall vorn ein echtes Ortskuerzel und
     * dahinter ein oder zwei Buchstaben stehen. Ein echtes "MS BB" hat die
     * Luecke hinter dem S und bleibt, wie es ist.
     */
    fun ohnePlaketteAlsZeichen(zeile: com.google.mlkit.vision.text.Text.Line, farbe: Bitmap? = null): String? = try {
        val sy = zeile.elements.flatMap { it.symbols }
            .filter { it.boundingBox != null && it.text.isNotBlank() }
            .sortedBy { it.boundingBox!!.left }
        // Kleines "l" = I (siehe Kennzeichen.ausTexterkennung); O mit Schwanz = Q
        val t = zeichenMitQ(sy, farbe).map { it.replace('l', 'I').uppercase(Locale.GERMANY) }
        // Zahl hinten (mit E/H) abtrennen
        var ende = t.size
        if (ende > 0 && (t[ende - 1] == "E" || t[ende - 1] == "H")) ende--
        val zahlAb = ende
        while (ende > 0 && t[ende - 1].all { it.isDigit() }) ende--
        // Eine Nummer beginnt nie mit 0: das ist ein O und gehoert zu den Buchstaben
        while (ende < zahlAb && t[ende] == "0") ende++
        // EU-Band "D" vorn nicht mitzaehlen - dahinter liegt immer eine Luecke
        val anfang = if (ende - 0 >= 4 && t[0] == "D") 1 else 0
        val vorn = (anfang until ende).toList()
        // Zu viele Ziffern fuer eine Nummer ("M 01 1857" = M OI 1857): Die
        // Buchstaben O und I wurden als 0 und 1 gelesen. Steht vor den letzten
        // ein bis vier Ziffern eine sichtbare Luecke, gehoert alles davor zu den
        // Buchstaben - 0 wird O, 1 wird I. Frueher galt die 0 hinter dem M als
        // Plakette, und es blieb "M I 1857".
        val ziffernAlsBuchstaben: String? = if (zahlAb - ende <= 4) null else {
            val br = sy.map { it.boundingBox!!.width() }.sorted().let { it[it.size / 2] }.coerceAtLeast(1)
            fun spalt(i: Int) = sy[i].boundingBox!!.left - sy[i - 1].boundingBox!!.right > br * 0.6
            val g = (ende + 1 until zahlAb).lastOrNull { spalt(it) && zahlAb - it in 1..4 && t[it] != "0" }
            if (g == null) null else buildString {
                for (i in 0 until g) {
                    if (i > 0 && spalt(i)) append(' ')
                    append(if (i >= ende) t[i].replace('0', 'O').replace('1', 'I') else t[i])
                }
                append(' ').append(t.subList(g, t.size).joinToString(""))
            }
        }
        if (ziffernAlsBuchstaben != null) ziffernAlsBuchstaben
        else if (vorn.size < 3 || zahlAb - ende < 1 || zahlAb - ende > 4) null
        else {
            val breiten = vorn.map { sy[it].boundingBox!!.width() }.sorted()
            val breite = breiten[breiten.size / 2].coerceAtLeast(1)
            val lueckeGesehen = (1 until vorn.size).any {
                sy[vorn[it]].boundingBox!!.left - sy[vorn[it - 1]].boundingBox!!.right > breite * 0.6
            }
            // Ein auffaellig breites erstes Zeichen hat die graue Plakette samt
            // Luecke mit in seine Box genommen ("M SD 8417": die Box des M reicht
            // bis ans S) - dann gilt die Luecke als vorhanden
            // Gilt fuer jedes Zeichen, nicht nur das erste: "KN PU 27" - die Box
            // des N reichte ueber die Plaketten bis ans P, war dadurch bunt, und
            // eine Luecke war nirgends zu sehen; das N wurde als Plakette gestrichen
            fun breit(p: Int): Boolean {
                val andere = vorn.filterIndexed { i, _ -> i != p }.map { sy[it].boundingBox!!.width() }.sorted()
                return andere.isNotEmpty() && sy[vorn[p]].boundingBox!!.width() > andere[andere.size / 2] * 1.6
            }
            val breitesZeichen = vorn.indices.any { breit(it) }
            val luecke = lueckeGesehen || breitesZeichen
            // Deutlich schmaler als die uebrigen Buchstaben vor der Zahl (unter 70 %
            // ihrer mittleren Breite)? Plaketten sind meist schmaler als die
            // Schrift - vorsichtig angesetzt, nur als zusaetzlicher Hinweis
            fun schmal(p: Int): Boolean {
                val andere = vorn.filterIndexed { i, _ -> i != p }.map { sy[it].boundingBox!!.width() }.sorted()
                if (andere.isEmpty()) return false
                return sy[vorn[p]].boundingBox!!.width() < andere[andere.size / 2] * 0.7f
            }
            // Schon ohne Streichen gueltig? Ortskuerzel + ein oder zwei Buchstaben
            val ohneStreichenGueltig = (1..minOf(3, vorn.size - 1)).any { k ->
                val d = vorn.take(k).joinToString("") { t[it] }
                val r = vorn.drop(k).joinToString("") { t[it] }.replace('0', 'O')
                Ortskuerzel.gibt(d) && r.length in 1..2 && r.all { it in 'A'..'Z' || it in "ÄÖÜ" }
            }
            // Zeichen, die sichtbar bunt sind, ist die Plakette - egal als welcher Buchstabe gelesen
            // und egal ob eine Luecke daneben steht (die Plakette fuellt sie ja gerade)
            // Nur, wenn die Farbe heraussticht: hat das Licht dem ganzen Schild einen
            // Farbstich gegeben ("M YO 4528": Y, O und alle Ziffern "bunt"), sagt
            // Farbe nichts - dann hoechstens ein weiteres buntes Zeichen erlaubt
            val bunt = if (farbe == null) emptyList()
                else sy.map { buntAnteil(farbe, it.boundingBox!!) >= 0.07f }
            // Liegt direkt VOR dem bunten Zeichen eine Luecke, wurden die Plaketten gar
            // nicht als Zeichen gelesen - sie sitzen in dieser Luecke, und das Zeichen
            // dahinter ist ein echter Buchstabe, dessen Kasten nur etwas Plakettenfarbe
            // mit abbekommt ("PAN SM 513" wurde sonst zu "PAN M 513"). Eine als Zeichen
            // gelesene Plakette fuellt die Luecke dagegen selbst aus.
            // Dasselbe gilt fuer eine Luecke direkt DAHINTER: "MB SR 829" - die
            // Plaketten stehen in der Luecke hinter dem B, das B bekommt etwas
            // Gelb ab und wurde sonst zu "M SR 829" gestrichen.
            fun lueckeZwischen(a: Int, b: Int) =
                sy[vorn[b]].boundingBox!!.left - sy[vorn[a]].boundingBox!!.right > breite * 0.6
            // Aber nur, wenn die Luecke auf GENAU EINER Seite liegt: ein echter
            // Buchstabe steht auf der anderen Seite dicht am Nachbarn. Eine als
            // (schmales) Zeichen gelesene Plakette sitzt dagegen mittig in ihrer
            // Luecke - bleibt dort Platz, dann auf beiden Seiten; sie wird weiter
            // gestrichen.
            fun lueckeDavor(p: Int): Boolean {
                val vor = lueckeZwischen(p - 1, p)
                val nach = p + 1 < vorn.size && lueckeZwischen(p, p + 1)
                return vor != nach
            }
            // 1.296: Plakette, weil sie klein ist - gemessen an den Ziffern, die
            // immer volle Schrifthoehe haben. Gilt vor Farbe und Luecke: Bei
            // "M U 7164" wurde "M e u" gelesen; e und u schmal, dadurch galt
            // der Abstand zum M als Luecke, und mehrere Zeichen waren leicht
            // bunt (blaeulicher Anhaenger) - beide Regeln griffen nicht, es
            // blieb "M EU 7164". Ein echter Buchstabe ist nie unter 70 % so
            // hoch wie die Ziffern daneben.
            val ziffernHoehe = (ende until zahlAb).map { sy[it].boundingBox!!.height() }.sorted()
                .let { if (it.isEmpty()) 0 else it[it.size / 2] }
            val ausGroesse = if (ziffernHoehe <= 0) null else (1..minOf(3, vorn.size - 2)).firstNotNullOfOrNull { p ->
                // 1.297: auch als Kleinbuchstabe gelesen ("M e u 4212") - die
                // Schilderschrift kennt nur Grossbuchstaben, die Texterkennung
                // nimmt klein, wo das Zeichen niedriger wirkt. Kleines l = I, zaehlt nicht.
                val txt = sy[vorn[p]].text
                val kleinGelesen = txt.any { it.isLowerCase() && it != 'l' }
                if (!kleinGelesen && sy[vorn[p]].boundingBox!!.height() >= ziffernHoehe * 0.7f) null
                else {
                    val d = vorn.take(p).joinToString("") { t[it] }
                    val r = vorn.drop(p + 1).joinToString("") { t[it] }.replace('0', 'O')
                    if (Ortskuerzel.gibt(d) && r.length in 1..2 && r.all { it in 'A'..'Z' || it in "ÄÖÜ" })
                        "$d $r " + t.subList(ende, t.size).joinToString("")
                    else null
                }
            }
            val ausFarbe = if (farbe == null) null else (1..minOf(3, vorn.size - 2)).firstNotNullOfOrNull { p ->
                if (!bunt[vorn[p]]) null
                else if (lueckeDavor(p)) null
                // Ueberbreite Box: ein Buchstabe, der die Plaketten mitgenommen hat
                else if (breit(p)) null
                else if (bunt.indices.count { it != vorn[p] && bunt[it] } > 1) null
                else {
                    val d = vorn.take(p).joinToString("") { t[it] }
                    val r = vorn.drop(p + 1).joinToString("") { t[it] }.replace('0', 'O')
                    if (Ortskuerzel.gibt(d) && r.length in 1..2 && r.all { it in 'A'..'Z' || it in "ÄÖÜ" })
                        "$d $r " + t.subList(ende, t.size).joinToString("")
                    else null
                }
            }
            val regel: String? = if (ausGroesse != null) ausGroesse
            else if (ausFarbe != null) ausFarbe
            else if (luecke) null
            else (1..minOf(3, vorn.size - 2)).firstNotNullOfOrNull { p ->
                // Die Plakette ist kleiner als die Buchstaben: auch ein anderes Zeichen
                // (E, B, G ...) gilt, wenn es deutlich niedriger ist als der Rest
                // Massstab (1.295): die Ziffern - sie sind immer volle Schrifthoehe.
                // Bei "M U 7164" las die Texterkennung "M e u": e (Plakette) und u
                // klein, der Mittelwert der Buchstaben war damit selbst klein und
                // die Plakette fiel nicht auf - es blieb "M EU 7164".
                val ziffernH = (ende until zahlAb).map { sy[it].boundingBox!!.height() }.sorted()
                val hoehen = if (ziffernH.isNotEmpty()) ziffernH else vorn.map { sy[it].boundingBox!!.height() }.sorted()
                val mittel = hoehen[hoehen.size / 2].coerceAtLeast(1)
                val klein = sy[vorn[p]].boundingBox!!.height() < mittel * 0.8
                // "A 0 0": die Plakette waere eine der beiden Nullen und es bliebe ein
                // einziger Buchstabe - zwei O nebeneinander sind wahrscheinlicher
                val nullNull = t[vorn[p]] in setOf("O", "0") && p + 2 == vorn.size &&
                    t[vorn[p + 1]] in setOf("O", "0")
                if (nullNull) null
                else if (t[vorn[p]] !in setOf("S", "O", "Q", "0", "8", "5") && !klein) null
                // Nur drei Zeichen vor der Zahl und schon so gueltig ("M SD"): ein S/O/8/5
                // ist dann nur Plakette, wenn es sichtbar kleiner oder deutlich
                // schmaler ist als die uebrigen Buchstaben (bunt: siehe oben)
                else if (vorn.size == 3 && ohneStreichenGueltig && !klein && !schmal(p)) null
                else {
                    val d = vorn.take(p).joinToString("") { t[it] }
                    val r = vorn.drop(p + 1).joinToString("") { t[it] }.replace('0', 'O')
                    if (Ortskuerzel.gibt(d) && r.length in 1..2 && r.all { it in 'A'..'Z' || it in "ÄÖÜ" })
                        "$d $r " + t.subList(ende, t.size).joinToString("")
                    else null
                }
            }
            // Vier Zeichen vor der Zahl: Ortscode aus einem Buchstaben, Plakette (als
            // beliebiges Zeichen gelesen) und zwei Buchstaben - "M H O 0 2539" -> "M OO 2539".
            // Nur, wenn "Code + zweites Zeichen" kein eher bayerischer Code ist
            regel ?: run {
                if (vorn.size != 4) return@run null
                // Steht die Plakettenluecke sichtbar an einer Stelle, an der die
                // Teilung ohne Streichen schon gueltig ist, gilt diese: "MUC Q 3507"
                // (Luecke hinter dem C) wurde sonst zu "M CQ 3507" - das U galt
                // als Plakette, weil "MU" kein bayerischer Code ist
                val anLuecke = (1 until vorn.size).any { k ->
                    if (!lueckeZwischen(k - 1, k)) return@any false
                    val d = vorn.take(k).joinToString("") { t[it] }
                    val r = vorn.drop(k).joinToString("") { t[it] }.replace('0', 'O')
                    Ortskuerzel.gibt(d) && r.length in 1..2 && r.all { it in 'A'..'Z' || it in "ÄÖÜ" }
                }
                if (anLuecke) return@run null
                val code = t[vorn[0]]
                if (!Ortskuerzel.gibt(code)) return@run null
                val paar = code + t[vorn[1]]
                // Ein echtes "MB IG" hat hinter dem B die Plakettenluecke. Fehlt jede
                // Luecke, steckt die Plakette in den vier Zeichen - meist an zweiter
                // Stelle ("M B I G 9073" mit grauer Plakette als B -> "M IG 9073")
                if (luecke && Ortskuerzel.gibt(paar) && (code != "M" || Kennzeichen.vorrang(paar) >= 2)) return@run null
                val r = vorn.drop(2).joinToString("") { t[it] }.replace('0', 'O')
                if (r.length == 2 && r.all { it in 'A'..'Z' || it in "ÄÖÜ" })
                    "$code $r " + t.subList(ende, t.size).joinToString("")
                else null
            }
        }
    } catch (_: Throwable) { null }

    /**
     * Ausschnitt fuer die Erkennung: schmale Ausschnitte werden auf 1200 px
     * Breite hochgerechnet - die Texterkennung liest ein Kennzeichen, das nur
     * ein paar Dutzend Pixel breit ist, deutlich schlechter.
     */
    fun ausschnittFuerErkennung(quelle: Bitmap, r: android.graphics.Rect): Bitmap? = try {
        val teil = Bitmap.createBitmap(quelle, r.left, r.top, r.width(), r.height())
        if (teil.width >= 1200) teil else {
            val hoch = Bitmap.createScaledBitmap(
                teil, 1200, (teil.height.toLong() * 1200 / teil.width).toInt().coerceAtLeast(1), true)
            if (hoch !== teil && teil !== quelle) teil.recycle()
            hoch
        }
    } catch (_: Throwable) { null }

    /**
     * Rohtext fuer die Anzeige: bunte Zeichen (zwischen den Marken \u0001 und
     * \u0002) werden unterstrichen, die Marken selbst fallen weg.
     */
    fun rohAnzeige(text: CharSequence?): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        var start = -1
        for (c in text ?: "") when (c) {
            '\u0001' -> start = sb.length
            '\u0002' -> {
                if (start >= 0) sb.setSpan(android.text.style.UnderlineSpan(), start, sb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                start = -1
            }
            else -> sb.append(c)
        }
        return sb
    }

    /**
     * Lesung fuer die Fotoansicht. [bereich]: der sichtbare Ausschnitt als
     * Anteile des Fotos, wenn hineingezoomt war, sonst null.
     *
     * Hineingezoomt: Ausschnitt UND ganzes Foto lesen. Ein vergroesserter
     * Ausschnitt ist nicht immer besser - nachts verwischt er ("M AD 4473"
     * statt "M D 4073"). Es gilt die Lesung, bei der sich die beiden
     * Durchgaenge einiger sind; bei Gleichstand der Ausschnitt.
     */
    suspend fun liesFuerAnsicht(b: Bitmap, bereich: android.graphics.RectF?): FotoAnsicht.KzErgebnis {
        var ausschnitt: String? = null
        var rohA = ""
        var einigA = -1
        var lesA: List<String> = emptyList()
        if (bereich != null) {
            val r = android.graphics.Rect(
                (bereich.left * b.width).toInt().coerceIn(0, b.width),
                (bereich.top * b.height).toInt().coerceIn(0, b.height),
                (bereich.right * b.width).toInt().coerceIn(0, b.width),
                (bereich.bottom * b.height).toInt().coerceIn(0, b.height))
            val teil = if (r.width() >= 8 && r.height() >= 8) ausschnittFuerErkennung(b, r) else null
            if (teil != null) {
                ausschnitt = try { erkenneKennzeichen(teil, "Manueller Zoom", null) }
                    finally { if (teil !== b) teil.recycle() }
                rohA = rohErkennung
                einigA = if (ausschnitt != null) letzteEinigkeit else -1
                lesA = letzteLesungen
            }
        }
        // "Ganzes Foto" = erste Lesung, "Ausschnitt" = das Schild, das die
        // App darin automatisch sucht und vergroessert liest
        val ganz = erkenneKennzeichen(b, "Ganzes Foto", "Ausschnitt")
        val rohG = rohErkennung + (if (rohA.isNotEmpty()) "\n$rohA" else "")
        val einigG = if (ganz != null) letzteEinigkeit else -1
        val lesG = letzteLesungen
        val nimmAusschnitt = ausschnitt != null && (ganz == null || einigA >= einigG)
        // Mehrheit ueber alle (bis zu vier) Einzellesungen: lesen mindestens zwei
        // dasselbe und mehr als jede andere Lesung, gilt das - auch gegen die
        // Einigkeits-Regel ("M DV 5840" aus ganzem Foto UND Zoom schlug sonst
        // eine verwackelte Schild-Lesung "M DI 5846" nicht)
        val gruppen = (lesA + lesG).groupBy { Kennzeichen.schluessel(it) }.values.sortedByDescending { it.size }
        val mehrheit = gruppen.firstOrNull()?.takeIf { g ->
            g.size >= 2 && (gruppen.size < 2 || g.size > gruppen[1].size)
        }?.first()
        val gewaehlt = if (nimmAusschnitt) ausschnitt else ganz
        if (mehrheit != null && (gewaehlt == null ||
                Kennzeichen.schluessel(mehrheit) != Kennzeichen.schluessel(gewaehlt))) {
            return FotoAnsicht.KzErgebnis(mehrheit, rohAnzeige(rohG),
                lesA.any { Kennzeichen.schluessel(it) == Kennzeichen.schluessel(mehrheit) }, bereich != null,
                alternative = gewaehlt)
        }
        val anders = ausschnitt != null && ganz != null &&
            Kennzeichen.schluessel(ausschnitt) != Kennzeichen.schluessel(ganz)
        return if (nimmAusschnitt) FotoAnsicht.KzErgebnis(ausschnitt, rohAnzeige(rohG), true, true,
            alternative = if (anders) ganz else null)
        else FotoAnsicht.KzErgebnis(ganz, rohAnzeige(rohG), false, bereich != null,
            alternative = if (anders) ausschnitt else null)
    }

    // ------------------------------------------------------------ Versicherungskennzeichen

    /**
     * Woerter, die auf einem Versicherungskennzeichen stehen, aber nicht zum
     * Kennzeichen gehoeren - "GDV" steht am unteren Rand genau dort, wo sonst
     * die drei Buchstaben stehen.
     */
    private val keineBuchstabenreihe = setOf("GDV", "TUV", "TÜV", "DEU", "KBA")

    /**
     * Versicherungskennzeichen (Roller, Mofa, E-Scooter): drei Zeichen mit
     * mindestens einer Ziffer ueber drei Buchstaben, als "471 DZV" - wie im
     * Roller-Weg. Erst nach Lage (Buchstaben direkt darunter, aehnlich hoch,
     * untereinander; Kleindruck wie "GDV 2026" faellt so heraus), sonst nach
     * dem Text allein.
     */
    fun versicherung(ergebnis: com.google.mlkit.vision.text.Text): String? {
        data class Zeile(val text: String, val kasten: android.graphics.Rect)
        val zeilen = ArrayList<Zeile>()
        for (block in ergebnis.textBlocks) for (z in block.lines) {
            val t = z.text.uppercase(Locale.GERMANY).replace(" ", "").replace("-", "")
            val k = z.boundingBox ?: continue
            if (t.isNotEmpty() && k.height() > 0) zeilen.add(Zeile(t, k))
        }
        val obenMuster = Regex("""[A-Z0-9]{3}""")
        val untenMuster = Regex("""[A-Z]{3}""")
        var bestes: String? = null
        var besteHoehe = 0
        for (o in zeilen) {
            if (!o.text.matches(obenMuster) || o.text.none { it.isDigit() }) continue
            for (u in zeilen) {
                if (u === o || !u.text.matches(untenMuster) || u.text in keineBuchstabenreihe) continue
                if (u.kasten.top <= o.kasten.top) continue
                if (u.kasten.top - o.kasten.bottom > o.kasten.height()) continue
                val verhaeltnis = u.kasten.height().toFloat() / o.kasten.height()
                if (verhaeltnis < 0.6f || verhaeltnis > 1.7f) continue
                val ueberlappung = minOf(o.kasten.right, u.kasten.right) - maxOf(o.kasten.left, u.kasten.left)
                if (ueberlappung < 0.4f * minOf(o.kasten.width(), u.kasten.width())) continue
                val hoehe = o.kasten.height() + u.kasten.height()
                if (hoehe > besteHoehe) { besteHoehe = hoehe; bestes = "${o.text} ${u.text}" }
            }
        }
        if (bestes != null) return bestes
        // Nur Text: eine Zeile "471 DZV" oder zwei Zeilen untereinander
        val txt = ergebnis.text.split("\n").map { it.trim().uppercase(Locale.GERMANY) }.filter { it.isNotEmpty() }
        Regex("""\b([A-Z0-9]{3})[\s-]?([A-Z]{3})\b""").findAll(txt.joinToString(" "))
            .firstOrNull { it.groupValues[1].any { z -> z.isDigit() } && it.groupValues[2] !in keineBuchstabenreihe }
            ?.let { return "${it.groupValues[1]} ${it.groupValues[2]}" }
        for (i in 0 until txt.size - 1) {
            if (txt[i].matches(obenMuster) && txt[i].any { it.isDigit() } &&
                txt[i + 1].matches(untenMuster) && txt[i + 1] !in keineBuchstabenreihe
            ) return "${txt[i]} ${txt[i + 1]}"
        }
        return null
    }
}
