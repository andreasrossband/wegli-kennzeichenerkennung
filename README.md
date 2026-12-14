# Kennzeichenerkennung aus dem Wegli-Melder

Erkennung deutscher Kfz-Kennzeichen in Fotos und Dashcam-Videos – komplett
offline auf dem Android-Handy. Herausgelöst aus der App **Wegli-Melder**, mit
der Falschparker an [weg.li](https://www.weg.li) gemeldet werden.

Kein selbst trainiertes Modell: zwei offene Netze (Finden, Lesen) plus Googles
ML Kit, darüber eine eigene Regelschicht für deutsche Kennzeichen. Die Regeln
sind über viele Monate an echten Fehllesungen gewachsen – sie sind der
eigentliche Kern dieses Codes.

## Aufbau

| Datei | Aufgabe |
|---|---|
| `KzSuche.kt` | Videobilder: Kennzeichen **finden** (YOLOv9-tiny, 640×640) und **lesen** (fast-plate-ocr, 128×64). ONNX Runtime mit XNNPACK, arbeitet direkt auf dem NV21-Bild des Decoders. |
| `KzLeser.kt` | Fotos: Lesen mit ML Kit Text Recognition in zwei Durchgängen (ganzes Bild, dann das Schild allein ohne Plaketten), EU-Band-Suche, Kachelsuche, Plaketten-, Q- und Rahmenregeln, Versicherungskennzeichen. |
| `Kennzeichen.kt` | Deutung einer Lesung als deutsches Kennzeichen (`M AB 1234`), Aufteilungen, Mehrdeutigkeit, Verwechsler, Normalform, Abgleich mit früheren Anzeigen. |
| `Ortskuerzel.kt` | Gültige Unterscheidungszeichen (Liste des KBA). |
| `FotoAnsicht.kt` | Nur der Ergebnistyp `KzErgebnis` (in der App steckt dort noch Bildschirmlogik). |
| `einbindung/VideoSuche.kt` | So nutzt die App die Erkennung im Video: Spuren über mehrere Frames, Abstimmung, „sicher“-Regel. **Nicht eigenständig** – hängt an App-Klassen (Mappe, Abschnitte, Decoder). Zum Nachlesen und Übernehmen der Logik. |
| `einbindung/Fremdschilder.kt` | Fremde Kennzeichen auf einem Beweisfoto finden und verpixeln, das eigene stehen lassen. Ebenfalls an App-Klassen gebunden. |

Paketname ist der der App (`com.rossband.falschparkermelder`) – zum Einbinden
gern umbenennen.

### Abhängigkeiten (build.gradle)

```gradle
implementation 'com.microsoft.onnxruntime:onnxruntime-android:1.20.0'
implementation 'com.google.android.gms:play-services-mlkit-text-recognition:19.0.1'
implementation 'org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1'
implementation 'androidx.exifinterface:exifinterface:1.3.7'
```

### Modelle

Die beiden ONNX-Dateien liegen **nicht** in diesem Repository (siehe
`THIRD_PARTY.md`). `KzSuche` erwartet sie unter `assets/`:

- `kz_finder.onnx` – Kennzeichen-Detektor aus
  [open-image-models](https://github.com/ankandrew/open-image-models),
  YOLOv9-tiny „license-plate-end2end“, Eingang `images` [1, 3, 640, 640]
  float, Ausgang [batch, 7] = x1, y1, x2, y2, Klasse, Güte (im 640er-Bild mit
  Letterbox-Rand).
- `kz_leser.onnx` – Kennzeichen-OCR aus
  [fast-plate-ocr](https://github.com/ankandrew/fast-plate-ocr), globales
  Modell: Eingang [n, 64, 128, 3] uint8 RGB, Ausgang [n, 9, 37] = 9
  Zeichenplätze mit je 37 Wahrscheinlichkeiten (0–9, A–Z, Füllzeichen).

## Die Regeln

### Format und Deutung

- Ein deutsches Kennzeichen ist **Ortskürzel – 1 bis 2 Buchstaben – 1 bis 4
  Ziffern**, optional `E` (Elektro) oder `H` (Oldtimer) dahinter. Es gibt
  immer genau zwei Trennstellen; „MEGS 3197“ gibt es nicht.
- Das Ortskürzel muss es geben (KBA-Liste). „FVV“ wird verworfen, „ZONE 30“
  vom Tempo-30-Schild ebenso.
- Normalform für weg.li: Großbuchstaben, Trenner zu einem Leerzeichen,
  leere Eingabe = kein Kennzeichen.
- Eine Nummer beginnt nie mit 0: `LA J0 528` → `LA JO 528`. Hinter der ersten
  Lücke ist jede 0 ein O, jedes I zwischen Ziffern eine 1.
- Kleines `l` ist immer ein `I` – die FE-Schrift kennt nur Großbuchstaben.
- Umlaute: Die Videosuche liest keine, `TOL` wird als `TÖL` gedeutet.
- EU-Band links („D“) wird nur bei drei Teilen gestrichen – `D AB 12` ist
  Düsseldorf.

### Plaketten und Lücken

- Zwischen Ortskürzel und Buchstaben sitzen die runden Plaketten (HU,
  Landeswappen). Die Texterkennung liest sie als `O`, `o`, `0`, `•`, `S`, `8`,
  `&`. Ein solches Zeichen gilt als Trenner – ein großes `O` aber nur, wenn
  ohne es keine gültige Aufteilung bleibt (`RO J 274` bleibt).
- **Farbe:** Plaketten sind bunt, Buchstaben schwarz auf weiß. Bunte Zeichen
  werden als Plakette erkannt, unabhängig davon, als welches Zeichen sie
  gelesen wurden. Im zweiten Durchgang werden Plaketten und EU-Band weiß
  gemacht, das Schild in Graustufen auf ~100 px Zeichenhöhe vergrößert.
- **Lücke:** Fehlt die Plakettenlücke (alle Zeichen vor der Zahl im normalen
  Abstand), ist eines davon die Plakette – das, nach dessen Wegfall ein
  echtes Kürzel mit 1–2 Buchstaben bleibt. Ein echtes `MS BB` hat seine
  Lücke hinter dem S und bleibt.
- Nachts sind Plaketten oft grau. Widersprechen sich zwei Lesungen genau an
  der Stelle hinter dem Kürzel (`M SD 4073` / `M AD 4073`), ist dort die
  Plakette → `M D 4073`.
- `MS NG 5106`: eine als S gelesene Plakette am M – ein M-Kennzeichen mit zwei
  Buchstaben ist hier viel häufiger als Münster, also das S streichen.

### Mehrdeutigkeit

- Ohne erkennbare Lücke (`NDHQ2730`) gibt es oft mehrere Aufteilungen
  (`ND HQ`, `NDH Q`). Dann muss ein Mensch schauen – außer eine Teilung mit
  `M` ist dabei (München ist mit Abstand am häufigsten: `MMD` → `M MD`).
- Bei mehreren Aufteilungen gewinnt das wahrscheinlichere Kürzel:
  3 = München, 2 = Umland und angrenzendes Ober-/Niederbayern, Schwaben,
  Oberpfalz, 1 = Rest; bei Gleichstand das kürzere Kürzel.
- **Umgedeutet:** Musste die Deutung ein Zeichen streichen, das keine
  Plakette sein kann (erlaubt: 0, O, Q, C, E, ein D vorn), ist das Ergebnis
  fraglich – etwa ausländische Schilder (`AADU027`, ungarisch). Nie „sicher“,
  die Rohlesung wird als Alternative angeboten.
- Verwechsler im Kürzel: Ergibt genau ein Buchstabentausch ein Kürzel aus
  München/Umland statt eines fernen, gilt das nähere (`HOR` → `WOR`,
  `DAN` → `DAH`, `KEM` → `KEH`). Nur bei dreistelligen Kürzeln.

### Zeichen und Rahmen

- **Q statt O:** Die Kennzeichenschrift hat ein Q mit Schwanz unten rechts;
  ML Kit liest es fast immer als O. Gezählt werden dunkle Punkte im unteren
  Viertel rechts gegen links.
- **Rahmenkante:** Bei schrägen Fotos liest die Texterkennung den Rand des
  Kennzeichenhalters als `1`/`I`. Schmal und deutlich höher als die Schrift →
  entfernt.

### Suche im Foto

- Zwei Durchgänge: ganzes Bild, dann das gefundene Schild allein,
  vergrößert und ohne Plaketten. Es gilt der zweite – außer er fand keine
  Trennung, der erste schon.
- Schmale Ausschnitte werden auf 1200 px Breite hochgerechnet.
- **EU-Band-Suche:** ohne Texterkennung die Schildform finden (blaues Band,
  höher als breit, rechts helle Fläche mit dunkler Schrift), großzügig
  ausschneiden, lesen; notfalls gedreht.
- **Kachelsuche:** findet das ganze Foto nichts, 3 × 2 überlappende Kacheln
  einzeln lesen – ein Schild liegt so immer ganz in einer Kachel.
- Hineingezoomt: Ausschnitt **und** ganzes Foto lesen; es gilt die Lesung,
  bei der sich beide Durchgänge einiger sind (nachts verwischt ein
  vergrößerter Ausschnitt oft).
- **Versicherungskennzeichen** (Roller, E-Scooter): drei Zeichen mit
  mindestens einer Ziffer über drei Buchstaben (`471 DZV`), Kleindruck wie
  „GDV 2026“ ausgenommen.

### Video (einbindung/VideoSuche.kt)

- Treffer desselben Fahrzeugs über mehrere Frames zu einer Spur verbinden;
  unlesbare Treffer am Rand werden Spuren zugeordnet.
- Lesung per gewichteter Abstimmung, gültige Kennzeichen zählen 1,5-fach.
  Eine um ein Zeichen längere, sonst gleiche Lesung gewinnt, wenn sie
  wenigstens halb so viele Stimmen hat (das letzte Zeichen wird gern
  verschluckt).
- **„Sicher“** nur, wenn: gültiges Format, mindestens zwei übereinstimmende
  Lesungen, eine davon mit ≥ 0,95 Zuverlässigkeit, nicht mehrdeutig, nicht
  umgedeutet. Alles andere geht zur Prüfung an den Menschen.
- Beweisfoto: das größte Schild unter den noch scharfen, gut gelesenen Frames.

### Fremde Kennzeichen (einbindung/Fremdschilder.kt)

- Ist das eigene Schild bekannt (Lage oder Lesung), wird nur verpixelt,
  wenn es auf dem Foto wiedergefunden wird. Widerspricht sich etwas, wird
  nichts verpixelt. Nur wenn nichts bekannt ist, gilt das größte, mittigste
  Schild als das eigene.

## Lizenz

Der Code steht unter der MIT-Lizenz (siehe `LICENSE`). Fremdkomponenten:
`THIRD_PARTY.md`.
