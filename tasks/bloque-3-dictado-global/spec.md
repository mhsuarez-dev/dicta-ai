# Spec: Bloque 3 — Botón flotante global, Accesibilidad (Gboard) e Historial

- **Origen**: `./intent.md` · **Estado**: `aprobada`

## Criterios verificables (máx. 3 por bloque)
- `C1` *(Botón flotante, FGS y permisos guiados)*: Desde `MainActivity`, el usuario ve un aviso transparente de `AccessibilityService` (qué hace: insertar texto en cursor; qué NO hace: leer contraseñas, otras pantallas ni enviar audio; plan B: modo teclado IME si Google Play lo requiriera) y puede activar/desactivar el botón flotante arrastrable (`ForegroundService` tipo `microphone` con notificación activa). La app valida `RECORD_AUDIO`, `SYSTEM_ALERT_WINDOW`, `AccessibilityService` habilitado (y `POST_NOTIFICATIONS` en Android 13+ para la notificación del servicio); si falta alguno o Android 13+/batería desactiva Accesibilidad, muestra estado claro y acceso directo a Ajustes.
- `C2` *(Dictado global, bloqueo de contraseñas e inserción segura)*: Al tocar el botón flotante en `Reposo`, valida permisos, modelo STT activo y que exista un campo editable enfocado no sensible. Si no hay campo editable enfocado (`null` o no editable) o si es contraseña/PIN/OTP, bloquea el inicio, muestra aviso en el overlay y **no graba**. Si es válido, captura audio efímero (mín. `500 ms`, aviso `4:30`, tope `5:00` con auto-detención y transcripción) sin robar foco (`FLAG_NOT_FOCUSABLE`) ni interferir con Gboard (`sin flagRequestFilterKeyEvents`). Al tocar para detener (o al llegar a `5:00`), transcribe 100% offline, valida que el foco siga en el **mismo paquete y mismo campo** (huella: `packageName + windowId + viewIdResourceName`, o `className + posición` si el ID es nulo) e inserta el texto vía `ACTION_SET_TEXT` respetando texto previo y selección (autorizado leer `text`/`selection` **solo** del nodo objetivo ya validado, ignorando `text` si `isShowingHintText == true`).
- `C3` *(Fallback seguro, portapapeles 15 s e historial)*: Todo dictado transcrito con éxito (no vacío) se guarda en el historial Local-First (solo texto final) y borra el audio efímero. Si cambió el paquete o la huella del campo, o si Accesibilidad fue revocada durante la transcripción, **no inyecta** y muestra aviso en el overlay (*"Cambio de pantalla; guardado en historial"*). Si el campo sigue siendo el mismo pero rechaza la inserción o `selectionStart < 0` con texto previo existente (ej. WebView sin rango de cursor, para no sobrescribir texto previo), activa el fallback: copia al portapapeles (con `EXTRA_IS_SENSITIVE` en API 33+), avisa en el overlay y programa su borrado automático a los **15 s** (`15_000 ms`).

## Máquina de estados del botón flotante (unívoca)
- `Reposo` + toque → valida permisos, modelo STT y campo editable no sensible → pasa a `Grabando` (o a `Error/Aviso` `3 s` si falla).
- `Grabando` + toque → detiene captura y pasa a `Transcribiendo` (si `< 500 ms`, descarta y pasa a `Error/Aviso` `3 s`).
- `Grabando` + botón secundario `X` (o arrastre a zona cancelar) → cancela captura, borra audio efímero y vuelve a `Reposo`.
- `Transcribiendo` + toque → cancela transcripción, descarta audio efímero y vuelve a `Reposo`.
- `Error/Aviso` (auto-ocultable a los `3 s`) + toque → vuelve inmediatamente a `Reposo` sin iniciar grabación accidental.

