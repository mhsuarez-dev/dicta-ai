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
| Bloque 3 — Botón flotante + Accesibilidad (cursor, sin contraseñas, Gboard) + historial | hecho y probado (3, 3B, 3C y 3D cerrados, pendiente `/revisar`) | `tasks/bloque-3-dictado-global/`, `tasks/bloque-3b-ux-flotante-y-paste/`, `tasks/bloque-3c-pegado-largo-y-antibucle/`, `tasks/bloque-3d-velocidad-y-autostop/` (`3cff636`..`fc7e1a2`) |
| Bloque 4 — Catálogo mini-LLM local (pulido acotado secuencial) | pendiente | `docs/PRD.md` § 5 |
| Bloque 5 — Conectores BYOK solo pulido LLM (HTTPS estricto + Keystore) | pendiente | `docs/PRD.md` § 5 |

## Cambios sin Publicar (desde último tag `v0.2.0`)

- `Bloque 3 + 3B + 3C + 3D` implementados (`tasks/bloque-3-dictado-global/`, `tasks/bloque-3b-ux-flotante-y-paste/`, `tasks/bloque-3c-pegado-largo-y-antibucle/`, `tasks/bloque-3d-velocidad-y-autostop/`): botón flotante circular `🎙` (`42 dp`, opacidad `15%–100%`, defecto `40%`), zona inferior `✕`, textos dinámicos en `Transcribing` (sin `X/Y`) y confirmación inline 2 toques en `✕` (`0,3–3 s`) sin perder foco Gboard; auto-detención por silencio (`EndOfSpeechDetector`, defecto `2 s`, selector `Off/1,5 s/2 s/3 s`); segmentación STT adaptada por familia (Whisper `≤ 30 s` en 1 pasada y corte en pausas `~28 s` si `> 30 s`; Moonshine sin cortes por tiempo) + `4` hilos CPU (`resolveThreadCount`); `ACTION_PASTE` prioritario en todo editable no sensible + rescate `60 s` y filtro anti-bucle Whisper Tiny (`≥ 3`).

## Última Sesión y Próximos Pasos

- **Última sesión** (`2026-12-03`): **Bloque 3D** implementado y verificado (`a2d989b`..`fc7e1a2`): velocidad STT optimizada por familia (Whisper `≤ 30 s` sin cortes / `~28 s` si `> 30 s`, Moonshine sin cortes) + hasta `4` hilos CPU, auto-detención por silencio (`EndOfSpeechDetector` + `onSilenceDetected()` + selector en ajustes), círculo `42 dp` al `40%`, texto dinámico en `Transcribing` y confirmación inline 2 toques en `✕`.
- **Siguiente paso**: Validar APK en dispositivo físico (velocidad STT, auto-stop por silencio y confirmación `✕`), ejecutar `/revisar` sobre Bloque 3 completo (3 + 3B + 3C + 3D, Riesgo `Alto`), y luego continuar con **Bloque 4** (mini-LLM local optimizado en latencia).

## Pendientes de Control

- **Hitos diferidos**: ninguno
- **Observaciones diferidas (`/revisar`)**: ninguna — bloquean Puerta 1.0
- **Anomalías / Rollbacks abiertos**: ninguna
