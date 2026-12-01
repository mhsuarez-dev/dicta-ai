# Feature: Captura de Audio Efímera (Bloque 2A)

- **Estado**: `cerrada (sin /revisar)`
- **Riesgo**: `Medio` — *Motivo*: flujo central de captura, privacidad efímera (borrado garantizado), `AudioFocus` y permiso `RECORD_AUDIO`; sin red ni BD.
- **Ruta y Estrategia**: `Con flujo` · `Tests formales` (`:core` JUnit 5 + `:app` JUnit 4 + `assembleDebug` + `lintDebug`)

## 1. Intent (El *para qué*, sin solución)

- **Problema**: dictar por voz offline de forma segura en móviles de 4–6 GB RAM sin filtrar ni dejar grabaciones persistentes en el dispositivo.
- **Resultado esperado (hipótesis)**: capturar audio PCM compatible con `sherpa-onnx` (Whisper/Moonshine) con tope de 5 min, aviso previo y 0 archivos residuales.
- **Afectados y restricciones**: módulos `:core` (cero `android.*`) y `:app`; privacidad estricta (`PRD.md` § 8); spike STT fijó `sherpa-onnx` + Whisper por defecto (Moonshine opcional con aviso de licencia).

## 2. Spec (Qué) + Diseño y Plan (Cómo, ≤ 5 pasos — Pausa 1)

- **Criterios verificables**:
  - `C1`: Grabar PCM `16 kHz / mono / 16-bit` en `cacheDir/ephemeral_audio/` con aviso activo desde `270_000 ms` (4:30) y corte automático inclusivo en `300_000 ms` (5:00) conservando el audio para consumo.
  - `C2`: Pérdida de `AudioFocus` detiene limpio y conserva si `>= 500 ms` (`AUDIO_FOCUS_LOST`), o descarta y borra si `< 500 ms` (`TOO_SHORT`); `stop()` manual `< 500 ms` también descarta y borra.
  - `C3`: `consumeAndDelete` borra el archivo y vuelve a `Idle` al completar con éxito; si el consumidor lanza error, conserva `Completed` para permitir «Reintentar» hasta éxito o `discardPending()`; `cancel()`, `onStop()`, errores de captura y `purgeOrphans()` al iniciar garantizan 0 archivos residuales.
