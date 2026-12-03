# Plan: Bloque 3E — Estabilidad de Memoria, Concurrencia y Cierre de Bloque 3

- **Spec**: `./spec.md` · **Estado**: `aprobada`
- **Riesgo**: `Alto` · **Altera comportamiento existente**: `Sí` (Moonshine segmenta en pausas `~28 s / ≤ 30 s` en vez de 1 pasada ilimitada; `GlobalDictationCoordinator` libera `stateLock` antes de copiar/pegar; `FloatingDictationService` usa `START_NOT_STICKY`).

## Contrato técnico y patrones

1. **Segmentación Moonshine (`:core`)**:
   - En `OfflineTranscriptionController.executeTranscribePending`, pasar `allowSplitting = true` siempre en `AudioPauseSegmenter.readSegments(...)` (tanto Whisper como Moonshine), acotando cada llamada a `engine.transcribeChunk()` a `≤ 30 s` (`480_000` muestras).
2. **Desacople de `stateLock` ↔ `MainLooper` (`:core`)**:
   - En `GlobalDictationCoordinator.executeTranscription`, al obtener `TranscriptionOutcome.Completed` con texto no vacío:
     - Verificar `token == sessionGeneration` bajo `stateLock` y salir si ya expiró.
     - Ejecutar **fuera de `stateLock`**: `focusPort.isAccessibilityActive()`, `focusPort.currentFocusedField()`, `clipboardPort.copySensitive(...)`, `focusPort.pasteAtCursor(...)` e `focusPort.insertText(...)`.
     - Precedencia antes de copiar/inyectar: (1) `!accessibilityActive` → aviso sin copiar; (2) `currentSnapshot?.isSensitive == true` → aviso sin copiar; (3) `currentSnapshot == null || !currentSnapshot.isEditable` → copiar `60 s` fuera de lock; (4) `fingerprint != expectedFingerprint` → aviso sin copiar; (5) campo válido → copiar e insertar/pegar fuera de lock.
     - Re-entrar a `synchronized(stateLock)` para publicar el estado final solo si `token == sessionGeneration`. Si expiró (`token != sessionGeneration`) después de haber llamado a `copySensitive(dictatedText)`, invocar `clipboardPort.scheduleClearAfter(0L, dictatedText)` fuera de `stateLock` (limpia solo si el portapapeles aún contiene `dictatedText`, sin tocar contenido ajeno) y no alterar `state`.
3. **Cero I/O/locks de catálogo en hilo UI + aislamiento de ejecutores (`:app`)**:
   - En `DictaSessionController`:
     - Añadir `prefsExecutor = Executors.newSingleThreadExecutor()` exclusivo para lecturas/escrituras ligeras de `SharedPreferences` (`floatingIdleOpacity`, `autoStopSilenceMs`), usando `_uiState.update {}` atómicamente al inicializar.
     - Mantener la publicación de `_catalogUiState` serializada desde `catalogSyncLock` (o un método `publishCatalogSnapshotLocked` invocado desde `downloadExecutor`/`controlExecutor`) para que un ejecutor nunca pise un snapshot más reciente.
     - `readPermissionReadout()` lee `_catalogUiState.value.snapshot.activeModelId` (cero llamadas a `catalogController.snapshot()`). `refreshSnapshot()` despacha la lectura en `controlExecutor` de forma asíncrona.
   - En `MainActivity.kt`, eliminar el `LaunchedEffect(hasActiveTransfer)` que hacía polling cada `250 ms` en `Dispatchers.Main`.
4. **Refresco previo en Accesibilidad (`:app`)**:
   - En `DictaAccessibilityService.performPasteAtCursor` y `performInsertText`, llamar a `runCatching { focused.refresh() }.getOrDefault(false)` **antes** de `extractRawNodeInfo(focused)`. Si retorna `false`, retornar `false` inmediatamente.
5. **Servicio flotante (`:app`)**:
   - En `FloatingDictationService`: retornar `START_NOT_STICKY` en `onStartCommand`. En `renderFloatingState`, si `wasRecording && state is FloatingDictationState.Recording` y no cambió `warningFiveMin`, actualizar únicamente `label.text` sin recrear `GradientDrawable` ni invocar `updateViewLayout`.

## Rutas permitidas para `trabajador` (scoping estático)
1. `core/src/main/kotlin/dev/dictaai/core/stt/OfflineTranscriptionController.kt`
2. `core/src/main/kotlin/dev/dictaai/core/dictation/GlobalDictationCoordinator.kt`
3. `app/src/main/kotlin/dev/dictaai/session/DictaSessionController.kt`
4. `app/src/main/kotlin/dev/dictaai/accessibility/DictaAccessibilityService.kt`
5. `app/src/main/kotlin/dev/dictaai/overlay/FloatingDictationService.kt`
6. `app/src/main/kotlin/dev/dictaai/MainActivity.kt`

*(Prohibido tocar cualquier archivo en `src/test/`, `build.gradle*` o scripts de `.agents/`).*

