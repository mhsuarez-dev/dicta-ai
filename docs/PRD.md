# PRD — dicta-ai

- **Versión**: 0.3.0 · **Fase**: pre-alfa · **Última actualización**: 2026-12-03
- **Origen**: entrevista inicial + revisión fresca (`RF-1`..`RF-8` resueltos)

> **Documento vivo (tope ~110 líneas)**: Base macro del proyecto y fuente autoritativa de versión/fase. Solo decisiones caras de revertir; el detalle `Intent → Spec → Plan` de cada funcionalidad vive en `tasks/<feature>.md`.

## 1. Problema y Usuarios

- Dictar texto natural en español/inglés en móvil Android de gama media-baja con voz-a-texto **100% local y privada** (el audio nunca sale del dispositivo), sin suscripciones (tipo Wispr Flow/Typeless) ni reemplazar a Gboard u otros teclados tradicionales.
- **Usuarios**: (1) uso cotidiano que busca simplicidad, privacidad total y botón flotante en cualquier app; (2) usuarios avanzados que conectan su propia clave API (BYOK) solo para pulido LLM de texto en la nube.

## 2. Qué es Éxito (Hipótesis Medible) y Criterio de Fracaso

- **Éxito observable**: (1) Activar el botón flotante (toque iniciar/detener) en WhatsApp, Chrome o Notas con Gboard activo e insertar texto en el cursor sin cambiar de teclado; (2) Transcribir español/inglés 100% offline en gama media-baja (4–6 GB RAM) cumpliendo pico de RAM `≤ 1.2 GB` y velocidad `≤ 1.5x` la duración del audio; (3) Elegir modelos del catálogo local (STT dedicado + mini-LLM opcional) o pulido LLM BYOK; (4) Ver, copiar y borrar el historial local sin cuenta.
- **Criterio de fracaso**: Rompe/bloquea a Gboard, supera los umbrales de RAM/latencia o sufre cierres en gama media-baja, inyecta en campos sensibles o apps equivocadas, o envía datos a terceros sin consentimiento explícito.

## 3. Presupuesto e Infraestructura

- **Presupuesto**: `$0` en v1 — sin servidor propio ni cuentas; modelos abiertos descargados directo desde repositorios sin login; distribución inicial vía APK directo / GitHub Releases, preparada para Google Play futuro (`$25` pago único).
- **Servicios BYOK de pulido LLM (referencia orientativa 2026-12-01, asumidos por el usuario)**:
  - **Gemini API** (`aistudio.google.com/docs/pricing`): capa gratis limitada en Flash (sujeta a cuotas y términos gratuitos) y pago por uso desde `~$0.75/1M` tokens.
  - **OpenRouter** (`openrouter.ai/pricing`): capa gratis (`~20 req/min`, `50 req/día`, o `1,000/día` tras compra única de `$10`) + modelos de pago.
  - **Endpoints OpenAI-compatibles** (ej. Groq/OpenAI): capa gratis con topes diarios o pago por token según proveedor.

## 4. Alcance v1, Exclusiones y Reuso

- **Dentro de v1**:
  - [ ] Botón flotante arrastrable (toque iniciar/detener) + inyección en cursor compatible con Gboard (fallback a portapapeles con borrado inmediato; aviso transparente de Accesibilidad).
  - [ ] Catálogo descargable de **STT 100% local** (Whisper `tiny`/`base`/`small` cuantizados; evaluar Moonshine en *spike*). Nunca se usan LLMs ni nube para STT.
  - [ ] Catálogo descargable de **mini-LLM local** (`Qwen2.5-0.5B`/`Qwen3-0.6B`, `Gemma 3 270M`, `LFM2-350M`) y conectores **BYOK nube solo para pulido LLM** (Gemini, OpenRouter, OpenAI-compatible). Pulido v1 acotado a puntuación, mayúsculas y quitar muletillas preservando idioma y sentido (sin traducir ni inventar).
  - [ ] Historial local (Local-First) guardando únicamente el **texto final** para ver, copiar y borrar.
- **Fuera de alcance**: STT en la nube; cuentas/login y sincronización nube; cifrado de BD de historial; app escritorio e iOS; conservación de audios; publicación activa en Play Store; reescritura de tono/traducción o comandos de voz complejos.
- **Reuso verificado**: `whisper.cpp` / `sherpa-onnx` (STT), `llama.cpp` (mini-LLM), pesos abiertos cuantizados, clientes HTTP estándar y APIs nativas de Android (Overlay, `AccessibilityService`, Keystore).

## 5. Backlog — Intenciones Verticales (bloques ≤ 5 ítems)

