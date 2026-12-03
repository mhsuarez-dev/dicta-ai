# Intent: Bloque 3E — Estabilidad de Memoria, Concurrencia y Cierre de Bloque 3

## Qué queremos lograr
Resolver los hallazgos de la auditoría `/revisar` (`2 🔴`, `5 🟡`) y el fallo real reproducido con Moonshine en botón flotante sobre el navegador (muerte del proceso en segundo plano antes de guardar historial, haciendo desaparecer el botón y perder el dictado).

## Decisiones validadas con el usuario
1. **Segmentación segura en Moonshine**: partir en pausas igual que Whisper (`~28 s`, máximo duro `30 s`) para evitar picos de RAM nativa en C++ cuando `dicta-ai` corre en segundo plano detrás de un navegador.
2. **Romper deadlock `stateLock` ↔ `MainLooper` (`🔴-1`)**: ejecutar `copySensitive()`, `pasteAtCursor()` e `insertText()` **fuera de `stateLock`**, validando `token == sessionGeneration` antes y después para no dejar datos tardíos ni bloquear la UI `1,5 s`.
3. **Cero I/O ni locks de catálogo en hilo UI (`🔴-2`)**: usar caché en memoria actualizada desde hilos de fondo para `catalogController.snapshot()` y eliminar el polling síncrono en `MainActivity`.
4. **Foco no editable en otra app (`🟡-2`)**: si al terminar la transcripción el foco actual es `!isEditable` (incluso en otra app), copiar `60 s` al portapapeles además de guardar en historial, y cubrirlo con test explícito.
5. **Resto de observaciones (`🟡-1`, `🟡-3`, `🟡-4`, `🟡-5`)**: refrescar nodo antes de validar sensibilidad, separar ejecutor de preferencias/UI de operaciones largas y proteger estado con `.update {}`, usar `START_NOT_STICKY` + evitar doble `updateViewLayout` en ticks de reloj, y cubrir `clampIdleOpacity` (`NaN`/límites).

## Qué NO entra en este bloque
- Cambios de diseño visual o nuevas pantallas.
- Bloque 4 (mini-LLM local) ni Bloque 5 (BYOK).
