package com.rossband.falschparkermelder

/**
 * Auszug aus der App: nur der Ergebnistyp, den [KzLeser.liesFuerAnsicht]
 * zurueckgibt. In der App enthaelt FotoAnsicht noch die Bildschirmlogik.
 */
object FotoAnsicht {
    class KzErgebnis(val fund: String?, val roh: CharSequence, val imAusschnitt: Boolean,
                     val ausschnittVersucht: Boolean, val alternative: String? = null)
}
