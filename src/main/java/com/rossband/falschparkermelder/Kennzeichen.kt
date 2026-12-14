package com.rossband.falschparkermelder

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Gleicht ein Kennzeichen mit den eigenen frueheren Anzeigen ab.
 *
 * Frueher stand hier auch eine Texterkennung. Sie ist wieder raus: weg.li
 * liest das Kennzeichen selbst aus dem Foto, und das dortige Modell ist der
 * Erkennung auf dem Geraet deutlich ueberlegen - es kennt den Aufbau eines
 * deutschen Kennzeichens, waehrend ML Kit nur Zeichen liest und an Siegel und
 * Plakette regelmaessig scheitert. Eine eigene Ablesung, die daneben liegt,
 * waere schlimmer als gar keine: mitgesendet wuerde sie die richtige Ablesung
 * von weg.li ueberschreiben.
 *
 * Bleibt die Eingabe von Hand. Sie ist freiwillig und dient dem Abgleich mit
 * der eigenen Anzeigenhistorie.
 */
object Kennzeichen {

    /**
     * Ein Eingabefeld zum Kennzeichenfeld machen: Grossbuchstaben, einzeilig.
     *
     * Die Tastatur auf Grossschreibung zu stellen genuegt nicht - sie laesst
     * sich umschalten, und eingefuegter oder von der Wortvorhersage
     * eingesetzter Text kommt ohnehin so, wie er ist. Der Filter macht aus
     * allem Grossbuchstaben, egal woher es stammt.
     */
    /**
     * Ein Kennzeichen-Fenster so einrichten, dass es mit offener Tastatur
     * bedienbar bleibt.
     *
     * Zweierlei: Das Fenster darf sich verkleinern, wenn die Tastatur
     * aufgeht - sonst schiebt sie die Knoepfe unter den Bildschirmrand. Und
     * die Eingabetaste der Tastatur (das Haekchen unten rechts) uebernimmt,
     * damit man die Tastatur gar nicht erst einklappen muss.
     */
    fun fensterMitTastatur(
        fenster: androidx.appcompat.app.AlertDialog,
        feld: android.widget.EditText,
        bild: android.view.View? = null
    ) {
        // Ab Android 11 meldet das System die Tastatur als Einschub, und die
        // Anpassung weiter unten richtet das Fenster selbst danach aus -
        // "adjustResize" ist dort veraltet und wird nicht mehr gebraucht.
        // Nur unter Android 11 liefert der Einschub ohne diese Einstellung
        // keine Tastaturhoehe; deshalb bleibt sie fuer Android 9 und 10.
        if (android.os.Build.VERSION.SDK_INT < 30) {
            @Suppress("DEPRECATION")
            fenster.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
        feld.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        feld.setOnEditorActionListener { _, aktion, _ ->
            if (aktion == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                fenster.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                    ?.performClick()
                true
            } else false
        }

        // Das Bild nach der tatsaechlich freien Hoehe bemessen.
        //
        // Frueher wurde dafuer getWindowVisibleDisplayFrame gemessen. Seit die
        // App auf Android 15/16 zielt (randlose Darstellung ist dort Pflicht),
        // schrumpft dieser Rahmen beim Aufgehen der Tastatur nicht mehr, und
        // "adjustResize" verschiebt das Fenster auch nicht mehr: Das Bild
        // behielt seine volle Hoehe, die Knoepfe lagen halb unter der Tastatur.
        //
        // Jetzt wird die Tastatur direkt als Einschub (ime) abgefragt. Ist sie
        // offen, rueckt das Fenster nach oben unter die Statusleiste, und das
        // Bild bekommt genau so viel Hoehe, dass die Unterkante des Fensters
        // ueber der Tastatur endet - gemessen am fertigen Fenster, nicht
        // geschaetzt. Geht sie zu, wandert das Fenster zurueck in die Mitte.
        if (bild == null) return
        val win = fenster.window ?: return
        val wurzel = win.decorView
        val dichte = bild.resources.displayMetrics.density
        val luft = (12 * dichte).toInt()
        val mindestens = (110 * dichte).toInt()

        fun bildschirmHoehe(): Int =
            if (android.os.Build.VERSION.SDK_INT >= 30)
                win.windowManager.currentWindowMetrics.bounds.height()
            else {
                val m = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                win.windowManager.defaultDisplay.getRealMetrics(m)
                m.heightPixels
            }

        fun anpassen() {
            val ins = androidx.core.view.ViewCompat.getRootWindowInsets(wurzel) ?: return
            val tastatur = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
            val leisten = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            val hoehe = bildschirmHoehe()
            val offen = tastatur > leisten.bottom

            // Lage des Fensters: mit Tastatur oben, sonst mittig
            val attr = win.attributes
            val gewollt = if (offen)
                android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            else android.view.Gravity.CENTER
            if (attr.gravity != gewollt) {
                attr.gravity = gewollt
                attr.y = 0
                win.attributes = attr
                return   // nach dem Umsetzen kommt ein neuer Durchgang
            }

            val hoechstens = (hoehe * 0.38f).toInt()
            val lp = bild.layoutParams ?: return
            val aktuell = if (lp.height > 0) lp.height else bild.height
            val fensterHoehe = wurzel.height
            if (fensterHoehe <= 0) return

            val platz = if (offen) {
                // Oberkante steht fest (oben angedockt): bis knapp ueber die Tastatur
                val ort = IntArray(2)
                wurzel.getLocationOnScreen(ort)
                (hoehe - tastatur - luft) - ort[1]
            } else hoehe - leisten.top - leisten.bottom - 2 * luft

            val neu = (aktuell + platz - fensterHoehe).coerceIn(mindestens, hoechstens)
            if (Math.abs(neu - lp.height) > 2) {
                lp.height = neu
                bild.layoutParams = lp
            }
        }

        wurzel.viewTreeObserver.addOnGlobalLayoutListener { anpassen() }
        // Das Aufgehen der Tastatur loest nicht immer einen Layout-Durchgang
        // aus - deshalb auch auf neue Einschuebe hoeren. Die Standard-
        // Behandlung der Einschuebe bleibt dabei erhalten.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(wurzel) { v, ins ->
            v.post { anpassen() }
            androidx.core.view.ViewCompat.onApplyWindowInsets(v, ins)
        }
    }