## Pasos de implementación (5 pasos)
1. **`OfflineTranscriptionController`**: habilitar `allowSplitting = true` también para Moonshine (`≤ 30 s`).
2. **`GlobalDictationCoordinator`**: mover I/O de foco/portapapeles/pegado fuera de `stateLock`, aplicar precedencia `isSensitive` > `!isEditable` > `fingerprint`, y proteger cancelación concurrente con `token == sessionGeneration`.
3. **`DictaAccessibilityService`**: mover `focused.refresh()` antes de `extractRawNodeInfo()` en `performPasteAtCursor` y `performInsertText` abortando si es `false`.
4. **`DictaSessionController` + `MainActivity`**: eliminar llamadas UI a `catalogController.snapshot()`, serializar publicación de `_catalogUiState`, aislar `prefsExecutor`, y quitar el polling de `250 ms` en `MainActivity`.
5. **`FloatingDictationService`**: cambiar a `START_NOT_STICKY` y evitar `GradientDrawable`/`updateViewLayout` redundante en ticks de `Recording`.

## Tests existentes del área (regresión obligatoria)
- `:core`: `FamilySegmentationSpeedTest`, `PauseSegmentationAndAntiLoopTest`, `OfflineTranscriptionControllerTest`, `GlobalDictationCoordinatorTest`, `FocusLossAndTranscribingProgressTest`, `AutoStopDictationTest`
- `:app`: `DictationGlobalSecurityAndSessionTest`, `FloatingUxAndKeepPasteTest`, `KeepPasteAndOverlayTranscribingTest`, `WebPasteInsertionTest`, `WebEditorInspectionTest`, `NodeFieldInspectorTest`

*(Nota de contrato: `FamilySegmentationSpeedTest` tenía una aserción para Moonshine `45 s` en 1 pasada sin cortes; `tester` la actualizará al nuevo contrato seguro `≤ 30 s` tras Pausa 3).*

## Riesgos y mitigaciones
- **Carrera al publicar snapshot del catálogo entre ejecutores**: se serializa la lectura+publicación con un lock dedicado ligero en `DictaSessionController` (nunca en hilo UI).
- **Limpieza de portapapeles tras cancelación concurrente**: `scheduleClearAfter(0L, dictatedText)` en `AndroidClipboardFallback` solo limpia si el clip actual coincide con `dictatedText`, evitando borrar datos ajenos.

## Matriz de verificación (Puerta G4)
| Criterio | Test / Método | Estado | Evidencia |
| :--- | :--- | :--- | :--- |
| `C1` | `T1`: Unitario `:core` (`FamilySegmentationSpeedTest`) — Moonshine `45 s` dividido en segmentos `≤ 30 s` y unión limpia | `VERDE` | `:core:test` (`4598b97` → `ab8db1a`), `BUILD SUCCESSFUL` |
| `C2` | `T2`: Concurrencia con `CountDownLatch` (`GlobalDictationCoordinatorConcurrencyTest`) — `copySensitive()` fuera de `stateLock` y cancelación concurrente segura | `VERDE` | `:core:test` (`4598b97` → `ab8db1a`), `BUILD SUCCESSFUL` |
| `C4` | `T3`: Tabla 3 casos en `:core` (`GlobalDictationCoordinatorConcurrencyTest`) — precedencia `isSensitive` > `!isEditable` en otra app > `fingerprint` distinto | `VERDE` | `:core:test` (`4598b97` → `ab8db1a`), `BUILD SUCCESSFUL` |
| `C3` | `T4`: Unitario `:app` con spy/contador I/O (`CatalogCacheAndSessionTest`) — `readGlobalPermissions` en UI sin llamar `catalogController.snapshot()` | `VERDE` | `:app:testDebugUnitTest` (`4598b97` → `ab8db1a`), `BUILD SUCCESSFUL` |
| `C4` | `T5`: Unitario `:app` con política/nodo fake (`AccessibilityRefreshPolicyTest`) — `refresh()` previo a `extractRawNodeInfo()` y aborto si `false` | `VERDE` | `:app:testDebugUnitTest` (`4598b97` → `ab8db1a`), `BUILD SUCCESSFUL` |
| `C5` | `T6`: Tabla `:app` + política (`FloatingUxAndKeepPasteTest`) — `clampIdleOpacity` (`<0.15f`, `>1.0f`, `NaN`, `±Infinity`) y ticks `Recording` sin re-layout | `VERDE` | `:app:testDebugUnitTest` (`4598b97` → `ab8db1a`), `BUILD SUCCESSFUL` |

## Verificación de Correcciones (`/revisar` — `2026-12-03`)

- **Rango auditado**: `42a0fc7..3025158` (ancla `4598b97`, implementación `ab8db1a`, cierre `3025158`).
- **Confirmación**: `8/8` (`🔴-1`, `🔴-2`, `🟡-1`..`🟡-5` y Moonshine `C1` **`confirmado`**).
- **Determinista**: `verificar-cierre.mjs --verify-red` (`PASA`), `153/153` tests (`85` `:core` + `68` `:app`), `lintDebug` (`0` errores), `assembleDebug` (`BUILD SUCCESSFUL`).
- **Veredicto**: **`APROBADO CON OBSERVACIONES`** (`0 🔴`, `1 🟡-A1` en `CatalogSnapshotCache.publishSerialized`, `3 🟢`).