- **Prohibido / No cubre**: prohibido 2 sesiones simultáneas, iniciar nueva captura con audio `Completed` sin consumir/descartar, grabar sin permiso o con `< 20 MiB` libres, guardar fuera de `cacheDir/ephemeral_audio/`, aceptar `audioId` con path-traversal o enviar audio por red. No cubre aún motor STT real ni descarga de modelos (Bloque 2B).
- **Límites y fallos**: mínimo válido `500 ms` inclusivo (`499 ms` → `Discarded(TOO_SHORT)`); aviso en `270_000 ms` inclusivo (`269_999 ms` sin aviso); tope duro `300_000 ms` inclusivo (`> 300_000 ms` acota a `300_000` y cierra `MAX_DURATION_REACHED`); espacio mínimo `20_971_520` bytes inclusivo (`20_971_519` → `Failed(INSUFFICIENT_STORAGE)`); tick negativo/retroceso se ignora; fallo de `AudioRecorderPort`/IO borra parcial y pasa a `Failed`.
- **Contrato técnico**: `AudioFormatSpec(16_000, 1, 16)`, `CapturePolicy(500L, 270_000L, 300_000L, 20_971_520L)`, `CaptureState` (`Idle`, `Recording`, `Completed`, `Discarded`, `Failed`), `CaptureStartResult` (`Started`, `AlreadyRecording`, `PendingAudioUnconsumed`, `Failed`), `EphemeralAudioStore(create, resolve, delete, availableBytes, purgeOrphans)` con `audioId` estricto `^[a-zA-Z0-9_-]{1,64}$` + chequeo `canonicalPath`, `AudioRecorderPort`, `AudioCaptureController(start, onTick, stop, onAudioFocusLost, cancel, consumeAndDelete, discardPending)`. `start` se permite desde `Idle`/`Discarded`/`Failed`; `onTick` ignora negativos/retrocesos; `consumeAndDelete` borra y vuelve a `Idle` solo al tener éxito (en fallo conserva `Completed` para reintentar o `discardPending()`); `MainActivity.onStop` cancela grabación activa y descarta audio pendiente.
- **Archivos permitidos**: `core/src/main/kotlin/dev/dictaai/core/audio/{AudioCaptureModels,EphemeralAudioStore,AudioCaptureController}.kt`, `app/src/main/kotlin/dev/dictaai/audio/{FileEphemeralAudioStore,AndroidAudioRecorder}.kt`, `app/src/main/AndroidManifest.xml`, `app/src/main/kotlin/dev/dictaai/MainActivity.kt` · **Patrón**: `core/src/main/kotlin/dev/dictaai/core/repository/DictationHistoryRepository.kt`
- **Tests existentes del área**: `0 cobertura previa` en audio (vecinos: `core/src/test/kotlin/dev/dictaai/core/repository/DictationHistoryRepositoryTest.kt`, `app/src/test/kotlin/dev/dictaai/AppCoreSmokeTest.kt`).
- **Orden de trabajo (≤ 5 pasos)**:
  1. [x] `T1` — 12 tests aprobados en `:core` (9) y `:app` (3) + ancla ROJO (`tester`) · Ancla: `e9804e6` · Impl: `e9804e6`
  2. [x] `T2` — Contratos y máquina de estados `AudioCaptureController` en `:core` · Ancla: `e9804e6` · Impl: `d9c23c0`
  3. [x] `T3` — `FileEphemeralAudioStore` + `AndroidAudioRecorder` + permiso `RECORD_AUDIO` · Ancla: `e9804e6` · Impl: `d9c23c0`
  4. [x] `T4` — Panel de prueba efímera (con Reintentar/Descartar), `purgeOrphans()` y `onStop()` en `MainActivity` + verde/lint/APK · Ancla: `e9804e6` · Impl: `d9c23c0`
- **Riesgos y Seguridad**: `PRD.md` § 8 (0 audio residual tras éxito/descarte/cierre/arranque, `allowBackup=false`, anti path-traversal) · **Setup de prueba**: `./gradlew :core:test :app:testDebugUnitTest` · **Skill**: `ninguna`

## 3. Trazabilidad (`G4`) y Evidencia Real (Tests aprobados en Pausa 2)

| Criterio | Test / Recorrido / Eval (explicado en llano) | Estado |
| :--- | :--- | :--- |
| `C1` | T1–T2 `:core` (`ADV-Bordes-1`) + T10 `:app` — PCM 16 kHz, bordes `499/500 ms`, aviso `270 s`, tope duro `300 s`, `cacheDir/ephemeral_audio` | `VERDE` |
| `C2` | T3 `:core` — corte por llamada (`AudioFocus`): conserva `>= 500 ms`, descarta `< 500 ms` | `VERDE` |
| `C3` | T4–T9 `:core` + T11–T12 `:app` (`ADV-Bordes-2/3`, `ADV-Supuestos-1/2/3`) — reintento/borrado en `consumeAndDelete`, `cancel`, `discardPending`, sin doble sesión, permiso, `20 MiB`, fallos IO, anti path-traversal y `purgeOrphans` | `VERDE` |

- **ROJO post-ancla**: `e9804e6` — `./gradlew :core:test :app:testDebugUnitTest` falló (`exit 1`, `:core:compileTestKotlin FAILED`, referencias no resueltas).
- **VERDE + Build**: `./gradlew :core:test :app:testDebugUnitTest --rerun-tasks` (`BUILD SUCCESSFUL`, 14/14 tests incluyendo regresión vecina); `:app:lintDebug` (0 errores); `:app:assembleDebug` (`BUILD SUCCESSFUL`). · **UI / Manual**: pendiente en dispositivo físico ARM64.
- **`verificar-cierre.mjs` (`G1–G4`)**: en verificación oficial con `--anchor e9804e6 --verify-red`.

## 4. Revisión (`/revisar`) y Notas

- **Veredicto**: `pendiente`
- **Observaciones / diferidas**: `ninguna`
