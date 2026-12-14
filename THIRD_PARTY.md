# Fremdkomponenten

| Komponente | Zweck | Herkunft | Lizenz |
|---|---|---|---|
| fast-plate-ocr | Modell `kz_leser.onnx` (Kennzeichen lesen) | https://github.com/ankandrew/fast-plate-ocr | MIT |
| open-image-models | Modell `kz_finder.onnx` (Kennzeichen finden, YOLOv9-tiny) | https://github.com/ankandrew/open-image-models | MIT (Projekt) – das Netz beruht auf YOLOv9; Lizenz der Gewichte vor einer Weitergabe prüfen |
| ONNX Runtime | Ausführen der Modelle | https://github.com/microsoft/onnxruntime | MIT |
| ML Kit Text Recognition | Texterkennung in Fotos | Google Play Services | Google-Nutzungsbedingungen (nicht Teil dieses Repos) |

Die Modelldateien selbst sind nicht enthalten. Sie stammen aus den beiden
Projekten oben; die App legt sie als `assets/kz_finder.onnx` und
`assets/kz_leser.onnx` ab.
