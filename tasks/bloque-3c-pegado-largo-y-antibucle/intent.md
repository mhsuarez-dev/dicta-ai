# Intent: Bloque 3C — Pegado Real en Editores/Audios Largos y Anti-Bucle Whisper Tiny

- **Estado**: `cerrada`
- **Riesgo**: `Medio` — *Motivo*: modifica la prioridad de inserción `ACTION_PASTE`, el rescate en pérdida de foco, el segmentador por pausas y el post-procesado anti-repetición STT en `:core` y `:app`; el bloqueo de campos contraseña/PIN/OTP y el aislamiento local permanecen intactos.
- **Ruta y Estrategia**: `Con flujo` · `Tests formales`

## Problema
- En Google Keep (y editores similares), el texto dictado seguía inyectándose con `ACTION_SET_TEXT` porque Android omite `ACTION_PASTE` de `node.actionList` cuando el portapapeles está vacío; el texto aparecía visualmente pero no se dejaba editar y desaparecía al salir de la nota.
- En dictados largos, si durante la transcripción en CPU se pierde temporalmente el foco de entrada, el texto no se pegaba ni quedaba en el portapapeles; además, tocar la píldora `"Transcribiendo…"` cancelaba el dictado por error y no mostraba progreso.
- Con Whisper Tiny en audios mayores a varios segundos, el troceado ciego cada 30 s sin detección de pausas ni filtro anti-repetición provocaba bucles infinitos de frases repetidas (p. ej. `"la autoridad de la autoridad de la autoridad..."`).

## Resultado esperado (hipótesis)
- Todo campo editable no sensible (Google Keep, Chrome, apps de notas y mensajería) intenta primero pegado real (`ACTION_PASTE`), persistiendo el texto correctamente al editar y salir de la nota.
- Si se pierde el foco de entrada durante un dictado largo (en entorno no sensible), el texto queda copiado en el portapapeles por 60 s (marcado sensible) y guardado en historial.
- Whisper Tiny transcribe audios largos en segmentos cortados por pausas naturales (`≤ 20 s`) omitiendo silencios y colapsando cualquier bucle de repetición de `≥ 3` ocurrencias consecutivas.
- La píldora flotante muestra progreso (`X/Y`) durante transcripciones multi-segmento y requiere tocar el botón `✕` explícito para cancelar.

## Usuarios, sistemas y restricciones
- **Afectados**: `:core` (`dev.dictaai.core.dictation`, `dev.dictaai.core.stt`) y `:app` (`NodeFieldInspector`, `DictaAccessibilityService`, `AndroidClipboardFallback`, `FloatingDictationService`, `MainActivity`).
- **Restricciones**: STT 100% local, cero telemetría, cero logs con texto dictado, bloqueo estricto en campos contraseña/PIN/OTP (jamás inyectar ni copiar sobre ellos), compatibilidad con Gboard (`FLAG_NOT_FOCUSABLE`) y sin `android.*` en `:core`.

## Preguntas abiertas resueltas
1. **Prioridad de pegado**: intentar `ACTION_PASTE` primero en **todo campo editable no sensible** (fallback automático a `ACTION_SET_TEXT` y luego portapapeles 60 s).
2. **Pérdida de foco en dictado largo y tiempo de respaldo**: copiar al portapapeles por **60 s** (`EXTRA_IS_SENSITIVE`) + guardar en historial cuando el foco se pierde (sin ser campo sensible ni otra app/campo activo), manteniendo limpieza rápida a `1,2 s` cuando el auto-pegado `ACTION_PASTE` acierta.
3. **Anti-bucle Whisper Tiny**: combinar **corte en pausas naturales** (segmentos más cortos sin silencio sobrante) + **filtro determinista anti-bucle** en `:core`.
4. **UX durante transcripción larga**: mostrar progreso (`⏳ X/Y…`) y botón `✕` separado, evitando cancelaciones accidentales al tocar la etiqueta.
