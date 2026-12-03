# Spec: Bloque 3D — Velocidad STT, Auto-Detención por Silencio y UX Flotante Refinada

- **Origen**: `./intent.md` · **Estado**: `aprobada`

## Criterios verificables (máx. 3 por bloque)
- `C1`: **Pipeline STT optimizado por familia de motor y 4 hilos CPU**:
  - Para modelos `SttEngineFamily.WHISPER` (ventana de 30 s): en grabaciones reales a 16 kHz (`chunkSamples >= 16_000`), si el audio útil (tras recortar silencios extremos) es `≤ 30 s` (`≤ 480_000` muestras), se envía en **1 solo segmento** sin cortes. Si supera `30 s`, `AudioPauseSegmenter` corta en la pausa de menor energía RMS dentro de `22 s..30 s` (`352_000..480_000` muestras) con objetivo `28 s` (`448_000`) y tope duro `30 s` (`480_000`), conservando margen de `250 ms`, descarte de silencios largos y el filtro anti-bucle `WhisperRepetitionCleaner`.
  - Para modelos `SttEngineFamily.MOONSHINE` (sin límite de 30 s): no se divide por límite de tiempo; se recortan silencios inicial y final (o `NoSpeechDetected` si es todo silencio) y se entrega en **1 solo segmento** completo (hasta `maxSamples`).
  - `SherpaOnnxSttEngine` calcula hilos con `resolveThreadCount(availableProcessors)` = `availableProcessors.coerceIn(1, 4)` (en lugar de `2` fijos).
- `C2`: **Auto-detención por silencio (End-of-Speech) con opción manual y ajuste persistido**:
  - Nuevo componente puro en `:core` (`EndOfSpeechDetector`) que analiza buffers PCM16 (16 kHz) por energía RMS (`umbral = 0.008f`): solo se arma tras acumular `≥ 300 ms` de habla real; una vez armado, cualquier frame con habla reinicia el contador de silencio; si el silencio continuo alcanza `silenceTimeoutMs` (por defecto `2_000 ms`), dispara una única vez la señal de fin de habla.
  - Cuando `silenceTimeoutMs <= 0` (desactivado), jamás dispara.
  - En flujo global, `GlobalDictationCoordinator.onSilenceDetected()` detiene la grabación y lanza la transcripción automáticamente (mismo flujo seguro que detención manual, incluyendo descarte si `< 0,5 s` y respeto a foco/campos sensibles). El toque manual sigue funcionando siempre.
  - La configuración de auto-detención (`Desactivado`, `1,5 s`, `2,0 s` predeterminado, `3,0 s`) se expone en ajustes de `MainActivity` y se persiste en `SharedPreferences` fuera del hilo UI.
- `C3`: **UX flotante refinada (42 dp, 40% opacidad, texto dinámico y confirmación de `✕`)**:
  - En reposo (`Idle`), el círculo flotante mide `42 dp` (`IDLE_CIRCLE_DP = 42f`) y `OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY` es `0.40f` (`40%`).
  - Durante `Transcribing`, la píldora **no muestra fracciones `X/Y`**; rota dinámicamente entre mensajes breves (`"Transcribiendo…"`, `"Procesando…"`, `"Casi listo…"`) vía política testeable (`OverlayTranscribingPolicy`) cada `~1,2 s` mientras dura la transcripción.
  - Durante `Recording` y `Transcribing`, pulsar `✕` requiere **confirmación inline en 2 toques** (sin abrir diálogos modales ni perder `FLAG_NOT_FOCUSABLE`): el 1.er toque arma la confirmación (cambia la etiqueta de `✕` a `"¿Cancelar?"`), un 2.º toque en `✕` entre `300 ms` y `3_000 ms` cancela y descarta; si pasan `> 3_000 ms` o cambia el estado / se pulsa detener, se desarma automáticamente sin cancelar.

## Prohibido / No cubre
- **Prohibido** añadir cronómetros o métricas visibles en el historial o UI de la app.
- **Prohibido** cambiar el modelo predeterminado del catálogo (el usuario elige el modelo en ajustes).
- **Prohibido** usar `AlertDialog` o ventanas con foco para la confirmación de `✕` (rompería Gboard y perdería el foco del campo de texto).
- **Prohibido** romper las reglas de seguridad existentes (bloqueo en contraseña/PIN/OTP, sin texto dictado en logs, sin `android.*` en `:core`, portapapeles `60 s` / `1,2 s`, `ACTION_PASTE` prioritario).
- **No cubre**: descarga de modelos VAD externos (Silero/TenVad), ni optimización del mini-LLM (pertenece al Bloque 4).

