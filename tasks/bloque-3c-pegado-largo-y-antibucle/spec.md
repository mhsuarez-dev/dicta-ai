# Spec: Bloque 3C — Pegado Real en Editores/Audios Largos y Anti-Bucle Whisper Tiny

- **Origen**: `./intent.md` · **Estado**: `aprobada`

## Criterios verificables (máx. 3 por bloque)
- `C1`: **Pegado real prioritario y rescate en pérdida de foco**: `NodeFieldInspector.inspect()` marca `preferPasteInsertion = true` para todo campo `isEditable && !isSensitive` (incluso si `supportsPasteAction == false` por portapapeles vacío), manteniendo `preferPasteInsertion = false` y `existingText = null` en campos sensibles/no editables. En `DictaAccessibilityService.performPasteAtCursor()`, el nodo se refresca (`refresh()`) antes de ejecutar `ACTION_PASTE`. Si al concluir una transcripción se perdió el foco (`currentSnapshot == null` o `!isEditable`), `GlobalDictationCoordinator` **no inyecta**, guarda en historial, copia al portapapeles con borrado a `60_000 ms` (`60 s`) y muestra aviso claro.
- `C2`: **Segmentación por pausas y filtro determinista anti-bucle STT**: en grabaciones reales a 16 kHz (`chunkSamples >= 16_000`), el pipeline STT segmenta el PCM16 en bloques de habla de objetivo `15 s` y tope duro `20 s` (`320_000` muestras), cortando en la pausa de menor energía RMS dentro de la ventana de búsqueda (`10 s..20 s`), recortando silencios extremos (conservando margen de `250 ms`) y omitiendo segmentos de silencio puro (si todo el audio es silencio → `NoSpeechDetected` sin invocar al motor). Además, un limpiador determinista en `:core` colapsa cualquier bucle consecutivo de n-gramas de `1..12` palabras repetido `≥ 3` veces seguidas (incluyendo un fragmento prefijo truncado al final del bucle) a `1` sola ocurrencia, preservando repeticiones naturales de `2` veces.
- `C3`: **Progreso y cancelación segura durante transcripciones largas**: `FloatingDictationState.Transcribing(completedChunks, totalChunks)` propaga el progreso real desde `OfflineTranscriptionController` hacia el servicio flotante. Mientras está en `Transcribing`, la píldora muestra `"Transcribiendo…"` (si `totalChunks <= 1`) o `"Transcribiendo X/Y…"` (si `totalChunks > 1`), muestra el botón explícito `✕` para cancelar, e **ignora toques accidentales** sobre el texto/contenedor principal del overlay.

## Prohibido / No cubre
- **Prohibido** inyectar texto o copiar al portapapeles cuando el campo enfocado es sensible (`isSensitive == true`: contraseña, PIN u OTP).
- **Prohibido** inyectar automáticamente o copiar al portapapeles si el usuario cambió a **otra app o a otro campo editable distinto** (`currentSnapshot != null && currentSnapshot.isEditable && fingerprint != expectedFingerprint`) — ese caso conserva estrictamente `"Cambio de pantalla; guardado en historial."`.
- **Prohibido** romper la compatibilidad de `Pcm16ChunkReader.readChunks` / `DEFAULT_CHUNK_SAMPLES` o de tests sintéticos con `chunkSamples < 16_000`, y prohibido cambiar `PASTE_CLIPBOARD_CLEAR_DELAY_MS = 1_200L`.
- **No cubre**: reemplazo de `sherpa-onnx`, descarga de modelos Silero VAD externos (el segmentador es 100% determinista en Kotlin/JVM puro sin descargas ni dependencias nuevas), ni el pulido LLM del Bloque 4.

## Límites y manejo de fallos
- **Valores límite**:
  - Segmentación por pausas (16 kHz): ventana objetivo `240_000` muestras (`15 s`), zona de búsqueda `160_000..320_000` muestras (`10 s..20 s`), tope duro `320_000` muestras (`20 s`, inclusivo: ningún segmento producido supera `320_000` muestras), silencio puro RMS `< 0.008f`, margen de silencio retenido `4_000` muestras (`250 ms`).
  - Anti-bucle n-gramas: longitud de patrón `1..12` palabras; `2` repeticiones consecutivas se preservan intactas (`< 3`), `3` o más repeticiones consecutivas (`≥ 3`) se colapsan a `1`.
  - Progreso overlay: `totalChunks <= 1` → texto sin contador (`"Transcribiendo…"`), `totalChunks >= 2` → `"Transcribiendo X/Y…"` con `completedChunks` acotado a `0..totalChunks`.
  - Portapapeles: tras `ACTION_PASTE` exitoso borra a `1_200 ms`; en fallback manual o pérdida de foco borra a `60_000 ms` (`60 s`).
- **Fallos esperados**:
  - Audio continuo sin pausas silenciosas durante `> 20 s` → corta limpiamente en el mínimo relativo de energía RMS dentro de `10 s..20 s` (sin superar `20 s`).
  - Audio 100% silencioso → 0 segmentos útiles → `NoSpeechDetected`, borra audio efímero, sin guardar historial ni tocar portapapeles.
  - `ACTION_PASTE` devuelve `false` → cae a `ACTION_SET_TEXT`; si también devuelve `false` → mantiene texto copiado 60 s con aviso `"Copiado (60 s); toca Pegar en Gboard."`.
  - Cancelación por `✕` entre segmentos → detiene el bucle sin guardar historial parcial y borra el audio pendiente en flujo global.

## Zonas de atención y políticas (Seguridad / Marca / UX)
- *Auditoría Lector Ingenuo + Saboteador de Supuestos*:
  - **Seguridad portapapeles**: toda escritura al portapapeles usa `EXTRA_IS_SENSITIVE` (Android 13+) y `ClipboardClearScheduler` en `MainLooper`; si el usuario cambia a un campo contraseña durante la transcripción, jamás se copia al portapapeles.
  - **Hilo UI / Concurrencia**: la segmentación PCM16 y el filtro anti-bucle corren siempre en `transcriptionExecutor` (jamás en hilo UI); `FloatingDictationState` se actualiza con `.update {}` y protegido por `token == sessionGeneration` para que callbacks tardíos de progreso no pisen `Idle` ni `Notice`.
  - **Compatibilidad Gboard**: la píldora `Transcribing` conserva `FLAG_NOT_FOCUSABLE` y nunca roba el foco al campo de texto ni oculta el teclado.

## Comportamiento / Interfaz esperada
1. Usuario dicta en Google Keep (incluso con portapapeles vacío) → `dicta-ai` copia brevemente, ejecuta `ACTION_PASTE`, el texto se inserta de forma real, editable y persistente al salir, y el portapapeles se limpia a los `1,2 s`.
2. Usuario dicta un audio de 35–60 s con Whisper Tiny → el audio se divide en pausas naturales (`≤ 20 s`), la píldora muestra `"Transcribiendo 1/3…"` con botón `✕` separado (tocar el texto no cancela), cualquier bucle de repetición residual se colapsa, y el texto final se pega completo.
3. Si durante la transcripción larga el teclado/campo pierde foco (sin ser contraseña ni otra app) → el texto se guarda en historial y queda copiado 15 s para pegarlo con un toque.
