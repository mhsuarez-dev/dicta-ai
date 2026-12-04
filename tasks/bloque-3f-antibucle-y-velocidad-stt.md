# Feature: Bloque 3F — Anti-Repetición Reforzado, Empaquetado de Voz y Transcripción Incremental

- **Estado**: `CERRADO` · **Carril**: `Guiado` · **Ancla**: `(no aplica en Guiado)`

## Intent (Por qué)
- **Objetivo**:
  1. Eliminar los bucles residuales detectados en dispositivo real: secuencias repetitivas sin espacios en Whisper Base (`B.C.B.C.B.C.C.C.C.C...`) y ecos `2×` de frases largas con mínima variación en Moonshine (`"...que le ponen a mano, que le ponen a la mano."`).
  2. Reducir drásticamente el tiempo real y percibido de transcripción corrigiendo la sobre-fragmentación por pausas de `0,5 s` en `AudioPauseSegmenter`, precalentando el modelo activo al iniciar la grabación (`warmup`), y transcribiendo bloques completados en segundo plano mientras el usuario sigue dictando audios largos.
- **Fuera de alcance**: reemplazo de `sherpa-onnx`, descarga de modelos VAD externos (Silero/TenVad), cambios de catálogo STT, pulido mini-LLM (Bloque 4), o cambios en las reglas de Accesibilidad/portapapeles.

## Spec (Qué debe cumplir)
- **`C1` — Anti-repetición reforzado (`WhisperRepetitionCleaner`)**:
  - **Intra-token delimitado**: colapsa patrones repetidos `≥ 3` veces dentro de un mismo token separado por `.`, `-`, `,`, `/`, `_` (ej. `B.C.B.C.B.C.C.C.C.C.C.C.C.C.C.C.C` → `B.C`), preservando siglas válidas (`S.A.`, `U.S.A.`, `MFPP.S.Sax`), grupos numéricos de miles (`1.000.000.000`, `2026-01-01`) y puntos suspensivos (`...`).
  - **Intra-token pegado**: colapsa caracteres no numéricos repetidos `≥ 4` veces seguidas (`ccccc` → `c`, preservando `ll`, `rr`, `cc`, `ee`, `oo`) y patrones alfabéticos pegados de `2` caracteres (`≥ 4` repeticiones) o `3..6` caracteres (`≥ 3` repeticiones), sin alterar `jajaja` ni cifras (`10000`).
  - **Ecos de frases largas `2×` (exactas o casi iguales)**: colapsa pares consecutivos de frases de `4..12` palabras cuando sean idénticas o difieran únicamente por `1` inserción/omisión de palabra funcional (`el/la/los/las/un/una/de/del/a/al/en/y/o/que/se/le/lo/su/por/para/con`) o variante de acento, conservando la versión más completa y su puntuación final (ej. `"...Ambar Rosado que le ponen a mano, que le ponen a la mano."` → `"...Ambar Rosado que le ponen a la mano."`).
  - **Sin falsos positivos**: preserva repeticiones cortas (`< 4` palabras: `"muy muy bien"`, `"sí, sí"`, `"poco a poco"`) y frases paralelas con distintas palabras de contenido (`"no quiero ir a casa, no quiero ir a clase"`).
- **`C2` — Empaquetado inteligente de voz y compactación de silencios (`AudioPauseSegmenter`)**:
  - Reagrupa regiones de habla contiguas en un mismo bloque hasta `HARD_MAX_SAMPLES` (`480_000` muestras = `30 s`) en lugar de partir en cada pausa de `0,5 s` (un dictado de `27 s` con pausa intermedia de `1 s` se envía en **1 sola pasada**).
  - Compacta silencios internos largos (`> 1,0 s`) dentro de un bloque a una pausa natural breve (`≤ 500 ms` total: `250 ms` de margen por lado), aprovechando mejor cada ventana de `30 s` y reduciendo alucinaciones por silencio muerto.
  - Soporta `startSampleOffset` para leer únicamente la cola pendiente del archivo PCM efímero tras bloques ya procesados en vivo; mantiene tope duro `≤ 480_000` muestras por segmento y `NoSpeechDetected` ante silencio puro.
