# Feature: Bloque 3G — Streaming en Vivo Sin Carrera, Chunks Cortos Moonshine, Foco por App y Métricas

- **Estado**: `CERRADO` · **Carril**: `Guiado` · **Ancla**: `b508d41`

## Intent (Por qué)
- **Objetivo**:
  1. Eliminar el bug de condición de carrera que apaga silenciosamente la transcripción en vivo al iniciar la grabación, logrando que el audio se procese realmente mientras se dicta y la espera al pulsar "Detener" caiga a unos pocos segundos.
  2. Adaptar el troceado a Moonshine (`6–12 s` con corte en el punto de menor energía) tanto en vivo como en la cola final, evitando la latencia de bloques largos (`22–30 s`) y las alucinaciones/sílabas partidas en cortes duros.
  3. Eliminar el falso error `"Cambio de pantalla; guardado en historial."` validando foco por **misma app + campo editable no sensible** (ignorando cambios de `boundsKey`, `windowId` o `viewId` dentro de la misma app), manteniendo intacto el bloqueo en otra app y en campos contraseña/PIN.
  4. Mostrar en la nota de estado (`statusNote`) de la pantalla principal el tiempo de espera al finalizar y el desglose de bloques en vivo vs. cola final, manteniendo el botón flotante limpio (vuelve directo a `Idle` al pegar).
- **Fuera de alcance**: reemplazo de `sherpa-onnx`, descarga de nuevos modelos STT, pulido LLM local o BYOK (Bloques 4 y 5), cambios al formato del historial o inclusión de texto dictado en logs/métricas.

## Spec (Qué debe cumplir)
- **`C1` — Inicio de streaming en vivo sin condición de carrera**:
  - En `AndroidAudioRecorder.start(handle)`, se notifica un callback `onCaptureStarting(handle.audioId)` **antes** de lanzar el hilo `dicta-audio-reader` (solo si `AudioRecord.startRecording()` tuvo éxito).
  - En `DictaSessionController`, `startLiveSessionAndChunker` se dispara desde `onCaptureStarting` (y es idempotente por `audioId`), de modo que `activeLiveChunker` ya existe antes del primer buffer PCM y `warmupAndBeginLiveSession` siempre entra a `transcriptionExecutor` antes de cualquier `submitLiveChunk`.
  - Se eleva el tope de bloques en vuelo (`MAX_IN_FLIGHT_LIVE_CHUNKS` / `MAX_QUEUED_LIVE_CHUNKS`) de `2` a `4` para tolerar picos breves de CPU sin abortar el streaming en vivo.
- **`C2` — Chunks cortos para Moonshine y corte suave sin partir sílabas**:
  - `LiveChunkConfig.forFamily(MOONSHINE)`: `minSpeechSamples = 6 s` (`96_000`), `softMaxSamples = 10 s` (`160_000`), `hardMaxSamples = 12 s` (`192_000`), `pauseSamples = 300 ms` (`4_800`).
  - `LiveChunkConfig.forFamily(WHISPER)`: `minSpeechSamples = 18 s` (`288_000`), `softMaxSamples = 25 s` (`400_000`), `hardMaxSamples = 28 s` (`448_000`), `pauseSamples = 350 ms` (`5_600`).
  - Al superar `softMaxSamples` sin pausa natural, `LiveSpeechChunker` evalúa frames hasta `hardMaxSamples` y corta en el **frame de menor energía (RMS mínimo)** dentro de `[softMaxSamples..hardMaxSamples]`, conservando las muestras sobrantes tras el punto de corte para el siguiente chunk y reportando el `endSampleOffset` exacto del corte (sin perder muestras ni partir palabras cuando existe una caída breve de energía).
  - En `OfflineTranscriptionController` + `AudioPauseSegmenter`, la cola final tras pulsar Detener respeta un `maxSegmentSamples` por familia (`12 s` / `192_000` para Moonshine; `30 s` / `480_000` para Whisper), evitando pasar bloques de `30 s` a Moonshine.
- **`C3` — Política de foco por misma app (sin falsos "Cambio de pantalla")**:
  - `TargetFieldFingerprint.isSameTargetApp(other)` compara únicamente `packageName` no vacío (`packageName == other.packageName`), ignorando cambios de `windowId`, `boundsKey` o `viewIdResourceName` dentro de la misma aplicación.
  - Tanto `GlobalDictationCoordinator.executeTranscription` como `AccessibilityNodeActionPolicy` (`pasteAtCursorWithRefresh` e `insertTextWithRefresh`) usan esta validación junto con los candados obligatorios `isEditable == true` y `isSensitive == false`.
  - **Prohibiciones preservadas**: cambiar a otra app (`packageName` distinto) o enfocar cualquier campo contraseña/PIN/OTP (`isSensitive == true`) **siempre** bloquea la inserción y el portapapeles, muestra `"Cambio de pantalla; guardado en historial."` y guarda en historial.