## Límites y manejo de fallos
- **Valores límite**:
  - Whisper `AudioPauseSegmenter`: `TARGET = 448_000` (`28 s`), `SEARCH_MIN = 352_000` (`22 s`), `HARD_MAX = 480_000` (`30 s`); audio útil `≤ 480_000` muestras → `1` segmento.
  - Moonshine: `maxSegmentSamples = Int.MAX_VALUE` (sin corte por duración); audio 100% silencioso → `0` segmentos → `NoSpeechDetected`.
  - Hilos STT: `availableProcessors <= 0` → `1`; `1..4` → `availableProcessors`; `>= 4` → `4`.
  - `EndOfSpeechDetector`: `MIN_SPEECH_MS = 300L`, `DEFAULT_SILENCE_TIMEOUT_MS = 2_000L`, opciones válidas `0L` (off), `1_500L`, `2_000L`, `3_000L`. Silencio inicial prolongado antes de hablar → **no** dispara.
  - Confirmación `✕`: ventana válida `[300 ms, 3_000 ms]`; doble rebote `< 300 ms` se ignora; toque `> 3_000 ms` vuelve a armar confirmación en lugar de cancelar.
  - Opacidad por defecto: `0.40f` (rango `0.15f..1.0f` intacto; si el usuario ya guardó otro valor en `SharedPreferences`, se respeta).
- **Fallos esperados**:
  - Auto-stop dispara justo cuando el usuario también pulsa detener manualmente → `GlobalDictationCoordinator` serializa bajo `stateLock`: la segunda llamada es no-op y no lanza doble transcripción.
  - Auto-stop en ambiente ruidoso (RMS siempre `>= 0.008f`) → simplemente no se auto-detiene y el usuario detiene manualmente tocando la píldora.
  - Audio Whisper `> 30 s` sin pausas silenciosas → corta en el mínimo relativo de RMS dentro de `22 s..30 s` sin exceder `30 s`.

## Zonas de atención y políticas (Seguridad / Marca / UX)
- *Auditoría Lector Ingenuo + Saboteador de Supuestos*:
  - **Anti-rebote en `✕`**: un doble toque accidental muy rápido (`< 300 ms`) no puede confirmar cancelación; exige pausa intencional `>= 300 ms` y `<= 3_000 ms`.
  - **Sin pérdida de foco Gboard**: la confirmación de `✕` vive dentro del mismo `LinearLayout` con `FLAG_NOT_FOCUSABLE`.
  - **Concurrencia**: `EndOfSpeechDetector` corre en el hilo de lectura de `AndroidAudioRecorder` (sin alojar memoria por frame ni bloquear I/O) y notifica por `mainHandler.post` al coordinador; la lectura/escritura de preferencias de silencio corre en `controlExecutor` (nunca disco en hilo UI).
  - **Tests existentes que cambian de contrato**: `PauseSegmentationAndAntiLoopTest` (constantes `HARD_MAX_SAMPLES` 20 s → 30 s), `FloatingUxAndKeepPasteTest` (`DEFAULT_IDLE_OPACITY` 0.30f → 0.40f) y `KeepPasteAndOverlayTranscribingTest` (etiqueta sin `X/Y` → rotación dinámica) deberán ser actualizados explícitamente por `tester` en el commit ancla.

## Comportamiento / Interfaz esperada
1. Usuario dicta 20 s con Whisper Tiny y hace una pausa de 2 s al terminar → la grabación se detiene sola, procesa en **1 sola pasada** con 4 hilos mostrando `"Transcribiendo…"` → `"Procesando…"` (sin `1/4`) y pega el texto.
2. Usuario dicta 45 s con Moonshine Español → no se corta en trozos; transcribe en 1 sola pasada con 4 hilos y pega completo.
3. En reposo, el botón flotante es un círculo compacto de `42 dp` al `40%` de opacidad.
4. Mientras graba, si roza `✕` sin querer, cambia a `"¿Cancelar?"` durante 3 s y **no pierde la grabación**; solo si vuelve a tocar `✕` para confirmar se descarta.
