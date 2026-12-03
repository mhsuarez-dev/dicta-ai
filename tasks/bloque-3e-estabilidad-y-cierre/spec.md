# Spec: Bloque 3E — Estabilidad de Memoria, Concurrencia y Cierre de Bloque 3

- **Intent**: `./intent.md`
- **Riesgo**: `Alto` (Accesibilidad global, portapapeles sensible, concurrencia UI/background y memoria nativa en segundo plano)

## Requisitos Funcionales y de Estabilidad

### R1. Segmentación segura de Moonshine en audios largos
- `OfflineTranscriptionController` aplica segmentación por pausas (`allowSplitting = true`) tanto para **Whisper** como para **Moonshine** (`~28 s`, tope duro `30 s` en `AudioPauseSegmenter`).
- Ninguna llamada a `engine.transcribeChunk()` recibe más de `30 s` (`480_000` muestras a `16 kHz`) cuando se usa segmentación por pausas.
- El texto resultante de múltiples segmentos se une y limpia con `WhisperRepetitionCleaner` como en Whisper.

### R2. Ejecución de portapapeles e inserción fuera de `stateLock` (`🔴-1`)
- En `GlobalDictationCoordinator.executeTranscription`, al recibir `TranscriptionOutcome.Completed`:
  - La lectura de `focusPort.isAccessibilityActive()`, `focusPort.currentFocusedField()`, `clipboardPort.copySensitive(...)`, `focusPort.pasteAtCursor(...)` y `focusPort.insertText(...)` se ejecuta **sin retener `stateLock`**.
  - Antes de copiar o insertar, y antes de emitir el estado final (`Idle` o `Notice`), se verifica `token == sessionGeneration` bajo `stateLock`.
  - Si `token != sessionGeneration` tras `copySensitive()` (por cancelación o nueva grabación en curso), no se sobrescribe `state`, no se programa `scheduleClearAfter(60s/1.2s)`, y solo se limpia el portapapeles si coincide con `dictatedText` de esa sesión (`scheduleClearAfter(0L, dictatedText)` o equivalente seguro que no borre contenido ajeno).

### R3. Cero I/O de disco ni locks de catálogo en el hilo UI (`🔴-2`)
- `DictaSessionController` mantiene en memoria el último `SttCatalogSnapshot` conocido en `_catalogUiState` (estado inicial vacío hasta que termine la carga inicial en background). Todas las publicaciones de snapshot ocurren de forma serializada/monotónica desde hilos de fondo (`downloadExecutor`/`controlExecutor`) para evitar que un ejecutor pise un snapshot más reciente.
- `readPermissionReadout()` en hilo UI lee exclusivamente `_catalogUiState.value.snapshot.activeModelId` (cero llamadas síncronas a `catalogController.snapshot()`). `refreshSnapshot()` agenda la lectura en `controlExecutor` sin bloquear el hilo UI.
- `MainActivity` no ejecuta polling síncrono cada `250 ms` contra `catalogController.snapshot()` en `Dispatchers.Main`; observa el `StateFlow` `catalogUiState` actualizado por progreso/fin de descarga.

### R4. Seguridad en Accesibilidad y foco no editable (`🟡-1`, `🟡-2`)
- Tanto `DictaAccessibilityService.performPasteAtCursor` como `performInsertText` invocan `focused.refresh()` **antes** de `extractRawNodeInfo(focused)`. Si `refresh()` retorna `false`, abortan devolviendo `false` (no operan sobre un nodo obsoleto).
- Precedencia explícita en `GlobalDictationCoordinator`:
  1. Primero comprobar `currentSnapshot != null && currentSnapshot.isSensitive` → **nunca** copiar ni inyectar; solo mostrar `"Cambio de pantalla; guardado en historial."`.
  2. Luego comprobar `currentSnapshot == null || !currentSnapshot.isEditable` (incluyendo cambio a otra app con foco no editable) → copiar `60 s` al portapapeles (`EXTRA_IS_SENSITIVE = true`) con aviso `"Foco perdido; copiado 60 s y guardado en historial."`.
  3. Luego comprobar `currentSnapshot.fingerprint == null || currentSnapshot.fingerprint != expectedFingerprint` → no copiar ni inyectar; mostrar `"Cambio de pantalla; guardado en historial."`.

### R5. Aislamiento de ejecutores, estado inicial y servicio flotante (`🟡-3`, `🟡-4`, `🟡-5`)
- `DictaSessionController` separa las lecturas/escrituras ligeras de `SharedPreferences` en un ejecutor ligero dedicado (distinto de `controlExecutor` usado para `refreshIntegrity` / `unloadEngine`) y actualiza `floatingIdleOpacity` / `autoStopSilenceMs` atómicamente dentro de `_uiState.update {}` sin carreras TOCTOU.
- `FloatingDictationService.onStartCommand` retorna `START_NOT_STICKY`. En `renderFloatingState`, los ticks de `Recording` solo actualizan `primaryLabel.text` sin recrear `GradientDrawable` ni llamar a `updateViewLayout` si el tamaño y la fase no cambiaron.
- `OverlayAppearancePolicy.clampIdleOpacity` queda cubierto para `< 0.15f`, `> 1.0f`, `NaN` y `±Infinity`.

## Criterios de Aceptación
- `C1`: Audios largos (> `30 s`, p. ej. `45 s`) con Moonshine se dividen en segmentos `≤ 30 s` y transcriben sin errores.
- `C2`: `copySensitive()` / `pasteAtCursor()` no se invocan reteniendo `stateLock`; una cancelación concurrente mientras corre `copySensitive()` no bloquea el hilo principal ni deja programación tardía de portapapeles.
- `C3`: Las consultas de permisos/estado desde UI no adquieren `SttCatalogController.lock` ni hacen I/O síncrono en disco.
- `C4`: `performPasteAtCursor` refresca el nodo antes de inspeccionar sensibilidad; foco `!isEditable` en otra app copia `60 s`; foco `isSensitive` o `isEditable` de otro campo no copia ni pega.
- `C5`: `FloatingDictationService` retorna `START_NOT_STICKY`, evita `updateViewLayout` redundante en ticks de `Recording`, `SharedPreferences` de UI no compite con `controlExecutor`, y `clampIdleOpacity` cubre límites y `NaN`/`Infinity`.
