# Intent: Bloque 3D — Velocidad STT, Auto-Detención por Silencio y UX Flotante Refinada

- **Estado**: `en_progreso`
- **Riesgo**: `Medio` — *Motivo*: ajusta la estrategia de segmentación por familia de motor (`WHISPER` vs `MOONSHINE`), el número de hilos CPU en `sherpa-onnx`, añade detección de fin de habla (auto-stop) en `:core`/grabador y refina la UX del botón flotante (tamaño, opacidad por defecto, etiqueta dinámica y confirmación de `✕`). No modifica permisos, seguridad de campos sensibles ni almacenamiento de claves.
- **Ruta y Estrategia**: `Con flujo` · `Tests formales`

## Problema
- Tras el Bloque 3C, el segmentador cortaba todo audio cada `10–20 s` (objetivo `15 s`) tanto en Whisper como en Moonshine. Como Whisper siempre rellena cada trozo a una ventana fija de `30 s`, esto duplicó las pasadas del encoder y ralentizó la transcripción, además de mostrar contadores `1/4, 2/4…` que el usuario percibe como lentos y técnicos.
- `SherpaOnnxSttEngine` estaba limitado a `2` hilos CPU fijos, desaprovechando procesadores móviles modernos.
- El usuario quiere que el dictado pueda detenerse automáticamente al terminar de hablar (silencio continuo) manteniendo la opción manual.
- El círculo flotante (`50 dp`, `30%` opacidad por defecto) resulta algo grande y demasiado tenue; además, tocar `✕` por error al intentar detener una grabación descartaba el dictado sin pedir confirmación.

## Métrica base (antes de editar)
- **Pasadas Whisper (audio 25 s de habla)**: `2` segmentos (`15 s + 10 s`) → `2` pasadas de 30 s.
- **Pasadas Whisper (audio 50 s de habla)**: `3–4` segmentos (`≤ 20 s`) → `3–4` pasadas de 30 s.
- **Pasadas Moonshine (audio 45 s de habla)**: `3` segmentos (cortado innecesariamente pese a no tener límite de 30 s).
- **Hilos STT (`sherpa-onnx`)**: `2` hilos fijos.
- **Círculo flotante en reposo**: `50 dp`, opacidad por defecto `0.30f` (`30%`), cancelación `✕` en 1 toque sin confirmación.

## Resultado esperado (hipótesis)
- Whisper procesa audios `≤ 30 s` en **1 sola pasada** y audios `> 30 s` en trozos de `~28 s` (tope `30 s`) cortados en pausas naturales, manteniendo el filtro anti-bucle; Moonshine **no se fragmenta** por límite de tiempo.
- `sherpa-onnx` usa hasta `4` hilos CPU (`availableProcessors.coerceIn(1, 4)`), reduciendo el tiempo de transcripción en dispositivos reales sin saturar núcleos de ahorro ni bloquear la UI.
- La grabación se detiene y transcribe automáticamente tras `2,0 s` de silencio continuo después de hablar (configurable en ajustes y combinable con detención manual).
- El círculo flotante mide `42 dp` con `40%` de opacidad por defecto, muestra textos dinámicos sin fracciones (`Transcribiendo…` → `Procesando…` → `Casi listo…`) y pide confirmación inline al pulsar `✕` sin robar el foco ni cerrar Gboard.

## Usuarios, sistemas y restricciones
- **Afectados**: `:core` (`AudioPauseSegmenter`, `OfflineTranscriptionController`, nuevo `EndOfSpeechDetector`, `GlobalDictationCoordinator`) y `:app` (`SherpaOnnxSttEngine`, `AndroidAudioRecorder`, `DictaSessionController`, `FloatingDictationService`, `MainActivity`, `strings.xml`).
- **Restricciones**: STT 100% local, cero telemetría, cero logs con texto dictado, cero UI de cronómetro en la app, bloqueo estricto en campos sensibles (contraseña/PIN/OTP), compatibilidad con Gboard (`FLAG_NOT_FOCUSABLE`) y sin `android.*` en `:core`.

## Preguntas abiertas resueltas
1. **Corte de audio por modelo**: sin cortes en Whisper si dura `≤ 30 s`; si dura `> 30 s`, corte en pausa más cercana a `~28 s` (máx. `30 s`). En Moonshine, **no cortar nunca** por tiempo.
2. **Hilos CPU**: `4` hilos (acotado a `1..4` según núcleos disponibles).
3. **Medición de tiempos**: validación mediante tests automatizados en el entorno de desarrollo, **sin** añadir cronómetro visible en la app.
4. **Progreso en píldora**: sin contadores `1/4, 2/4…`; etiqueta dinámica fluida (`Transcribiendo…` / `Procesando…` / `Casi listo…`).
5. **Auto-detención por silencio**: `2,0 s` por defecto, ajustable en ajustes, manteniendo el toque manual.
6. **Prevención de cancelación accidental**: `✕` pide confirmación (inline de 2 toques sin robar foco a Gboard).
7. **Apariencia flotante**: círculo de `42 dp` y opacidad predeterminada de `40%`; el modelo activo sigue eligiéndose en ajustes.
