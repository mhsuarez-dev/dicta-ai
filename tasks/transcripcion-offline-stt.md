# Feature: Bloque 2C — Motor `sherpa-onnx` + Transcripción Offline + Historial Local

- **Estado**: `reabierta`
- **Riesgo**: `Alto` — *Motivo*: subido en `/revisar` (manejo de audio/historial sensible + binario JNI `sherpa-onnx-2.0.3.aar` de 132 MB).
- **Ruta y Estrategia**: `Con flujo` · `Tests formales` (`:core:test`, `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`)

## 1. Intent (El *para qué*, sin solución)

- **Problema**: La app ya graba audio efímero (2A) y descarga modelos STT verificados (2B), pero aún simula la transcripción y pierde el historial al cerrar.
- **Resultado esperado (hipótesis)**: Transcribir grabaciones PCM (hasta 5 min) 100% offline con Whisper int8 o Moonshine v2, borrar el audio al concluir y conservar el historial en disco (ver, copiar, borrar).
- **Afectados y restricciones**: `:core`, `:app`, privacidad estricta (0 red al transcribir, borrado inmediato del audio en éxito o silencio), RAM acotada (`unload` explícito, 1 solo modelo cargado a la vez, ABI `arm64-v8a`).

## 2. Spec (Qué) + Diseño y Plan (Cómo, ≤ 5 pasos — Pausa 1)

- **Criterios verificables**:
  - `C1`: Dado un audio completado y un modelo activo instalado, `OfflineTranscriptionController.transcribePending(...)` decodifica PCM 16 kHz mono 16-bit en ventanas de `≤ 30 s` vía `SttEnginePort`, borra el audio efímero, guarda `DictationEntry` en `DictationHistoryRepository` y devuelve el texto final. Si `activeModel` es `moonshine-base-es` y el idioma elegido es `en` o `auto`, transcribe en `es` devolviendo aviso informativo (`languageFallbackNotice != null`).
  - `C2`: Si el motor devuelve texto vacío/en blanco (silencio), borra el audio efímero, NO crea entrada en historial y devuelve `NoSpeechDetected`. Si falla (modelo no activo/corrupto, error de carga/decodificación) o el usuario cancela entre segmentos, NO guarda en historial y conserva el audio pendiente para reintento o descarte.
  - `C3`: `FileDictationHistoryRepository` persiste entradas en JSON atómico (`.tmp` + move) en `filesDir/history/dictations.json`, sobrevive reinicios, tolera archivo corrupto/vacío sin crashear, y `MainActivity` conecta idioma (`es`/`en`/`auto`), transcripción real, cancelación, botón copiar/borrar historial y liberación de motor (`unload`).
- **Prohibido / No cubre**:
  - **PROHIBIDO** iniciar nueva grabación, cambiar modelo activo o borrar modelo mientras `isTranscribing == true`.
  - **PROHIBIDO** cargar dos modelos simultáneamente en RAM o enviar audio/texto a la red al transcribir.
  - **No cubre**: botón flotante/`AccessibilityService` (Bloque 3), pulido mini-LLM/BYOK (Bloques 4–5), benchmark físico en teléfono 4 GB (se registra como validación manual pendiente).
- **Límites y fallos**:
  - Audio PCM: `0 bytes` o `1 byte` → `NoSpeechDetected` (borra audio); bytes impares → descarta último byte sobrante; ventana `= 30 s` (`480_000` muestras, `960_000` bytes); tope inclusivo `300 s` (`4_800_000` muestras; exceso truncado); formato != 16 kHz mono 16-bit → `Failed(INVALID_AUDIO)` (conserva audio para descarte).
  - Idioma por defecto: `SttLanguageMode.SPANISH` (`es`); opciones: `SPANISH`, `ENGLISH`, `AUTO`; `languageFallbackNotice` aplica en `Completed` y `NoSpeechDetected` con `moonshine-base-es` + `en`/`auto`.
  - Concurrencia/concatenación: `transcribePending` con `isBusy == true` → `AlreadyTranscribing`; chunks se unen con `trim()` + `" "` ignorando chunks vacíos; historial ordenado descendente por `createdAtEpochMs`.
  - Fallo al guardar historial tras transcripción exitosa: borra el audio igualmente (prioridad privacidad) y devuelve `Completed(..., historySaved = false)`. Pre-chequeo de archivos antes de JNI para evitar crash nativo.
  - AAR `sherpa-onnx-2.0.3.aar`: descargado en build con verificación SHA-256 fija (`4c766e2e...2ec50`) y excluido de Git (`.gitignore`).
- **Contrato técnico**:
  - `:core`: `SttLanguageMode`, `TranscriptionError`, `TranscriptionState`, `TranscriptionOutcome` (`Completed`, `NoSpeechDetected`, `Cancelled`, `NoAudioPending`, `AlreadyTranscribing`, `Failed`), `SttModelLocator` (`resolveInstalledDir(modelId)`), `SttEnginePort` (`ensureLoaded`, `transcribeChunk`, `unload`), `Pcm16ChunkReader` (`readChunks`), `OfflineTranscriptionController` (`transcribePending`, `cancelTranscription`, `unloadEngine`, `isBusy`).
  - `:app`: `SherpaOnnxSttEngine : SttEnginePort` (Whisper + Moonshine v2 `encoder`/`mergedDecoder`), `FileSttModelStorage : SttModelStorage, SttModelLocator`, `FileDictationHistoryRepository : DictationHistoryRepository`, wiring en `MainActivity.kt` con executor dedicado y `.update {}`.
