# Plan: Bloque 3D — Velocidad STT, Auto-Detención por Silencio y UX Flotante Refinada

- **Spec**: `./spec.md` · **Estado**: `aprobada`
- **Riesgo**: `Medio` · **Altera comportamiento existente**: `Sí` (tamaño de segmento Whisper `20 s → 30 s`, sin corte por tiempo en Moonshine, `2 → 4` hilos CPU, opacidad por defecto `30% → 40%`, etiqueta dinámica sin `X/Y` en `Transcribing`, confirmación de 2 toques en `✕`, y auto-detención por silencio).

## Contrato técnico y patrones
- **Segmentación por familia (`:core`)**: `AudioPauseSegmenter` sube constantes por defecto para Whisper a `TARGET_SEGMENT_SAMPLES = 448_000` (`28 s`), `SEARCH_MIN_SAMPLES = 352_000` (`22 s`), `HARD_MAX_SAMPLES = 480_000` (`30 s`) y acepta `allowSplitting: Boolean = true` (cuando es `false`, p. ej. Moonshine, solo recorta silencios inicial/final y emite 1 único segmento continuo hasta `maxSamples`, o `0` si todo es silencio). `OfflineTranscriptionController` pasa `allowSplitting = (spec.family == SttEngineFamily.WHISPER)`.
- **Hilos CPU (`:app`)**: `SherpaOnnxSttEngine` expone `resolveThreadCount(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): Int = availableProcessors.coerceIn(1, 4)` y lo aplica a `OfflineModelConfig.numThreads` tanto para Whisper como para Moonshine.
- **Auto-detención por silencio (`:core` + `:app`)**:
  - Nueva clase pura `:core` `EndOfSpeechDetector(sampleRateHz = 16_000, silenceThresholdRms = 0.008f, minSpeechMs = 300L, silenceTimeoutMs = 2_000L)` con `onPcm16Chunk(bytes, length): Boolean` (sin asignaciones por llamada, retorna `true` una sola vez al detectar fin de habla) y `reset()`.
  - `AndroidAudioRecorder` acepta `silenceTimeoutProvider: () -> Long` y `onSilenceDetected: () -> Unit`; instancia/alimenta `EndOfSpeechDetector` en el bucle de lectura PCM y notifica por callback sin bloquear I/O.
  - `GlobalDictationCoordinator.onSilenceDetected()` usa el mismo flujo serializado bajo `stateLock` que detener grabación (`captureController.stop()` → transcribir o descartar si `< 0,5 s`).
  - `DictaSessionController` expone `autoStopSilenceMs` en `DictaMainUiState` (defecto `2_000L`), lo persiste en `SharedPreferences` en `controlExecutor` y `MainActivity` añade selector compacto (`Off`, `1,5 s`, `2 s`, `3 s`) en la tarjeta del botón flotante.
- **UX Flotante (`:app`)**:
  - `FloatingDictationService`: `IDLE_CIRCLE_DP = 42f` (icono `18 sp`); `OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY = 0.40f`.
  - `OverlayTranscribingPolicy`: reemplaza el formato `X/Y` por `dynamicLabel(stepIndex: Int, labels: List<String>): String` rotando cada `1_200 ms` en `mainHandler` entre `"Transcribiendo…"`, `"Procesando…"` y `"Casi listo…"` (sin mostrar fracciones).
  - Nueva política pura `CancelConfirmationPolicy` (`MIN_CONFIRM_DELAY_MS = 300L`, `CONFIRM_WINDOW_MS = 3_000L`) con `onCancelTap(nowMs: Long): CancelTapOutcome` (`ARMED`, `IGNORED_DEBOUNCE`, `CONFIRMED`) y `reset()`. En `FloatingDictationService`, el 1.er toque en `✕` cambia su texto a `"¿Cancelar?"` y programa auto-reset a `3_000 ms`; el 2.º toque dentro de `[300 ms, 3_000 ms]` llama a `onGlobalCancelRecording()`.

