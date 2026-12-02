# Intent: Bloque 3 — Botón flotante global, Accesibilidad (Gboard) e Historial

- **Estado**: `cerrada`
- **Riesgo**: `Alto` — *Motivo*: usa `SYSTEM_ALERT_WINDOW` y `BIND_ACCESSIBILITY_SERVICE`, interactúa con campos de entrada de apps externas (riesgo de leer/inyectar en contraseñas/PIN/OTP o en app equivocada), usa portapapeles temporal como fallback y conlleva riesgo de rechazo en Google Play.
- **Ruta y Estrategia**: `Con flujo` · `Tests formales` (JUnit 5 en `:core` para lógica de decisión/seguridad/orquestación + tests unitarios en `:app` para adaptadores Android, validación de nodos y portapapeles).

## Problema
- Hoy el usuario solo puede dictar dentro de `MainActivity`. Necesita dictar en cualquier app (WhatsApp, Chrome, Notas) junto a Gboard mediante un botón flotante sin cambiar de teclado ni enviar audio a la nube.

## Resultado esperado (hipótesis)
- El usuario activa el botón flotante desde `dicta-ai` (con aviso transparente de Accesibilidad y permisos guiados), toca el botón sobre cualquier campo de texto editable compatible con Gboard para iniciar/detener el dictado, ve el texto insertado en el cursor (o copiado al portapapeles con borrado a los 15 s si falla la inserción) y encuentra el texto final guardado en su historial local.

## Usuarios, sistemas y restricciones
- **Afectados**: `:core` (orquestador de dictado global, validación de campo objetivo, política de fallback portapapeles), `:app` (`MainActivity`, servicio de accesibilidad, servicio/overlay del botón flotante, portapapeles, `AndroidManifest.xml`), `MEMORY.md` / `docs/PRD.md`.
- **Restricciones**:
  - STT 100% local (sin red para audio) y cero telemetría (`PRD.md § 8`).
  - Prohibido leer o inyectar en campos de contraseña/PIN/OTP (`TYPE_TEXT_VARIATION_PASSWORD` y análogos).
  - Prohibido inyectar si cambia la app o el campo objetivo durante el proceso.
  - `android:allowBackup="false"` y HTTPS estricto intactos.
  - Presupuesto `$0`, gama media-baja (4 GB RAM): no dejar modelos extra en RAM ni bloquear el hilo principal.

## Preguntas abiertas resueltas
- **Alcance del bloque**: todo Bloque 3 en un solo bloque (`botón flotante + AccessibilityService + guardado en historial + UI de permisos/aviso transparente`).
- **Campo contraseña/PIN/OTP**: bloquear inicio del dictado, avisar al usuario y no grabar.
- **Validación de foco tras transcribir**: validar **misma app (paquete) y mismo campo** antes de inyectar; si cambió, no inyectar, guardar en historial y avisar.
- **Fallback portapapeles**: si la app destino no permite insertar en el cursor, copiar el texto, avisar al usuario y borrar automáticamente el portapapeles a los **15 segundos**.
- **Reglas extra**: sin reglas adicionales fuera del PRD.