    /**
     * Eingabefeld fuer ein Kennzeichen einrichten.
     *
     * [ziffernNachZweitemTrenner]: Nach dem zweiten Leerzeichen (oder
     * Bindestrich) kommt bei einem deutschen Kennzeichen die Zahl - dann
     * stellt die Tastatur von selbst auf Ziffern um. Nach vier Ziffern oder
     * einem weiteren Leerzeichen (fuer E- und H-Kennzeichen) geht sie zurueck
     * auf Buchstaben, ebenso beim Loeschen bis vor den zweiten Trenner.
     * Ausweg fuer jede Tastatur (viele Zifferntastaturen haben keine
     * Leertaste): erneutes Antippen des Feldes holt die Buchstaben zurueck,
     * etwa fuer "M AB 123E".
     * Fuer Versicherungskennzeichen (E-Roller: "123 ABC") abschalten.
     *
     * Umgestellt wird nur der Tastaturtyp (rawInputType), nicht die
     * Eingabepruefung: Buchstaben bleiben im Feld erlaubt.
     */
    fun alsFeld(feld: android.widget.EditText, ziffernNachZweitemTrenner: Boolean = true) {
        val buchstaben = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        feld.inputType = buchstaben
        feld.maxLines = 1
        feld.filters = feld.filters + android.text.InputFilter.AllCaps()
        if (!ziffernNachZweitemTrenner) return

        val ziffern = android.text.InputType.TYPE_CLASS_NUMBER
        val trenner = Regex("""[\s-]+""")
        fun setze(gewollt: Int) {
            if (feld.inputType == gewollt) return
            feld.setRawInputType(gewollt)
            val imm = feld.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            imm?.restartInput(feld)
        }
        fun stelle(text: CharSequence) {
            // Massgeblich ist, was vor dem Cursor steht: wer mitten im
            // Kennzeichen korrigiert, braucht dort Buchstaben
            val cursor = feld.selectionStart.let { if (it < 0) text.length else it }
                .coerceIn(0, text.length)
            val teile = text.subSequence(0, cursor).toString().trimStart().split(trenner)
            // Genau zwei Trenner und dahinter bisher nur (bis zu drei) Ziffern
            val soll = if (teile.size == 3) {
                val zahl = teile[2]
                zahl.length < 4 && zahl.all { it.isDigit() }
            } else false
            setze(if (soll) ziffern else buchstaben)
        }
        stelle(feld.text)
        // Antippen bei offenem Ziffernblock: zurueck auf Buchstaben. Nur wenn
        // das Feld schon den Fokus hatte - der erste Tipp ins Feld bleibt
        // gewoehnliches Hineintippen. false: Cursor setzen usw. laeuft weiter.
        var hatteFokus = false
        feld.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> hatteFokus = feld.hasFocus()
                android.view.MotionEvent.ACTION_UP ->
                    if (hatteFokus && feld.inputType == ziffern) feld.post { setze(buchstaben) }
            }
            false
        }
        feld.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (s != null) stelle(s)
            }
        })
    }


    /**
     * Form, in der ein Kennzeichen an weg.li geht: Grossbuchstaben, Trenner
     * auf ein Leerzeichen zusammengezogen, nichts davor und dahinter. Leere
     * Eingaben werden zu null, denn weg.li kennt "kein Kennzeichen" nur so.
     *
     * Vorher normalisierte jeder Weg fuer sich: Video und Mappe schickten
     * Grossbuchstaben, E-Roller und Anhaenger das, was getippt wurde.
     * Dieselbe Anzeige sah damit je nach Weg anders aus - und der Abgleich
     * mit frueheren Anzeigen lief ins Leere.
     */
    fun fuerVersand(roh: String?): String? = roh
        ?.uppercase(Locale.GERMANY)
        ?.replace(Regex("""\s+"""), " ")
        ?.trim()
        ?.ifEmpty { null }

    /**
     * Kennzeichen aus einer Zeile der Texterkennung, in der Form "M MM 2758" -
     * oder null, wenn die Zeile keins ist.
     *
     * Zwischen Unterscheidungszeichen und Buchstaben sitzt immer die runde
     * Stempel- bzw. HU-Plakette. Die Texterkennung liest sie gern als "O",
     * "o", "0" oder "•" - aus "M•MM 2758" wurde so "MOMM2758". Ein solches
     * Zeichen wird deshalb als Trenner genommen, ein grosses "O" nur dann,
     * wenn ohne es eine gueltige Aufteilung (echtes Kuerzel und 1-2 Buchstaben) bleibt.
     * Vor den Ziffern steht immer ein Leerzeichen; O und I zwischen den
     * Ziffern sind Lesefehler fuer 0 und 1. Das Ortskuerzel muss es geben
     * (Liste des KBA, siehe Ortskuerzel) - "FVV" etwa wird verworfen.
     */
    /**
     * 1.362: Laesst sich eine Lesung ohne erkennbare Luecke ("NDHQ2730") auf
     * mehrere Arten in Kuerzel und Buchstaben teilen (ND HQ oder NDH Q)? Dann
     * muss ein Mensch auf das Schild schauen - die Videosuche liest keine
     * Luecken. Ausgenommen, wenn eine Teilung mit "M" dabei ist: Muenchen ist
     * hier so viel haeufiger, dass die Wahl sicher genug ist ("MMD": M MD).
     */
    fun mehrdeutig(roh: String): Boolean {
        val t = roh.uppercase(Locale.GERMANY).filter { it.isLetterOrDigit() }
        val m = Regex("^([A-ZÄÖÜ]+)([1-9][0-9]{0,3})[EH]?$").matchEntire(t) ?: return false
        val j = m.groupValues[1]
        val kand = (1 until minOf(4, j.length)).filter { p ->
            Ortskuerzel.echt(j.substring(0, p)) != null && (j.length - p) in 1..2
        }
        if (kand.size < 2) return false
        return kand.none { j.substring(0, it) == "M" }
    }

    /**
     * 1.363: Alle gueltigen Aufteilungen einer Lesung ohne Luecken, das
     * wahrscheinlichste Kuerzel zuerst ("TOLA382": TÖL A 382, TO LA 382) -
     * fuer die Vorschlaege in "Bild wählen".
     */
    fun aufteilungen(kz: String): List<String> {
        val t = kz.uppercase(Locale.GERMANY).filter { it.isLetterOrDigit() }
        val m = Regex("^([A-ZÄÖÜ]+)([1-9][0-9]{0,3})([EH]?)$").matchEntire(t) ?: return emptyList()
        val j = m.groupValues[1]
        return (1 until minOf(4, j.length))
            .mapNotNull { p -> Ortskuerzel.echt(j.substring(0, p))?.let { Pair(it, j.substring(p)) } }
            .filter { (_, r) -> r.length in 1..2 }
            .sortedByDescending { vorrang(it.first) }
            .map { (d, r) -> "$d $r ${m.groupValues[2]}${m.groupValues[3]}" }
            .distinct()
    }

    /**
     * 1.372: Musste die Deutung [kz] aus der Lesung [roh] ein Zeichen streichen,
     * das keine Plakette sein kann? Erlaubt sind: eine 0 (die Plakette), O, Q, C
     * und E (so wird die runde Plakette gern gelesen), ein D vorn (EU-Band),
     * 0 als O und Umlaute. Gestrichen wurde etwas anderes - etwa das D bei
     * "AADU027" (ungarisch AA DU-027, gedeutet als "AA UO 27") -, dann ist das
     * Ergebnis fraglich: pruefen lassen.
     */
    fun umgedeutet(roh: String, kz: String): Boolean {
        fun n(s: String) = s.uppercase(Locale.GERMANY).replace('Ä', 'A').replace('Ö', 'O').replace('Ü', 'U')
            .replace('l', 'I').filter { it.isLetterOrDigit() }
        val r = n(roh); val k = n(kz)
        if (r == k) return false
        var j = 0
        for ((i, c) in r.withIndex()) {
            val passt = j < k.length && (c == k[j] || (c == '0' && k[j] == 'O') || (c == 'O' && k[j] == '0') || (c == 'I' && k[j] == '1'))
            when {
                passt -> j++
                c == '0' || c in "OQCE" || (i == 0 && c == 'D') -> {}
                else -> return true
            }
        }
        return j != k.length
    }

    /** 1.372: Rohlesung lesbar gruppiert - Buchstaben, dann Ziffern ("AADU 027") */
    fun rohForm(roh: String): String {
        val t = roh.uppercase(Locale.GERMANY).filter { it.isLetterOrDigit() }
        val m = Regex("^([A-ZÄÖÜ]+)([0-9]+)([A-ZÄÖÜ]*)$").matchEntire(t) ?: return t
        return listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3]).filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun ausTexterkennung(roh: String): String? {
        // Kleines "l" ist auf dem Schild immer ein I: die FE-Schrift kennt nur
        // Grossbuchstaben, ein echtes L hat seinen Fuss und wird als "L" gelesen.
        // Ohne das wurde "M II 4662" (gelesen "M lI") zu "M LI 4662".
        val t = roh.replace('l', 'I').replace(Regex("""[•·°●◦○⊙@*o]"""), " ")
            .replace(Regex("""[-:.,_]"""), " ")
            .uppercase(Locale.GERMANY)
            .replace(Regex("""[^A-ZÄÖÜ0-9 ]"""), "")
            .replace(Regex(""" +"""), " ")
            .trim()
        // Eine Nummer beginnt nie mit 0: Das "0" vor den Ziffern ist ein O (LA J0 528 = LA JO 528)
        // E (Elektro) / H (Oldtimer) steht auf dem Schild mit Abstand hinter der
        // Zahl - die Texterkennung liefert dann "BN A 5204 E". Vorher passte nur
        // "4708E", und das Schild galt trotz richtiger Lesung als nicht erkannt.
        val m = Regex("""^(.*?) ?([1-9][\dOI]{0,3}) ?([EH]?)$""").matchEntire(t) ?: return null
        val zahl = m.groupValues[2].replace('O', '0').replace('I', '1')
        val eh = m.groupValues[3]
        if (!zahl.all { it.isDigit() }) return null
        // Eine 0 ist nur im ersten Wort eine Plakette (zwischen Ortskuerzel und Buchstaben, mit
        // mindestens einem Buchstaben dahinter). Hinter der ersten Luecke ist jede 0 ein O.
        val gruppe = m.groupValues[1]
        val kopf = gruppe.substringBefore(' ')
        val kopfOhne = buildString {
            for ((i, c) in kopf.withIndex()) {
                append(if (c == '0') { if (i in 1..3 && i < kopf.length - 1) ' ' else 'O' } else c)
            }
        }
        val rest = if (' ' in gruppe) gruppe.substringAfter(' ').replace('0', 'O') else ""
        val vorn = if (rest.isEmpty()) kopfOhne else "$kopfOhne $rest"
        if (vorn.any { it != ' ' && it !in 'A'..'Z' && it !in "ÄÖÜ" }) return null
        var teile = vorn.split(' ').filter { it.isNotEmpty() }
        // EU-Band links - aber "D AB 12" ist Duesseldorf, daher nur bei drei Teilen
        if (teile.size >= 3 && teile[0] == "D") teile = teile.drop(1)
        // "ZONE 30" auf dem Tempo-30-Schild
        if (teile.firstOrNull()?.startsWith("ZONE") == true) return null
        // Nur echte Ortskuerzel (Liste des KBA), dahinter ein oder zwei Buchstaben
        // 1.363: auch mit Umlaut ("TOL" ist TÖL - die Videosuche liest keine Umlaute)
        fun gut(d: String, r: String) = Ortskuerzel.echt(d) != null && r.length in 1..2 && r.all { it.isLetter() }
        fun form(d: String, r: String) = "${regional(Ortskuerzel.echt(d) ?: d)} $r $zahl$eh"
        if (teile.size == 2 && gut(teile[0], teile[1])) return form(teile[0], teile[1])
        val j = teile.joinToString("")
        // Ohne erkennbare Luecke: nur eine Aufteilung mit echtem Kuerzel -
        // die nehmen. Mehrere ("MMM": M MM oder MM M) - die wahrscheinlichere.
        // Keine - dann war es kein Kennzeichen oder falsch gelesen.
        val teilungen = (1 until minOf(4, j.length)).filter { p -> gut(j.substring(0, p), j.substring(p)) }
        // Plakette als "O" - aber nur, wenn es ohne Streichen keine gueltige
        // Aufteilung gibt: "RO J 274" ist schon so gueltig und bleibt (vorher
        // wurde daraus "R J 274"). Ob ein O sichtbar kleiner oder bunt ist,
        // hat ohnePlaketteAlsZeichen schon anhand der Zeichenboxen entschieden.
        if (teilungen.isEmpty()) {
            if (teile.size == 3 && teile[1] in setOf("O", "Q") && gut(teile[0], teile[2]))
                return form(teile[0], teile[2])
            for (p in 1 until minOf(4, j.length)) {
                if ((j[p] == 'O' || j[p] == 'Q') && gut(j.substring(0, p), j.substring(p + 1)))
                    return form(j.substring(0, p), j.substring(p + 1))
            }
        }
        if (teilungen.size == 1) return form(j.substring(0, teilungen[0]), j.substring(teilungen[0]))
        // Mehrdeutig oder keine Aufteilung: Hat die Texterkennung die runde Plakette als
        // Buchstaben gelesen ("M•GS" -> "MEGS"), faellt ein Zeichen hinter dem Kuerzel weg.
        // Gewaehlt wird die Aufteilung, deren Kuerzel hier am wahrscheinlichsten ist
        // (Muenchen und Umland vor dem Rest) - nur bei klarem Vorsprung.
        // Auch hier nur, wenn es ohne Streichen keine Aufteilung gibt - bei mehreren
        // ("MSD": M SD oder MS D) entscheidet unten das wahrscheinlichere Kuerzel,
        // sonst wurde aus "M SD 8417" wieder "M D 8417".
        val ohnePlakette = if (j.length < 4 || teilungen.isNotEmpty()) emptyList() else (1 until minOf(4, j.length - 1))
            .filter { p -> gut(j.substring(0, p), j.substring(p + 1)) }
            .map { p -> p to vorrang(Ortskuerzel.echt(j.substring(0, p)) ?: "") }
        val beste = ohnePlakette.maxByOrNull { it.second }
        // Nur EINE Stelle, an der das Streichen ein gueltiges Kennzeichen ergibt:
        // die nehmen, auch bei seltenem Kuerzel ("MUCHEG" -> nur "MUC EG")
        if (beste != null && ohnePlakette.size == 1) return form(j.substring(0, beste.first), j.substring(beste.first + 1))
        if (beste != null && beste.second >= 2 && ohnePlakette.count { it.second == beste.second } == 1)
            return form(j.substring(0, beste.first), j.substring(beste.first + 1))
        if (teilungen.isEmpty()) return null
        // Ein Kennzeichen hat immer zwei Leerzeichen (Kuerzel, Buchstaben, Ziffern) - "MEGS 3197"
        // gibt es nicht. Bleiben mehrere Aufteilungen, gilt die mit dem wahrscheinlicheren Kuerzel,
        // bei Gleichstand die mit dem kuerzeren (dann stehen zwei Buchstaben dahinter).
        val p = teilungen.sortedWith(compareBy({ -vorrang(Ortskuerzel.echt(j.substring(0, it)) ?: "") }, { it })).first()
        return form(j.substring(0, p), j.substring(p))
    }

    /**
     * Leicht verwechselte Buchstaben im Kuerzel. Ergibt genau EIN Tausch ein
     * Kuerzel aus Muenchen und Umland, wo sonst eines von weit her stuende,
     * gilt das naehere: Ein unscharfes "WOR" (Wolfratshausen) wurde als "HOR"
     * (Horb am Neckar) gelesen. Nur bei dreistelligen Kuerzeln - die
     * zweistelligen wie ES, HB, MS, WÜ sind auch hier haeufig und bleiben.
     * Betroffen sind damit nur seltene: HOR, NOR, WUR -> WOR; DAN -> DAH;
     * KEM -> KEH.
     */
    private val verwechselt = mapOf(
        'H' to "WNM", 'W' to "HMN", 'N' to "MHW", 'M' to "NWH",
        'O' to "DQ", 'D' to "O", 'Q' to "O", 'E' to "F", 'F' to "E",
        'B' to "E", 'U' to "O", 'C' to "G", 'G' to "C", 'I' to "L", 'L' to "I")

    fun regional(k: String): String {
        if (k.length != 3 || vorrang(k) >= 2) return k
        val kandidaten = LinkedHashSet<String>()
        for (i in k.indices) for (z in verwechselt[k[i]] ?: "") {
            val neu = k.substring(0, i) + z + k.substring(i + 1)
            if (Ortskuerzel.gibt(neu) && vorrang(neu) >= 2) kandidaten.add(neu)
        }
        return kandidaten.singleOrNull() ?: k
    }

    /** Wie wahrscheinlich ist dieses Ortskuerzel hier? 3 = Muenchen, 2 = Umland, 1 = sonst */
    fun vorrang(k: String): Int = when (k) {
        "M" -> 3
        // MUC: Landkreis Muenchen
        "MUC", "FS", "DAH", "EBE", "ED", "FFB", "STA", "WOR", "TÖL", "MB", "RO", "AIB", "LL", "GAP", "TS", "PAF", "ND", "A", "IN", "KE",
        // weiteres Ober- und Niederbayern, dazu angrenzende Landkreise in Schwaben (MN, OAL, WM) und der
        // Oberpfalz (NM): bei Streit zwischen zwei Aufteilungen eher von hier
        "LA", "BGL", "AÖ", "MÜ", "WS", "DEG", "PA", "REG", "SR", "KEH", "FRG", "VIT", "NM", "EI", "PAN", "MN", "OAL", "WM", "MM" -> 2
        else -> 1
    }

    /** Vergleichsform ohne Trenner, damit "M-DS 4825" und "MDS4825" gleich sind */
    fun schluessel(kz: String) = kz.uppercase(Locale.GERMANY).filter { it.isLetterOrDigit() }

    /**
     * Datum aller eigenen Anzeigen mit diesem Kennzeichen, neueste zuerst.
     * Quelle ist der weg.li-Datenbestand, den auch das Dashboard verwendet.
     */
    fun fruehereAnzeigen(rohJson: String, kz: String): List<String> {
        val key = schluessel(kz)
        if (key.isEmpty()) return emptyList()
        val arr = liste(rohJson) ?: return emptyList()
        val ein = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        val aus = SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY)
        val treffer = ArrayList<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val n = arr.optJSONObject(i) ?: continue
            if (schluessel(n.optString("registration")) != key) continue
            val d = try { ein.parse(n.optString("start_date").take(19)) } catch (e: Exception) { null }
                ?: continue
            treffer.add(Pair(d.time, aus.format(d)))
        }
        return treffer.sortedByDescending { it.first }.map { it.second }
    }

    private fun liste(rohJson: String): JSONArray? = try {
        val t = rohJson.trim()
        if (t.startsWith("[")) JSONArray(t) else JSONObject(t).optJSONArray("notices")
    } catch (e: Exception) {
        null
    }

    /**
     * Text fuers Kommentarfeld der neuen Anzeige. Ohne Vorgeschichte kommt
     * bewusst nichts ins Feld - eine Zeile "bisher nicht angezeigt" waere fuer
     * die Behoerde ohne Wert.
     */
    fun hinweis(daten: List<String>): String? {
        if (daten.isEmpty()) return null
        return "Wiederholungstäter. Bereits ${daten.size} Mal auffällig am " +
            daten.joinToString(", ") + "."
    }
}
