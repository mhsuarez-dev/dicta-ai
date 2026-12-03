# Plan: Bloque 3C — Pegado Real en Editores/Audios Largos y Anti-Bucle Whisper Tiny

- **Origen**: `./spec.md` · **Estado**: `cerrada (sin /revisar)`

## Diseño técnico y alcance
- **Contrato técnico**:
  - `NodeFieldInspector.inspect(raw)`: **altera comportamiento** — devuelve `preferPasteInsertion = raw.isEditable && !sensitive` (ya no exige `raw.supportsPasteAction` previo al copiado). Mantiene `existingText = null` y `preferPasteInsertion = false` si `isSensitive` o `!isEditable`.
  - `DictaAccessibilityService.performPasteAtCursor(expected)`: llama `runCatching { focused.refresh() }` antes de `focused.performAction(ACTION_PASTE)`.
  - `GlobalDictationModels.kt`: **altera tipo** — `FloatingDictationState.Transcribing` pasa de `data object` a `data class Transcribing(val completedChunks: Int = 0, val totalChunks: Int = 0)`.
  - `GlobalDictationCoordinator.kt`: **altera comportamiento en pérdida de foco, progreso y tiempo de respaldo** — `CLIPBOARD_CLEAR_DELAY_MS = 60_000L` (`60 s`, aprobado por usuario; `PASTE_CLIPBOARD_CLEAR_DELAY_MS` sigue en `1_200L`), propaga `onProgress(completed, total)` hacia `FloatingDictationState.Transcribing(completed, total)` (resguardado por `token == sessionGeneration`); ante `currentSnapshot == null || !currentSnapshot.isEditable` (pérdida de foco no sensible) copia al portapapeles (`copySensitive` + `scheduleClearAfter(60_000L, text)`) y muestra `"Foco perdido; copiado 60 s y guardado en historial."`. Mantiene intactos los bloqueos en `isSensitive == true` y en cambio a otra app/otro campo editable distinto (`T5`).
  - `AndroidClipboardFallback.kt`: **altera constante por defecto** — `ClipboardClearScheduler.DEFAULT_CLEAR_DELAY_MS = 60_000L`.
  - `AudioPauseSegmenter` (`dev.dictaai.core.stt`): objeto JVM puro (2 pasadas en streaming, ~1,3 MB pico de RAM) con `planSegments(frameRms, ...)` y `readSegments(pcmPath, maxSamples, ...)` — objetivo `240_000` muestras (`15 s`), búsqueda `160_000..320_000` (`10..20 s`), tope duro `320_000` (`20 s`), silencio RMS `< 0.008f`, margen `4_000` muestras (`250 ms`).
  - `WhisperRepetitionCleaner` (`dev.dictaai.core.stt`): objeto JVM puro con `clean(text: String): String` — colapsa n-gramas de `1..12` palabras repetidos `≥ 3` veces consecutivas (y prefijo truncado al cierre del bucle) a `1` ocurrencia, preservando repeticiones de `2` veces.
  - `OfflineTranscriptionController.kt`: cuando `chunkSamples >= 16_000` usa `AudioPauseSegmenter.readSegments(...)`; cuando `chunkSamples < 16_000` conserva `Pcm16ChunkReader.readChunks(...)`. Aplica `WhisperRepetitionCleaner.clean(...)` por segmento y al texto unido final.
  - `FloatingDictationService.kt`: añade helper testeable `OverlayTranscribingPolicy` (`shouldDispatchPrimaryTap(state): Boolean`, `formatTranscribingLabel(completedChunks, totalChunks, baseLabel, progressFormatter): String`), muestra `cancelBtn` (`✕`) durante `Transcribing` e ignora toques accidentales en la etiqueta principal.
- **Archivos permitidos**:
  - `core/src/main/kotlin/dev/dictaai/core/stt/AudioPauseSegmenter.kt` *(nuevo)*
  - `core/src/main/kotlin/dev/dictaai/core/stt/WhisperRepetitionCleaner.kt` *(nuevo)*
  - `core/src/main/kotlin/dev/dictaai/core/stt/OfflineTranscriptionController.kt`
  - `core/src/main/kotlin/dev/dictaai/core/dictation/GlobalDictationModels.kt`
  - `core/src/main/kotlin/dev/dictaai/core/dictation/GlobalDictationCoordinator.kt`
  - `app/src/main/kotlin/dev/dictaai/accessibility/NodeFieldInspector.kt`
  - `app/src/main/kotlin/dev/dictaai/accessibility/DictaAccessibilityService.kt`
  - `app/src/main/kotlin/dev/dictaai/overlay/AndroidClipboardFallback.kt`
  - `app/src/main/kotlin/dev/dictaai/overlay/FloatingDictationService.kt`
  - `app/src/main/kotlin/dev/dictaai/MainActivity.kt`
  - `app/src/main/res/values/strings.xml`
