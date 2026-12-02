# Feature: Captura de Audio Efímera (Bloque 2A)

- **Estado**: `reabierta` (corrección integral de hallazgos `/revisar`: `🟡#1–#5` y `🟢#1–#5`)
- **Riesgo**: `Medio` — *Motivo*: flujo central de captura, privacidad efímera (borrado garantizado), `AudioFocus` y permiso `RECORD_AUDIO`; sin red ni BD.
- **Ruta y Estrategia**: `Con flujo` · `Tests formales` (`:core` JUnit 5 + `:app` JUnit 4 + `assembleDebug` + `lintDebug`)

## 1. Intent (El *para qué*, sin solución)

- **Problema**: dictar por voz offline de forma segura en móviles de 4–6 GB RAM sin filtrar ni dejar grabaciones persistentes en el dispositivo.
- **Resultado esperado (hipótesis)**: capturar audio PCM compatible con `sherpa-onnx` (Whisper/Moonshine) con tope de 5 min, aviso previo y 0 archivos residuales.
- **Afectados y restricciones**: módulos `:core` (cero `android.*`) y `:app`; privacidad estricta (`PRD.md` § 8); spike STT fijó `sherpa-onnx` + Whisper por defecto (Moonshine opcional con aviso de licencia).

## 2. Spec (Qué) + Diseño y Plan (Cómo, ≤ 5 pasos — Pausa 1)

- **Criterios verificables**:
  - `C1`: Grabar PCM `16 kHz / mono / 16-bit` en `cacheDir/ephemeral_audio/` con aviso activo desde `270_000 ms` (4:30) y corte automático inclusivo en `300_000 ms` (5:00) conservando el audio para consumo.
  - `C2`: Pérdida de `AudioFocus` detiene limpio y conserva si `>= 500 ms` (`AUDIO_FOCUS_LOST`) incluso ante `onStop` no finalizante por llamada entrante, o descarta y borra si `< 500 ms` (`TOO_SHORT`); `stop()` manual `< 500 ms` también descarta y borra.
  - `C3`: `consumeAndDelete` bloquea doble consumo concurrente, difiere `discardPending()` hasta terminar la lectura, borra (con fallback `purgeOrphans` si falla `delete`) y vuelve a `Idle` al tener éxito; ante fallo del consumidor conserva `Completed` para reintentar hasta éxito o `discardPending()`; `cancel()`, `onRecorderError()`, `onStop()` (salvo llamada activa con `AUDIO_FOCUS_LOST`), `onDestroy()` y `purgeOrphans()` garantizan 0 residuos.