1. Esqueleto mínimo funcional Android con arquitectura modular pura (núcleo sin `android.*`), historial Local-First y arnés determinista de tests.
2. Captura de audio efímera (tope 5 min con aviso previo al corte), catálogo descargable de STT local ligero y transcripción 100% offline.
3. Botón flotante global (toque iniciar/detener) + `AccessibilityService` (inserción en cursor, bloqueo de contraseñas, fallback seguro ante cambio de app y aviso Play Store) + guardado en historial.
4. Catálogo descargable de mini-LLM locales ligeros para pulido acotado opcional en ejecución secuencial (liberando STT antes de cargar mini-LLM).
5. Conectores BYOK solo para pulido LLM (Gemini, OpenRouter, OpenAI-compatible) con HTTPS estricto, claves en Keystore, indicador visual nube y fallback al texto local ante fallo.

## 6. Decisiones Caras de Revertir

- **Plataforma y portabilidad** — Android en v1, diseño limpio (*clean-room*) con **arquitectura modular limpia** (núcleo de dominio, historial y conectores sin dependencias `android.*`) para futura expansión a escritorio/iOS; en `/esqueleto` se puntúa Kotlin puro vs. KMP sin sobrecomplicar v1.
- **Auth y Pagos** — `NO APLICA` en v1; datos **Local-First** (`UUID`, `createdAt`, `updatedAt`, repositorio desacoplado) listos para sync futura.
- **Entidades conceptuales** — `Dictado` (`id` UUID, texto final, motor/modelo usado, idioma, timestamps), `ModeloLocal` (STT/LLM), `ProveedorBYOK` (solo pulido LLM) y `Configuración`.
- **Riesgo Google Play (`AccessibilityService`)** — Declarado: si Google Play rechazara `BIND_ACCESSIBILITY_SERVICE` al publicar en el futuro, plan B = añadir modo teclado IME opcional.
- **Stack técnico** — Kotlin `2.3.21` + Android Nativo (`AGP 8.13.2`, `compileSdk 36`, `minSdk 26`, Jetpack Compose BOM `2026.03.01`, Material 3 neutro) + módulo `:core` JVM puro (cero `android.*`, JUnit 5 `5.14.5`). · *Motivo*: máxima eficiencia RAM en 4 GB, acceso directo a `AccessibilityService`/Keystore/`network_security_config` y núcleo portable a escritorio.

### Identidad Visual (Estado)

- **Estado**: `SIN MATERIAL` · **Ruta/Doc**: pendiente (tema Material 3 neutro en `DictaTheme.kt`; definir marca luego con `/marca`).

## 7. Restricciones, Conectividad, Accesibilidad y Premisas

- **Hardware, RAM y conectividad**: Android ARM64 gama media-baja (4–6 GB RAM); STT siempre 100% offline. Mantener STT en RAM solo si el pulido mini-LLM local está apagado; si está activo, descargar STT antes de cargar mini-LLM.
- **Ciclo de vida y errores**: tope de **5 min** por grabación con aviso claro antes del corte indicando que al terminar puede iniciar un nuevo dictado; corte limpio ante llamada (`AudioFocus`); verificar espacio libre antes de descargar modelos; si cambia la app/foco durante el proceso, no inyectar en otra pantalla (guardar en historial y avisar); aviso guiado si Android 13+/batería desactiva Accesibilidad.
- **Idiomas**: español principal + inglés (selector + autodetección).
- **Premisas a validar (spikes en `/trabajar`)**: (1) RAM (`≤ 1.2 GB`), velocidad (`≤ 1.5x`), descarga 100% anónima y licencia abierta de todo el catálogo candidato (`Whisper tiny/base/small`, Moonshine, `Qwen`/`Gemma`/`LFM2`) en gama media-baja; (2) inserción fiable en cursor vía `AccessibilityService` en WhatsApp, Chrome y Notas sin interferir con Gboard.

## 8. Seguridad (Security by Design & Default)

- **Auth y autorización**: `NO APLICA` en v1 (local sin cuentas ni servidor propio).
- **Privacidad y minimización**: audio efímero borrado inmediatamente tras transcribir y al iniciar/fallar la app; el audio **jamás sale del dispositivo**; prohibido leer/inyectar en campos de contraseña/PIN/OTP (`TYPE_TEXT_VARIATION_PASSWORD` y análogos); **`android:allowBackup="false"`** (evita respaldo automático de la BD local sin cifrar en Google Drive); cero acceso del desarrollador (sin telemetría ni logs con dictados).
- **Secretos y transporte**: prohibido exponer claves/secretos en código o repo; claves BYOK cifradas en **Android Keystore**; **HTTPS estricto (`https://`) siempre** en endpoints BYOK (prohibido `http://` incluso en `localhost`/red local).
- **Integridad y límites de tasa**: **manifiesto de checksums embebido en la app** (actualización solo manual; cero tráfico en modo Local); BYOK con **0 reintentos en `4xx`** y **máx. 1–2** en timeout/`5xx` con fallback inmediato al texto transcrito local.
- **Retención y transparencia IA**: borrado manual por ítem o total del historial; indicador visual permanente **100% Local** vs. **Pulido Nube BYOK** con aviso explícito sobre políticas de entrenamiento de capas gratuitas.