## Rutas permitidas para `trabajador` (scoping estático)
1. `core/src/main/kotlin/dev/dictaai/core/stt/AudioPauseSegmenter.kt`
2. `core/src/main/kotlin/dev/dictaai/core/stt/OfflineTranscriptionController.kt`
3. `core/src/main/kotlin/dev/dictaai/core/audio/EndOfSpeechDetector.kt` *(nuevo)*
4. `core/src/main/kotlin/dev/dictaai/core/dictation/GlobalDictationCoordinator.kt`
5. `app/src/main/kotlin/dev/dictaai/stt/SherpaOnnxSttEngine.kt`
6. `app/src/main/kotlin/dev/dictaai/audio/AndroidAudioRecorder.kt`
7. `app/src/main/kotlin/dev/dictaai/session/DictaSessionController.kt`
8. `app/src/main/kotlin/dev/dictaai/overlay/FloatingDictationService.kt`
9. `app/src/main/kotlin/dev/dictaai/MainActivity.kt`
10. `app/src/main/res/values/strings.xml`

*(Prohibido tocar cualquier archivo en `src/test/`, `build.gradle*` o scripts de `.agents/`).*

## Pasos de implementación (5 pasos)
1. **Segmentación por familia (`:core`)**: actualizar `AudioPauseSegmenter` (Whisper `28 s / 30 s`, modo `allowSplitting = false` para Moonshine) y cablear `spec.family` en `OfflineTranscriptionController`.
2. **Hilos CPU (`:app`)**: añadir `resolveThreadCount()` (`1..4`) en `SherpaOnnxSttEngine` para Whisper y Moonshine.
3. **Auto-detención por silencio (`:core` + `:app`)**: crear `EndOfSpeechDetector`, añadir `onSilenceDetected()` en `GlobalDictationCoordinator`, conectar en `AndroidAudioRecorder`, persistir preferencia en `DictaSessionController` y añadir selector en `MainActivity`.
4. **UX flotante (`:app`)**: ajustar `IDLE_CIRCLE_DP = 42f`, `DEFAULT_IDLE_OPACITY = 0.40f`, rotación dinámica en `OverlayTranscribingPolicy` + `FloatingDictationService` y `CancelConfirmationPolicy` de 2 toques en `✕` (`strings.xml`).
5. **Verificación integral**: ejecutar tests nuevos + regresión del área + `:app:assembleDebug` + `:app:lintDebug`.

## Tests existentes del área (regresión obligatoria)
- `:core`: `PauseSegmentationAndAntiLoopTest`, `OfflineTranscriptionControllerTest`, `OfflineTranscriptionReviewFixesTest`, `FocusLossAndTranscribingProgressTest`, `GlobalDictationCoordinatorTest`
- `:app`: `SherpaOnnxConfigTest`, `SherpaOnnxSttEngineCacheTest`, `FloatingUxAndKeepPasteTest`, `KeepPasteAndOverlayTranscribingTest`, `DictationGlobalSecurityAndSessionTest`

*(Nota de contrato: `PauseSegmentationAndAntiLoopTest`, `FloatingUxAndKeepPasteTest` y `KeepPasteAndOverlayTranscribingTest` contienen aserciones del comportamiento anterior —`20 s`, `0.30f` y `X/Y`— que `tester` actualizará en el commit ancla tras Pausa 3).*

## Riesgos y mitigaciones
- **Carrera entre auto-stop y toque manual**: `GlobalDictationCoordinator.onSilenceDetected()` opera bajo `stateLock`; si ya salió de `Recording`, retorna no-op.
- **Callbacks tardíos de `mainHandler` en rotación de etiqueta o reset de `✕`**: se cancelan siempre al salir de `Recording`/`Transcribing` y en `onDestroy()`.
- **I/O en hilo UI**: preferencias de `autoStopSilenceMs` se leen y escriben exclusivamente en `controlExecutor`.

