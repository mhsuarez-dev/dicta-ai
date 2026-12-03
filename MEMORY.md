# MEMORY.md — dicta-ai

> **Espejo operativo (tope ~150 líneas)**: Se lee completo al iniciar sesión o `/estado`. La fuente autoritativa de versión/fase es el encabezado de `docs/PRD.md`.

## Contexto y Estado

- **Resumen**: App Android (Kotlin `2.3.21` + Jetpack Compose BOM `2026.03.01` + módulo `:core` JVM puro) de dictado por voz con **STT 100% local**, pulido LLM opcional (mini-LLM local o BYOK HTTPS), botón flotante compatible con Gboard e historial Local-First.
- **Versión y fase (espejo)**: `0.2.0 · pre-alfa`
- **Remoto**: `https://github.com/mhsuarez-dev/dicta-ai.git` (rama `main`)

## Decisiones Registradas

- `2026-12-01` Diseño limpio (*clean-room*) Android v1 con arquitectura modular sin `android.*` en `:core` (`RF-8`); plan B modo IME solo si Google Play objetara `AccessibilityService` (`RF-1`).
- `2026-12-01` **STT 100% local únicamente** (el audio jamás sale del teléfono; catálogo Whisper `tiny`/`base`/`small` + evaluar Moonshine) y **BYOK nube solo para pulido LLM de texto** (`RF-2`), con HTTPS estricto (`network_security_config.xml`, `RF-4`).
- `2026-12-01` Presupuesto `$0` en v1 (APK directo, preparada para Google Play futuro), manifiesto de checksums embebido y `android:allowBackup="false"` (`RF-4`).
- `2026-12-01` Botón flotante por toque iniciar/detener, inserción en cursor (fallback portapapeles con borrado), bloqueo de campos contraseña/PIN, sin inyectar si cambia de app (`RF-1`, `RF-6`).
- `2026-12-01` Tope 5 min por grabación con aviso previo; pulido acotado (puntuación/muletillas sin traducir); historial guarda solo el texto final (`UUID`, Local-First, sin cifrado BD en v1) y claves BYOK en Keystore (`RF-5`, `RF-7`).
- `2026-12-01` Stack elegido (58/60): Kotlin `2.3.21` + AGP `8.13.2` + `compileSdk 36` + Jetpack Compose BOM `2026.03.01` (tema Material 3 neutro en `DictaTheme.kt`) + módulo `:core` JVM puro con JUnit 5 `5.14.5`.
- `2026-12-01` Spike STT: `sherpa-onnx` (Apache-2.0, AAR ARM64) con Whisper `tiny`/`base`/`small` (MIT) por defecto y Moonshine opcional avisando su licencia comunitaria en español; formato PCM 16 kHz mono 16-bit. Captura efímera en `cacheDir/ephemeral_audio/` con aviso a los `4:30`, tope `5:00`, mínimo `500 ms`, `>= 20 MiB` libres y reintento ante fallo del transcriptor (borrado en éxito, `discardPending`, `onStop` y `purgeOrphans`).

## Estado del Backlog

| Bloque / Feature | Estado (`pendiente` / `en curso` / `hecho y probado` / `reabierta`) | Documento / Evidencia |
| :--- | :--- | :--- |
| Bloque 1 — Esqueleto Android + núcleo `:core` + historial Local-First + arnés | hecho y probado | `:core:test` + `:app:testDebugUnitTest` + `:app:assembleDebug` + `:app:lintDebug` |
| Bloque 2 — Captura efímera (5 min) + catálogo STT 100% local + transcripción offline | hecho y probado (2A, 2B y 2C cerradas y revisadas — `APROBADO`, `0 🔴`, `0 🟡`, tag `v0.2.0`) | `tasks/captura-efimera.md`, `tasks/catalogo-stt-local.md`, `tasks/transcripcion-offline-stt.md` (`832cd87`..`011a1c3`) |
| Bloque 3 — Botón flotante + Accesibilidad (cursor, sin contraseñas, Gboard) + historial | hecho y probado (3, 3B y 3C cerrados, pendiente `/revisar`) | `tasks/bloque-3-dictado-global/`, `tasks/bloque-3b-ux-flotante-y-paste/`, `tasks/bloque-3c-pegado-largo-y-antibucle/` (`3cff636`..`defea2e`) |
| Bloque 4 — Catálogo mini-LLM local (pulido acotado secuencial) | pendiente | `docs/PRD.md` § 5 |
| Bloque 5 — Conectores BYOK solo pulido LLM (HTTPS estricto + Keystore) | pendiente | `docs/PRD.md` § 5 |

## Cambios sin Publicar (desde último tag `v0.2.0`)

- `Bloque 3 + 3B + 3C` implementados (`tasks/bloque-3-dictado-global/`, `tasks/bloque-3b-ux-flotante-y-paste/`, `tasks/bloque-3c-pegado-largo-y-antibucle/`): botón flotante circular `🎙` con opacidad configurable (`15%–100%`, defecto `30%`), zona inferior `✕`, progreso `⏳ X/Y…` y cancelación segura solo por `✕` al transcribir; `ACTION_PASTE` prioritario en todo editable no sensible (Google Keep con portapapeles vacío incluido) + fallback/rescate en pérdida de foco a `60 s`; segmentación streaming por pausas (`10–20 s`) y filtro determinista anti-bucle Whisper Tiny (`≥ 3` repeticiones).

## Última Sesión y Próximos Pasos

- **Última sesión** (`2026-12-03`): **Bloque 3C** implementado y verificado (`b38638d`..`defea2e`): pegado real `ACTION_PASTE` en todo editable no sensible (arregla Google Keep con portapapeles vacío), rescate `60 s` en pérdida de foco, progreso `⏳ X/Y…` con `✕` seguro, segmentador por pausas (`AudioPauseSegmenter`) y filtro anti-bucle (`WhisperRepetitionCleaner`).
- **Siguiente paso**: Validar APK en dispositivo físico (Google Keep en dictados cortos y largos + Whisper Tiny sin bucles), ejecutar `/revisar` sobre Bloque 3 + 3B + 3C (Riesgo `Alto`), y luego continuar con **Bloque 4** (mini-LLM local).

## Pendientes de Control

- **Hitos diferidos**: ninguno
- **Observaciones diferidas (`/revisar`)**: ninguna — bloquean Puerta 1.0
- **Anomalías / Rollbacks abiertos**: ninguna