- **Prohibido / No cubre**: prohibido 2 sesiones simultáneas, doble `consumeAndDelete` concurrente, iniciar captura con audio `Completed` sin consumir/descartar, iniciar `AudioRecord` sin `AUDIOFOCUS_REQUEST_GRANTED` o sin permiso o con `< 20 MiB` libres, reutilizar archivo preexistente en `create()`, mostrar `absolutePath` en UI, aceptar `audioId` con path-traversal o enviar audio por red. No cubre aún motor STT real ni descarga de modelos (Bloque 2B).
- **Límites y fallos**: mínimo `500 ms` inclusivo; aviso `270_000 ms` inclusivo; tope duro `300_000 ms` inclusivo (`300_000` y `> 300_000` acotan a `300_000`); espacio mínimo `20_971_520` bytes inclusivo; tick negativo/retroceso se ignora; fallo en `store.create()`, `AudioRecorderPort` o `onRecorderError()` borra parcial y pasa a `Failed`.
- **Contrato técnico**: añade `AudioCaptureController.onRecorderError(cause: Throwable): CaptureState`, exclusión mutua `consuming` + `discardRequestedDuringConsume` + fallback `purgeOrphans()` si `delete()` falla en `consumeAndDelete`; `AndroidAudioRecorder` valida `AUDIOFOCUS_REQUEST_GRANTED`, notifica `onError` y libera `AudioRecord` solo tras cierre ordenado del lector; `FileEphemeralAudioStore.create()` exige `createNewFile()`; `MainActivity` guarda doble toque, oculta rutas internas, limpia `statusNote` y preserva `AUDIO_FOCUS_LOST` en `onStop` cuando `!isFinishing` (limpiando en `onDestroy`).
- **Archivos permitidos**: `core/src/main/kotlin/dev/dictaai/core/audio/{AudioCaptureModels,EphemeralAudioStore,AudioCaptureController}.kt`, `app/src/main/kotlin/dev/dictaai/audio/{FileEphemeralAudioStore,AndroidAudioRecorder}.kt`, `app/src/main/kotlin/dev/dictaai/MainActivity.kt` · **Patrón**: `core/src/main/kotlin/dev/dictaai/core/repository/DictationHistoryRepository.kt`
- **Tests existentes del área**: `AudioCaptureControllerTest.kt` (9), `FileEphemeralAudioStoreTest.kt` (3), `DictationHistoryRepositoryTest.kt` (1), `AppCoreSmokeTest.kt` (1).
- **Orden de trabajo (correcciones `/revisar`)**:
  1. [x] `R1` — Ampliar/ajustar tests aprobados (4 casos nuevos en `:core` + fix warning Nit #1 en `:app`) + nuevo ancla ROJO (`tester`) · Ancla: `93afd85`
  2. [x] `R2` — Aplicar correcciones `🟡#1–#5` y `🟢#2,#3,#5` en `:core` y `:app` bajo candado (`trabajador`) · Impl: `df4c293`
  3. [x] `R3` — Certificar VERDE + `lintDebug` + `assembleDebug` + `verificar-cierre.mjs` (`G1–G4`) + Verificación de Correcciones (`revisor` / `pro`)
- **Riesgos y Seguridad**: `PRD.md` § 8 (0 audio residual, sin rutas en UI, sin carrera lectura/borrado) · **Setup de prueba**: `./gradlew :core:test :app:testDebugUnitTest` · **Skill**: `ninguna`

## 3. Trazabilidad (`G4`) y Evidencia Real (Tests aprobados en Pausa 2)

| Criterio | Test / Recorrido / Eval (explicado en llano) | Estado |
| :--- | :--- | :--- |
| `C1` | T1–T2 + borde exacto `300_000 ms` `:core` + T10 `:app` (0 warnings) | `VERDE` |
| `C2` | T3 `:core` — `AudioFocus` (`>= 500 ms` / `< 500 ms`) + preservación en `onStop` no finalizante | `VERDE` |
| `C3` | T4–T9 + 3 tests nuevos (`store.create()` error, `onRecorderError()`, exclusión mutua `consumeAndDelete`/`discardPending` + fallback `purgeOrphans`) `:core` + T11–T12 `:app` | `VERDE` |

- **ROJO post-ancla**: `93afd85` — `./gradlew :core:test :app:testDebugUnitTest` falló (`exit 1`, `:core:compileTestKotlin FAILED`, `Unresolved reference 'onRecorderError'`).
- **VERDE + Build**: `./gradlew :core:test :app:testDebugUnitTest --rerun-tasks` (18/18 tests en verde, 0 warnings); `:app:lintDebug` (0 errores); `:app:assembleDebug` (`BUILD SUCCESSFUL`). · **UI / Manual**: pendiente en dispositivo físico ARM64.
- **`verificar-cierre.mjs` (`G1–G4`)**: en validación oficial con `--anchor 93afd85 --verify-red`.

## 4. Revisión (`/revisar`) y Notas

- **Veredicto**: `APROBADO CON OBSERVACIONES` (`2026-12-01` · `revisor` / `pro` · `0 🔴`, `5 🟡`, `5 🟢`) — *En corrección integral (`🟡#1–#5` y `🟢#1–#5`); pendiente Verificación de Correcciones.*
- **Observaciones / diferidas**: `ninguna diferida (todas en corrección)`.