## Prohibido / No cubre
- **Prohibido**:
  - Grabar audio o inyectar texto cuando el foco actual es contraseña, PIN, OTP, web-password o campo sensible, o cuando no hay ningún campo editable enfocado.
  - Leer o almacenar en historial/logs el contenido de otros campos de la pantalla externa (solo se lee `text`/`selection` del único nodo objetivo validado al momento de reconstruir `antes + dictado + después`).
  - Inyectar texto si cambió el paquete de app o la huella del campo respecto al inicio del dictado.
  - Sobrescribir texto previo existente cuando `selectionStart < 0` (en ese caso usar fallback portapapeles).
  - Omitir el borrado del portapapeles a los 15 s (o al detener el servicio); si el SO permite leer el clip actual y el usuario ya lo cambió por otro, no borrar el clip nuevo del usuario *(PROPUESTO: en Android 10+ donde el SO bloquea leer el portapapeles en segundo plano, ejecutar `clearPrimaryClip()` a los 15 s igualmente para garantizar limpieza del dictado)*.
  - Cancelar o descartar el dictado flotante cuando `MainActivity` pasa a `onStop`, o robar el foco de Gboard con la ventana overlay.
- **No cubre**:
  - Pulido con mini-LLM local (Bloque 4) ni BYOK nube (Bloque 5).
  - Implementación del teclado IME de respaldo (solo se documenta en el aviso transparente).
  - Cifrado de BD de historial ni sincronización en nube.

## Límites y manejo de fallos
- **Valores límite**:
  - **Grabación**: `mín = 500 ms` (`499 ms` descartado), aviso `4:30`, `máx = 5:00` (al llegar a `5:00` detiene y transcribe automáticamente).
  - **Texto transcrito vacío/solo espacios**: no inyecta, no toca portapapeles, no guarda en historial y muestra `Error/Aviso` (`3 s`).
  - **Ventana portapapeles**: `15_000 ms` exactos; cancelable si se detiene el servicio (limpiando el clip propio pendiente).
  - **Posición del overlay**: acotada al área segura visible (`WindowInsets` de barras de sistema e IME cuando aplique) para que el botón siga accesible junto a Gboard y tras rotar pantalla.
- **Fallos esperados**:
  - **Falta permiso o Accesibilidad/Overlay desactivados al iniciar**: no graba; muestra `Error/Aviso` (`3 s`) con acceso a la app/Ajustes.
  - **Revocación de Accesibilidad o Overlay durante `Grabando` / `Transcribiendo`**: no intenta inyectar; si ya estaba transcribiendo, guarda el texto en historial y limpia el audio efímero; si estaba grabando y pierde overlay/servicio, cancela y borra audio efímero.
  - **No hay modelo STT activo**: bloquea inicio con `Error/Aviso` (`3 s`) indicando seleccionar/descargar modelo en la app.
  - **Fallo de transcripción**: limpia audio efímero según política de Bloque 2, no inyecta y muestra `Error/Aviso` (`3 s`).

## Zonas de atención y políticas (Seguridad / Marca / UX)
- **Seguridad (`PRD.md § 8`)**: `android:allowBackup="false"`, cero logs con texto dictado, cero tráfico de red, validación estricta de `inputType` para contraseñas/PIN/OTP (`TYPE_TEXT_VARIATION_PASSWORD`, `TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`, `TYPE_TEXT_VARIATION_WEB_PASSWORD`, `TYPE_NUMBER_VARIATION_PASSWORD`, `isPassword`).
- **Google Play / Privacidad**: aviso transparente previo obligatorio antes de abrir Ajustes de Accesibilidad.
- **Concurrencia (`AGENTS.md`)**: estado compartido en singleton de aplicación con `MutableStateFlow.update {}` y ejecutores separados (`transcriptionExecutor`, `historyExecutor`, `controlExecutor`); `MainActivity` recarga/observa la persistencia local al volver a primer plano (`onStart`/`onResume`) por si fue recreada en dispositivos de 4 GB RAM.