- **Archivos permitidos**: `core/src/main/kotlin/dev/dictaai/core/stt/SttTranscriptionModels.kt`, `core/src/main/kotlin/dev/dictaai/core/stt/SttTranscriptionPorts.kt`, `core/src/main/kotlin/dev/dictaai/core/stt/Pcm16ChunkReader.kt`, `core/src/main/kotlin/dev/dictaai/core/stt/OfflineTranscriptionController.kt`, `app/src/main/kotlin/dev/dictaai/stt/FileSttModelStorage.kt`, `app/src/main/kotlin/dev/dictaai/stt/SherpaOnnxSttEngine.kt`, `app/src/main/kotlin/dev/dictaai/history/FileDictationHistoryRepository.kt`, `app/src/main/kotlin/dev/dictaai/MainActivity.kt`, `app/build.gradle.kts`, `.gitignore`. · **Patrón**: `SttCatalogController.kt`, `FileSttModelStorage.kt`.
- **Tests existentes del área**: `AudioCaptureControllerTest.kt`, `SttCatalogControllerTest.kt`, `EmbeddedSttManifestTest.kt`, `DictationHistoryRepositoryTest.kt`, `FileEphemeralAudioStoreTest.kt`, `FileSttModelStorageTest.kt`, `SttSecurityManifestTest.kt` (`0 cobertura previa` en transcripción offline e historial en disco).
- **Orden de trabajo (≤ 5 pasos)**:
  1. [x] `T1` — Contratos, lector PCM en chunks (`≤ 30 s`, tope `5 min`) y `OfflineTranscriptionController` en `:core`. · Ancla: `832cd87` · Impl: `5689f60`
  2. [x] `T2` — Persistencia local atómica `FileDictationHistoryRepository` + `SttModelLocator` en `FileSttModelStorage`. · Ancla: `832cd87` · Impl: `5689f60`
  3. [x] `T3` — Integración `sherpa-onnx-2.0.3.aar` (SHA-256 + `arm64-v8a`) y `SherpaOnnxSttEngine` (Whisper + Moonshine v2). · Ancla: `832cd87` · Impl: `5689f60`
  4. [x] `T4` — Wiring UI en `MainActivity` (selector idioma, transcripción real, cancelación, bloqueo concurrente, lista historial con copiar/borrar y `unload` en memoria baja). · Ancla: `832cd87` · Impl: `5689f60`
- **Riesgos y Seguridad**: SHA-256 del AAR en build; cero tráfico de red en inferencia; borrado de audio prioritario; `allowBackup="false"` ya activo. · **Setup de prueba**: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` · **Skill**: `ninguna`

## 3. Trazabilidad (`G4`) y Evidencia Real (Tests aprobados en Pausa 2)

| Criterio | Test / Recorrido / Eval (explicado en llano) | Estado |
| :--- | :--- | :--- |
| `C1` | `Pcm16ChunkReaderTest` (`ADV-BORDES-1/2`: 0/1 byte, impar, 30 s + 1 muestra, tope 300 s) | `VERDE` |
| `C1` | `OfflineTranscriptionControllerTest` (flujo Whisper/Moonshine-es aviso idioma, concatenación, borrado audio, `ADV-SABOTEADOR-2` fallo historial) | `VERDE` |
| `C2` | `OfflineTranscriptionControllerTest` (silencio borra audio, sin modelo/corrupto, `ADV-SABOTEADOR-1` error o cancelación en 2º chunk conserva audio, `ADV-BORDES-3` `isBusy`) | `VERDE` |
| `C3` | `FileDictationHistoryRepositoryTest` (persistencia atómica entre reinicios, orden reciente primero, borrar/limpiar, `ADV-SABOTEADOR-3` JSON corrupto) | `VERDE` |
| `C3` | `FileSttModelStorageLocatorTest` + `SherpaOnnxConfigTest` (`resolveInstalledDir` seguro, `ADV-SABOTEADOR-3` carpeta borrada en disco, mapeo Whisper y Moonshine v2 sin JNI) | `VERDE` |

- **ROJO post-ancla**: `832cd87` (`exit code 1`); correcciones `face874` → falló `:core:compileTestKotlin` y `:app:compileDebugUnitTestKotlin` (`exit code 1`).
- **VERDE + Build**: `60/60` tests en verde (`37` en `:core`, `23` en `:app`), `:core:test --offline` OK, `:app:lintDebug` 0 errores, `:app:assembleDebug` OK (`sherpa-onnx-2.0.3.aar` SHA-256 verificado, `arm64-v8a`). · **UI / Manual**: benchmark físico en dispositivo 4 GB pendiente.
- **`verificar-cierre.mjs` (`G1–G4`)**: `PASA` *(ancla inicial `832cd87` y ancla de correcciones `face874`)*

## 4. Revisión (`/revisar`) y Notas

- **Veredicto**: `APROBADO CON OBSERVACIONES` (`2026-12-02`, riesgo subido a `Alto`: `0 🔴`, `5 🟡`, `4 🟢`) → correcciones aplicadas en `face874` / `be69763` (verificación de correcciones en curso).
- **Observaciones / diferidas**: `ninguna` (las 5 `🟡` y 4 `🟢` fueron corregidas en `be69763`)
