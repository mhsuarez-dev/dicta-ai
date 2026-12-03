# Intent: Bloque 3B — UX Botón Flotante (Círculo `🎙`, Opacidad, Zona `✕`) + Fix Pegado Google Keep

- **Estado**: `cerrada`
- **Riesgo**: `Medio` — *Motivo*: modifica la UX del overlay flotante (geometría de arrastre, cierre del servicio y preferencia local de opacidad) y prioriza `ACTION_PASTE` en campos que lo soporten para corregir editores con estado interno (Google Keep, Compose, web).
- **Ruta y Estrategia**: `Con flujo` · `Tests formales` (JUnit 4 en `:app` para lógica pura de opacidad/clamping, geometría de zona `✕` y detección `supportsPasteAction`, más regresión completa en `:core` y `:app`).

## Problema
1. En **Google Keep** (y editores con estado interno), `ACTION_SET_TEXT` imprime el texto visualmente sin actualizar el modelo interno de la nota (al pulsar Enter/Espacio el cursor salta al inicio y al salir la nota queda en blanco).
2. El botón flotante actual muestra el texto `"🎙 Dictar"` con opacidad fija y solo se desactiva abriendo `MainActivity` o la notificación.

## Resultado esperado (hipótesis)
- Al dictar en Google Keep, Chrome, WhatsApp o Notas, el texto se pega mediante `ACTION_PASTE` (actualizando el modelo interno real de la app y guardándose al salir).
- En reposo, el botón flotante es un círculo compacto con solo `🎙` y opacidad muy baja configurable desde `MainActivity` (`15%–100%`, defecto `30%`); al arrastrarlo aparece la zona `✕` inferior central para desactivarlo con un gesto.

## Usuarios, sistemas y restricciones
- **Afectados**: `:app` (`FloatingDictationService`, `DictaAccessibilityService`, `NodeFieldInspector`, `DictaSessionController`, `MainActivity`, `strings.xml`).
- **Restricciones**: mantener `FLAG_NOT_FOCUSABLE` (sin ocultar Gboard), `android:allowBackup="false"`, cero logs con texto dictado, borrado seguro de audio efímero al cerrar desde `✕`, y cero regresión en los tests de Bloque 3.

## Preguntas abiertas resueltas
- **Rango de opacidad en reposo**: `15%` a `100%`, por defecto `30%` (persistido localmente).
- **Arrastrar a `✕` durante `Grabando` / `Transcribiendo`**: cancelar dictado, borrar audio efímero y cerrar servicio flotante.
- **Forma al grabar/avisar**: círculo compacto `🎙` en reposo → se expande a píldora al grabar/transcribir/avisar → vuelve a círculo al regresar a reposo.
- **Posición al soltar fuera de `✕`**: quedarse exactamente donde el usuario lo suelte (acotado al área segura).