## Matriz de verificación (Puerta G4)
| Criterio | Test / Método | Estado | Evidencia |
| :--- | :--- | :--- | :--- |
| `C1` | `T1`: `PauseSegmentationAndAntiLoopTest` + `FamilySegmentationSpeedTest` (Whisper ≤30 s en 1 pasada, >30 s corte ~28 s/≤30 s; Moonshine 45 s en 1 pasada sin cortes + silencio puro `NoSpeechDetected`) | `VERDE` | `:core:test` (`a2d989b` → `fc7e1a2`), `BUILD SUCCESSFUL` |
| `C1` | `T2`: `SherpaOnnxConfigTest` (tabla de núcleos `0, -2, 1, 2, 4, 8` → `resolveThreadCount()` en `1..4`) | `VERDE` | `:app:testDebugUnitTest` (`a2d989b` → `fc7e1a2`), `BUILD SUCCESSFUL` |
| `C2` | `T3`: `EndOfSpeechDetectorTest` (silencio inicial, pausas breves, off `0 ms`, disparo único tras voz ≥300 ms + silencio 2 s) | `VERDE` | `:core:test` (`a2d989b` → `fc7e1a2`), `BUILD SUCCESSFUL` |
| `C2` | `T4`: `AutoStopDictationTest` (`onSilenceDetected()` + carrera con toque manual + descarte `< 0,5 s`) | `VERDE` | `:core:test` (`a2d989b` → `fc7e1a2`), `BUILD SUCCESSFUL` |
| `C3` | `T5`: `FloatingUxAndKeepPasteTest` + `KeepPasteAndOverlayTranscribingTest` (opacidad 40%, rotación dinámica sin `X/Y`, confirmación 2 toques `✕` `[300 ms..3 s]`) | `VERDE` | `:app:testDebugUnitTest` (`a2d989b` → `fc7e1a2`), `BUILD SUCCESSFUL` |

## Comparativa de rendimiento (Antes vs. Después)
| Métrica | Antes (Bloque 3C) | Después (Bloque 3D) |
| :--- | :--- | :--- |
| Pasadas Whisper en audio de `25 s` | `2` pasadas de 30 s | `1` pasada (`-50%`) |
| Pasadas Whisper en audio de `50 s` | `3–4` pasadas de 30 s | `2` pasadas (`~-40%`) |
| Pasadas Moonshine en audio de `45 s` | `3` pasadas (cortado) | `1` pasada sin cortes |
| Hilos CPU (`sherpa-onnx`) | `2` hilos fijos | Hasta `4` hilos (`1..4`) |
| Círculo flotante / Opacidad / `✕` | `50 dp` · `30%` · 1 toque | `42 dp` · `40%` · 2 toques (`0,3–3 s`) |

## Revisión Independiente (`/revisar` — `2026-12-03`)

- **Alcance auditado**: Bloque 3 completo (`3 + 3B + 3C + 3D`, rango `v0.2.0..c38015c`), Riesgo `Alto`.
- **Verificación determinista**: `verificar-cierre.mjs --verify-red` (`PASA`), `:core:test` (`83/83`), `:app:testDebugUnitTest` (`61/61`), `:app:lintDebug` (`0` errores), `:app:assembleDebug` (`BUILD SUCCESSFUL`).
- **Veredicto**: **`RECHAZADO`** (`2 🔴 Bloqueante`, `5 🟡 Atención`, `5 🟢 Nits`).
  - `🔴-1`: Inversión de locks (`GlobalDictationCoordinator.stateLock` ↔ `MainLooper` en `AndroidClipboardFallback.copySensitive()`).
  - `🔴-2`: I/O de disco y `SttCatalogController.lock` ejecutados en el hilo principal de UI (`DictaSessionController` / `MainActivity`).
  - `🟡-1..🟡-5`: `focused.refresh()` después de validar sensibilidad; `!isEditable` en paquete ajeno copia `60 s`; `controlExecutor` compartido + carrera TOCTOU en `SharedPreferences`; `START_STICKY` + doble `updateViewLayout` cada `100 ms`; cobertura de `clampIdleOpacity` (`NaN`/límites).