- **`C4` — Métricas visibles en `statusNote` de la pantalla principal**:
  - `TranscriptionOutcome.Completed` incluye `liveChunksCount: Int = 0`, `tailChunksCount: Int = 0` y `finalizeDurationMs: Long = 0L` (medido con reloj monotónico/inyectable en `OfflineTranscriptionController`, sin filtrar texto dictado).
  - `GlobalDictationCoordinator` expone un callback opcional `onTranscriptionCompleted: ((TranscriptionOutcome.Completed) -> Unit)? = null` que `DictaSessionController` usa para publicar en `statusNote` el resumen compacto (ej. `"Último dictado (moonshine-base-es): espera 2,4 s · 3 en vivo + 1 al final."`), igual que `startOfflineTranscription`.
  - El botón flotante mantiene su transición directa a `Idle` al pegar/insertar con éxito (sin cartel extra).
- **Restricciones**:
  - Cero `android.*` en `:core`; cero I/O de disco ni locks STT en el hilo principal de UI.
  - Máximo 1 modelo STT cargado simultáneamente en RAM (`SherpaOnnxSttEngine`).
  - Cero texto dictado en logs o en `statusNote`.
  - Actualizar conscientemente los tests previos que afirmaban los umbrales viejos de `LiveChunkConfig` (`10 s / 22 s`) y la igualdad estricta de `boundsKey` dentro de la misma app (`GlobalDictationCoordinatorTest` Caso 2, `AccessibilityRefreshPolicyTest`).

## Plan (Cómo — 5 pasos)
1. **Foco por misma app (`:core` + `:app`)**: añadir `isSameTargetApp` en `TargetFieldFingerprint` (`GlobalDictationModels.kt`) y aplicarlo en `GlobalDictationCoordinator.kt` y `AccessibilityNodeActionPolicy` (`DictaAccessibilityService.kt`), preservando bloqueos de otra app y campos sensibles.
2. **Streaming en vivo sin carrera + backpressure (`:app` + `:core`)**: añadir `onCaptureStarting` en `AndroidAudioRecorder.kt` antes de `thread.start()`, hacer `startLiveSessionAndChunker` idempotente en `DictaSessionController.kt` y subir `MAX_IN_FLIGHT_LIVE_CHUNKS` / `MAX_QUEUED_LIVE_CHUNKS` a `4`.
3. **Chunks cortos Moonshine + corte en mínima energía (`:core`)**: incorporar `softMaxSamples` y búsqueda de mínimo RMS con preservación de sobrante en `LiveSpeechChunker.kt`, y parametrizar `maxSegmentSamples` por familia en `AudioPauseSegmenter.kt` y `OfflineTranscriptionController.kt`.
4. **Métricas de espera y bloques en vivo (`:core` + `:app`)**: añadir `liveChunksCount`, `tailChunksCount` y `finalizeDurationMs` a `TranscriptionOutcome.Completed` (`SttTranscriptionModels.kt` + `OfflineTranscriptionController.kt`), propagar `onTranscriptionCompleted` en `GlobalDictationCoordinator.kt` y formatear `statusNote` en `DictaSessionController.kt`.
5. **Verificación completa**: implementar los tests aprobados (`tester` en ROJO → candado → `trabajador` en VERDE), correr `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` y validar cierre con `verificar-cierre.mjs`.

## Trazabilidad (`G4`)
| Criterio | Test aprobado | Estado |
| :--- | :--- | :--- |
| `C3` | `T1` (`GlobalDictationCoordinatorTest` + `AccessibilityRefreshPolicyTest`: foco por misma app sin falsos "Cambio de pantalla" + bloqueo otra app/contraseñas) | VERDE |
| `C2` | `T2` (`LiveSpeechChunkerTest`: chunks cortos Moonshine 6/10/12 s y corte en mínima energía sin perder muestras) | VERDE |
| `C2` | `T3` (`LiveTranscriptionPipelineTest`: cola final acotada por familia <= 12 s Moonshine, <= 30 s Whisper) | VERDE |
| `C1` | `T4` (`LiveTranscriptionPipelineTest` + `LiveStreamingStartRaceTest`: arranque sin carrera idempotente + backpressure 4 bloques) | VERDE |
| `C4` | `T5` (`LiveTranscriptionPipelineTest` + `GlobalDictationLiveWarmupTest` + `LiveStreamingStartRaceTest`: métricas espera/bloques en vivo en statusNote sin texto dictado y botón directo a Idle) | VERDE |