## 9. Preguntas Abiertas

- `PARCIAL` (Spike 1 STT): verificado `sherpa-onnx` (Apache-2.0, AAR ARM64), Whisper `tiny`/`base`/`small` (MIT, 150–850 MB RAM), descargas anónimas HTTPS y formato PCM 16 kHz mono 16-bit; Moonshine español usa *Moonshine AI Community License* (< \$1M/año, opcional con aviso). `PENDIENTE`: benchmark físico de velocidad (`≤ 1.5x` en 4 GB RAM, Bloque 2C) y Spike 2 (`AccessibilityService`, Bloque 3).

## 10. Hitos Previstos

- **Hito v0.2.0 (Base + STT Offline)** — *Bloques*: 1–2 · *Criterio*: transcribe offline en español/inglés (`≤ 1.2 GB` RAM, `≤ 1.5x`) y guarda historial Local-First · *Estado*: completado (código y auditoría `APROBADO`; benchmark físico en 4 GB pendiente de prueba en dispositivo).
- **Hito v0.5.0 (Dictado Global + Pulido Local y BYOK — v1)** — *Bloques*: 3–5 · *Criterio*: botón flotante junto a Gboard + catálogo STT/mini-LLM + pulido BYOK HTTPS cifrado · *Estado*: previsto.

## 11. Changelog Mínimo y Aprendizajes

| Fecha | Versión | Cambio | Motivo |
| :--- | :--- | :--- | :--- |
| 2026-12-01 | 0.1.0 | Arranque (`RF-1`..`RF-8`) + esqueleto Kotlin/Compose/`:core` | `/arrancar` + `/esqueleto` |
| 2026-12-01 | 0.1.0 | Spike STT (`sherpa-onnx` + Whisper/Moonshine) + Bloque 2A captura efímera con reintento controlado | `/trabajar` (`tasks/captura-efimera.md`) |
| 2026-12-01 | 0.1.0 | Bloque 2B catálogo STT local con manifiesto embebido SHA-256, descarga HTTPS estricta y extracción `.tar.bz2` segura | `/trabajar` (`tasks/catalogo-stt-local.md`) |
| 2026-12-02 | 0.2.0 | Cierre Hito `v0.2.0`: Bloque 2C motor `sherpa-onnx-2.0.3.aar` (`arm64-v8a`, SHA-256), transcripción offline en chunks `≤ 30 s` (Whisper + Moonshine v2) e historial JSON atómico (`APROBADO`, `60/60` tests) | `/trabajar` + `/revisar` (`tasks/transcripcion-offline-stt.md`) |
| 2026-12-02 | 0.2.0 | Bloque 3 implementado: botón flotante FGS `microphone`, `DictaAccessibilityService` (bloqueo contraseñas, inserción en cursor sin `flagRequestFilterKeyEvents`), fallback portapapeles `15 s` y aviso transparente (pendiente `/revisar` y Spike 2 físico) | `/trabajar` (`tasks/bloque-3-dictado-global/`) |
| 2026-12-03 | 0.2.0 | Bloque 3B: círculo flotante `🎙` con opacidad configurable (`15%–100%`), zona de cierre `✕` al arrastrar y auto-pegado `ACTION_PASTE` en editores web/Keep/Compose (pendiente `/revisar`) | `/trabajar` (`tasks/bloque-3b-ux-flotante-y-paste/`) |
| 2026-12-03 | 0.2.0 | Bloque 3C: `ACTION_PASTE` prioritario en todo editable no sensible (resuelve Keep con portapapeles vacío), respaldo/pérdida de foco al portapapeles `60 s`, progreso `⏳ X/Y…` con `✕` seguro, segmentación streaming por pausas (`≤ 20 s`) y filtro anti-bucle Whisper Tiny (`≥ 3`) | `/trabajar` (`tasks/bloque-3c-pegado-largo-y-antibucle/`) |
| 2026-12-03 | 0.2.0 | Bloque 3D: segmentación STT por familia (Whisper `≤ 30 s` en 1 pasada / pausas `~28 s`, Moonshine sin cortes) + hasta `4` hilos CPU, auto-detención por silencio (`2 s` ajustable), círculo `42 dp` al `40%`, etiqueta dinámica sin `X/Y` y confirmación inline 2 toques en `✕` | `/trabajar` (`tasks/bloque-3d-velocidad-y-autostop/`) |

- **Aprendizajes**: *(ver reglas activas en `AGENTS.md` y `~/.ai-dev/APRENDIZAJES.md`).*
