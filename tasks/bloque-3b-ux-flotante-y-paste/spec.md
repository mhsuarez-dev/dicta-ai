# Spec: Bloque 3B — UX Botón Flotante (Círculo `🎙`, Opacidad, Zona `✕`) + Fix Pegado Google Keep

- **Origen**: `./intent.md` · **Estado**: `aprobada`

## Criterios verificables (máx. 3 por bloque)
- `C1` *(Pegado real en Google Keep y editores modernos)*: Cuando un campo editable no sensible expone `AccessibilityNodeInfo.ACTION_PASTE` (ej. Google Keep, Compose `TextField`, Chrome, WhatsApp), `DictaAccessibilityService` marca `supportsPasteAction = true` en `RawNodeInfo` y `NodeFieldInspector.inspect` activa `preferPasteInsertion = true`, priorizando `ACTION_PASTE` (con limpieza de portapapeles a `1,2 s`) para actualizar el estado interno real de la app destino; si `ACTION_PASTE` devuelve `false`, cae a `ACTION_SET_TEXT` y luego al fallback de portapapeles `15 s`.
- `C2` *(Círculo `🎙` y opacidad configurable)*: En `Reposo` (`Idle`) y sin arrastre activo, el botón flotante se renderiza como un círculo compacto con únicamente el emoji `🎙` y la opacidad configurada por el usuario (`0.15f..1.0f`, por defecto `0.30f`, acotada/persistida en `SharedPreferences` y editable con un slider en `MainActivity` con efecto inmediato). Al iniciar arrastre, `Grabando`, `Transcribiendo` o `Notice`, la opacidad pasa a `1.0f` y en estados activos/aviso se expande a píldora, volviendo a círculo + opacidad configurada al regresar a `Reposo`.
- `C3` *(Zona inferior central `✕` al arrastrar)*: Al superar el umbral de arrastre (`touchSlop`), aparece una vista de cierre circular `✕` en el centro inferior del área segura (`WindowInsets`, `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`). Cuando el centro del botón flotante entra dentro del radio de captura de la zona `✕`, la zona `✕` cambia a estilo resaltado (rojo / escala mayor); si se suelta dentro de esa zona, se cancela cualquier grabación/transcripción en curso (borrando audio efímero), se limpia el portapapeles pendiente del servicio y se detiene `FloatingDictationService`. Si se suelta fuera, la zona `✕` se oculta y el botón permanece exactamente donde se soltó (acotado al área segura).

## Prohibido / No cubre
- **Prohibido**:
  - Permitir opacidad `< 15%` (`0.15f`) que vuelva invisible/inencontrable el botón flotante.
  - Que la ventana de la zona `✕` robe el foco o bloquee toques de otras apps (debe usar `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`).
  - Dejar la vista `✕` colgada en `WindowManager` si el arrastre se cancela (`ACTION_CANCEL`) o si el servicio se destruye (`onDestroy`).
  - Dejar grabaciones o audios efímeros huérfanos al cerrar el servicio desde la zona `✕`.
  - Romper la protección de campos de contraseña/PIN/OTP (`isSensitive = true` jamás activa pegado ni lectura de texto).
- **No cubre**:
  - Ajuste magnético automático a bordes laterales (el botón se queda donde se suelte).
  - Mini-LLM local (Bloque 4) ni BYOK (Bloque 5).

## Límites y manejo de fallos
- **Valores límite**:
  - **Opacidad en reposo**: `mín = 0.15f` (`15%`), `defecto = 0.30f` (`30%`), `máx = 1.0f` (`100%`). Cualquier valor fuera de rango (`< 0.15f`, `> 1.0f`, `NaN`) se acota (`coerceIn(0.15f, 1.0f)` o cae a `0.30f` si `NaN`).
  - **Radio de captura de `✕`**: hit-test basado en distancia euclidiana entre el centro del botón flotante y el centro del círculo `✕` (`<= dismissRadiusPx`, incluyendo margen ergonómico). En el límite exacto (`== radius`) cuenta como dentro; `radius + 1 px` cuenta como fuera.
  - **Toque simple vs arrastre**: si no se supera `touchSlop`, la zona `✕` nunca se muestra y el evento actúa como toque normal de dictado.
- **Fallos esperados**:
  - **`ACTION_CANCEL` durante arrastre**: oculta la zona `✕`, restaura opacidad de reposo si sigue en `Idle` y no cierra el servicio.
  - **Error de `WindowManager` al añadir/remover la vista `✕`**: encapsulado con `runCatching` para nunca crashear el servicio flotante.
  - **Rotación de pantalla durante o tras el arrastre**: recalcula límites seguros (`WindowInsets`) y mantiene tanto el botón como la posición de la zona `✕` dentro de pantalla.

## Zonas de atención y políticas (Seguridad / Marca / UX)
- **Chequeo Lector Ingenuo + Saboteador de Supuestos (Medio)**:
  - *Aclara tamaño al expandirse/contraerse*: al pasar de círculo `🎙` a píldora (`Grabando`/`Notice`) cerca del borde derecho, `clampAndUpdateOverlayPosition()` re-ajusta `x` para que la píldora no se corte fuera de pantalla; al volver a círculo, conserva posición válida.
  - *Aclara `supportsPasteAction` en contraseñas*: en `NodeFieldInspector.inspect`, si `isSensitive == true`, `preferPasteInsertion` permanece `false` (aunque el nodo tuviera `ACTION_PASTE`).
  - *Aclara preferencia local*: `SharedPreferences` guarda solo un `Float` de opacidad (sin PII ni textos dictados); `android:allowBackup="false"` sigue activo.

## Comportamiento / Interfaz esperada
- **En `MainActivity` (dentro de `FloatingDictationCard`)**:
  - Etiqueta `"Opacidad en reposo: XX%"` + `Slider` (`15%`–`100%`) que persiste inmediatamente y actualiza el botón flotante en vivo si está activo.
- **En `FloatingDictationService`**:
  - `Idle` sin arrastre: círculo `~48–52 dp` con solo `🎙` centrado y `alpha = idleOpacity`.
  - `Recording` / `Transcribing` / `Notice`: píldora opaca (`alpha = 1.0f`) con texto de estado (y botón `✕` inline para cancelar grabación sin cerrar el servicio).
  - Arrastrando (`dragging == true`): botón a `alpha = 1.0f` + aparece círculo `✕` centrado abajo; al entrar en su radio se resalta en rojo/escala; al soltar dentro cierra el servicio limpiamente.