- **`C3` — Precalentamiento (`warmup`) + transcripción incremental en vivo mientras grabas**:
  - Nuevo `LiveSpeechChunker` en `:core` (puro JVM) que acumula muestras PCM16 en streaming durante la grabación y dispara un bloque listo cuando detecta pausa natural (`≥ 350 ms`) tras alcanzar el mínimo por familia (**Whisper**: `≥ 18 s`, tope duro `28 s`; **Moonshine**: `≥ 10 s`, tope duro `22 s`), recortando silencios muertos.
  - `OfflineTranscriptionController` añade `warmupActiveModel(languageMode)`, `beginLiveSession(audioId, languageMode)`, `submitLiveChunk(audioId, samples, endSampleOffset)` y `cancelLiveSession()`, manteniendo **backpressure acotado** (máx. `2` bloques en vuelo / ~2 MB en RAM; si el CPU se rezaga, deja de encolar y el resto se procesa al parar desde `dispatchedSampleOffset`).
  - Al iniciar grabación (`GlobalDictationCoordinator` y `DictaSessionController`), se precarga el modelo activo y se abre sesión en vivo en `transcriptionExecutor` sin bloquear el hilo UI.
  - Al detener grabación, `transcribePending` reutiliza los textos ya transcritos en vivo para el mismo `(audioId, modelId, effectiveLanguage)`, transcribe solo la cola `[dispatchedSampleOffset .. EOF]`, une y limpia el texto final con `WhisperRepetitionCleaner`, guarda historial y borra el PCM efímero vía `consumeAndDelete`. Ante cancelación (`✕`), descarte `< 0,5 s`, cambio de modelo/idioma o reintento tras error, invalida la sesión en vivo y cae de forma segura al archivo PCM completo.
- **Restricciones**:
  - Cero `android.*` en `:core`; cero I/O de disco ni locks STT en el hilo principal de UI.
  - Máximo 1 modelo STT cargado simultáneamente en RAM (`SherpaOnnxSttEngine`).
  - Cero texto dictado en logs; conservar intactas todas las reglas de privacidad, Accesibilidad y portapapeles (`EXTRA_IS_SENSITIVE`, campos contraseña bloqueados, `ACTION_PASTE` prioritario).
  - Actualizar conscientemente `PauseSegmentationAndAntiLoopTest` (`13 s + 1 s + 13 s` pasa de `2` segmentos a `1` segmento empaquetado `≤ 30 s`).

## Plan (Cómo — 5 pasos)
1. **Anti-repetición (`:core`)**: reforzar `core/src/main/kotlin/dev/dictaai/core/stt/WhisperRepetitionCleaner.kt` (pasada intra-token delimitada/pegada + ecos `2×` de frases `4..12` palabras con tolerancia acotada a palabras funcionales).
2. **Empaquetado y offset (`:core`)**: actualizar `core/src/main/kotlin/dev/dictaai/core/stt/AudioPauseSegmenter.kt` (agrupación hasta `30 s`, compactación de silencios internos `> 1 s`, lectura desde `startSampleOffset`).
3. **Pipeline en vivo + precarga (`:core`)**: crear `core/src/main/kotlin/dev/dictaai/core/stt/LiveSpeechChunker.kt` e integrar `warmupActiveModel` + sesión incremental por `audioId` con backpressure y fallback seguro en `OfflineTranscriptionController.kt` y `GlobalDictationCoordinator.kt`.
4. **Integración Android (`:app`)**: exponer callback `onPcm16Chunk` en `app/src/main/kotlin/dev/dictaai/audio/AndroidAudioRecorder.kt` y cablear precarga, envío incremental y cancelación limpia en `app/src/main/kotlin/dev/dictaai/session/DictaSessionController.kt`.
5. **Tests y verificación**: implementar los tests aprobados en `:core` y `:app`, ejecutar `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` y validar cierre con `verificar-cierre.mjs`.

## Trazabilidad (`G4`)
| Criterio | Test aprobado | Estado |
| :--- | :--- | :--- |
| `C1` | `T1` (`AntiRepetitionAndLiveSpeedTest`: intra-token delimitado/pegado y siglas/cifras) | VERDE |
| `C1` | `T2` (`AntiRepetitionAndLiveSpeedTest`: eco 2x frases largas sin falsos positivos) | VERDE |
| `C2` | `T3` (`PauseSegmentationAndAntiLoopTest` + `AntiRepetitionAndLiveSpeedTest`: empaquetado <=30s, compactación silencios y startSampleOffset) | VERDE |
| `C3` | `T4` (`LiveSpeechChunkerTest`: emisión por familia Whisper/Moonshine y límites) | VERDE |
| `C3` | `T5` (`LiveTranscriptionPipelineTest`: warmup, sesión incremental, backpressure y fallback) | VERDE |
| `C3` | `T6` (`GlobalDictationLiveWarmupTest`: precarga al grabar y cancelación limpia en GlobalDictationCoordinator) | VERDE |