- **Patrón**: `core/src/main/kotlin/dev/dictaai/core/stt/Pcm16ChunkReader.kt`, `app/src/main/kotlin/dev/dictaai/overlay/FloatingDictationService.kt` (`OverlayAppearancePolicy`).
- **Tests existentes del área**:
  - `core/src/test/kotlin/dev/dictaai/core/stt/Pcm16ChunkReaderTest.kt`
  - `core/src/test/kotlin/dev/dictaai/core/stt/OfflineTranscriptionControllerTest.kt`
  - `core/src/test/kotlin/dev/dictaai/core/stt/OfflineTranscriptionReviewFixesTest.kt`
  - `core/src/test/kotlin/dev/dictaai/core/dictation/GlobalDictationCoordinatorTest.kt`
  - `core/src/test/kotlin/dev/dictaai/core/dictation/WebPasteInsertionTest.kt`
  - `app/src/test/kotlin/dev/dictaai/accessibility/NodeFieldInspectorTest.kt`
  - `app/src/test/kotlin/dev/dictaai/accessibility/WebEditorInspectionTest.kt`
  - `app/src/test/kotlin/dev/dictaai/overlay/FloatingUxAndKeepPasteTest.kt`
  - `app/src/test/kotlin/dev/dictaai/overlay/DictationGlobalSecurityAndSessionTest.kt`
- **Riesgos y Seguridad**:
  - Cero `android.*` en `:core`, cero logs con texto dictado, cero escritura al portapapeles en campos sensibles (`isSensitive == true`) ni en cambio a otra app/campo editable.
  - Segmentador en 2 pasadas streaming (~1,3 MB pico) para gama media-baja; nunca en hilo UI; actualizaciones `MutableStateFlow` siempre con `.update {}`.
- **Setup**: `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug` · **Skill**: ninguna adicional.

## Orden de trabajo (≤ 5 pasos)
1. [x] `T1` — Implementar `AudioPauseSegmenter` + `WhisperRepetitionCleaner` e integrarlos en `OfflineTranscriptionController` (`:core`) · Ancla: `b38638d` · Impl: `defea2e`
2. [x] `T2` — Actualizar `FloatingDictationState.Transcribing(completedChunks, totalChunks)`, `GlobalDictationCoordinator` (progreso + rescate portapapeles `60 s` en pérdida de foco) y `AndroidClipboardFallback` (`60 s`) · Ancla: `b38638d` · Impl: `defea2e`
3. [x] `T3` — Priorizar `ACTION_PASTE` en `NodeFieldInspector` para todo editable no sensible y refrescar nodo en `DictaAccessibilityService.performPasteAtCursor` · Ancla: `b38638d` · Impl: `defea2e`
4. [x] `T4` — Mostrar progreso `X/Y` y botón `✕` seguro durante `Transcribing` en `FloatingDictationService`, `MainActivity` y `strings.xml` · Ancla: `b38638d` · Impl: `defea2e`
5. [x] `T5` — Ejecutar suite completa (`:core:test`, `:app:testDebugUnitTest`, `:app:assembleDebug`, `:app:lintDebug`) y cerrar con `verificar-cierre.mjs` · Ancla: `b38638d` · Impl: `defea2e`

## Trazabilidad (`G4`) y Evidencia Real (Tests elegidos en Pausa 3)

| Criterio | Test y método aprobado (en llano) | Estado |
| :--- | :--- | :--- |
| `C1` | `T1` — Unitario `NodeFieldInspector` (Keep con `supportsPasteAction=false` → `preferPasteInsertion=true`, bloqueo sensible) + `GlobalDictationCoordinator` (pérdida de foco `null`/no editable → copia `60 s` + historial; contraseña/otra app sin copiar) | `VERDE` |
| `C2` | `T2` + `T3` — PCM16 sintético real en archivo temporal (`AudioPauseSegmenter` corta en pausas `10–20 s`, habla continua `≤ 20 s`, silencio puro → `NoSpeechDetected`) + unitario `WhisperRepetitionCleaner` (colapsa bucles `≥ 3` y cola truncada, preserva `2`) e integración en `OfflineTranscriptionController` | `VERDE` |
| `C3` | `T4` — Integración `GlobalDictationCoordinator` (emite `Transcribing(completed, total)` y bloquea callbacks tardíos tras cancelar) + política `OverlayTranscribingPolicy` (formato `⏳ X/Y…` vs base e ignorar toque accidental en `Transcribing`) | `VERDE` |

- **ROJO post-ancla**: `b38638d` falló compilación/tests (`Unresolved reference 'AudioPauseSegmenter'`, `'WhisperRepetitionCleaner'`, `'OverlayTranscribingPolicy'`, `'completedChunks'`).
- **VERDE + Regresión área**: `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` → `BUILD SUCCESSFUL` (0 errores). · **UI / Manual**: pendiente prueba en dispositivo físico tras generar APK en CI.
- **`verificar-cierre.mjs` (`G1–G4`)**: ejecutado en cierre con `--anchor b38638d --verify-red`.

## Revisión (`/revisar`) y Notas
- **Veredicto**: `pendiente`
- **Observaciones / diferidas**: ninguna
