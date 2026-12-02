# MEMORY.md — dicta-ai

> **Espejo operativo (tope ~150 líneas)**: Se lee completo al iniciar sesión o `/estado`. La fuente autoritativa de versión/fase es el encabezado de `docs/PRD.md`.

## Contexto y Estado

- **Resumen**: App Android (Kotlin `2.3.21` + Jetpack Compose BOM `2026.03.01` + módulo `:core` JVM puro) de dictado por voz con **STT 100% local**, pulido LLM opcional (mini-LLM local o BYOK HTTPS), botón flotante compatible con Gboard e historial Local-First.
- **Versión y fase (espejo)**: `0.1.0 · pre-alfa`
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
| Bloque 2 — Captura efímera (5 min) + catálogo STT 100% local + transcripción offline | hecho y probado (2A revisada APROBADO; 2B revisada y corregida; 2C motor `sherpa-onnx` AAR + transcripción offline + historial en disco cerrada sin `/revisar`) | `tasks/captura-efimera.md`, `tasks/catalogo-stt-local.md`, `tasks/transcripcion-offline-stt.md` (`832cd87` / `5689f60`) |
| Bloque 3 — Botón flotante + Accesibilidad (cursor, sin contraseñas, Gboard) + historial | pendiente | `docs/PRD.md` § 5 |
| Bloque 4 — Catálogo mini-LLM local (pulido acotado secuencial) | pendiente | `docs/PRD.md` § 5 |
| Bloque 5 — Conectores BYOK solo pulido LLM (HTTPS estricto + Keystore) | pendiente | `docs/PRD.md` § 5 |

## Cambios sin Publicar (desde último tag)

- `[sin efecto visible]` Arranque documental (`docs/PRD.md`, `AGENTS.md`, `MEMORY.md`, 5 agentes en `.agents/agents/`).
- `[feature]` Esqueleto mínimo funcional Android (`:app` + `:core` JVM puro, `allowBackup=false`, HTTPS estricto, tests en verde y arnés determinista `.agents/scripts/` + hooks Git + `.agents/hooks.json`).
- `[feature]` Bloque 2A: captura de audio efímera PCM 16 kHz (`AudioCaptureController` en `:core`, `FileEphemeralAudioStore` + `AndroidAudioRecorder` + permiso `RECORD_AUDIO` + purga de huérfanos y panel de prueba en `:app`) — auditado con `/revisar` (`APROBADO`, `0 🔴`, `0 🟡`).
- `[feature]` Bloque 2B: catálogo STT local con manifiesto embebido SHA-256 (Whisper `tiny`/`base`/`small` int8 commits fijos HF + Moonshine `base-es` `.tar.bz2` GitHub Releases con aviso informativo), `SttCatalogController` en `:core`, `FileSttModelStorage` + `HttpsSttDownloader` + `SafeTarBz2Extractor` + UI catálogo en `:app` (`36/36` tests, `lintDebug` 0 errores, `assembleDebug` OK; `/revisar` APROBADO CON OBSERVACIONES, corregidas).
- `[feature]` Bloque 2C: motor nativo `sherpa-onnx-2.0.3.aar` (`arm64-v8a`, SHA-256 verificado en build), lectura PCM16 en chunks `≤ 30 s` (tope `5 min`), `OfflineTranscriptionController` en `:core` (es/en/auto, fallback Moonshine-es, cancelación, borrado prioritario de audio), `FileDictationHistoryRepository` JSON atómico y UI conectada en `MainActivity` (`54/54` tests, `lintDebug` 0 errores, `assembleDebug` OK).

## Última Sesión y Próximos Pasos

- **Última sesión** (`2026-12-02`): **Bloque 2C (Motor `sherpa-onnx` + transcripción offline + historial persistente)** cerrado en Riesgo `Medio` (`54/54` tests en `:core` + `:app`, `:app:lintDebug` 0 errores, `:app:assembleDebug` OK, `verificar-cierre.mjs` `PASA`).
- **Siguiente paso**: Ejecutar `/revisar` sobre el Bloque 2C (y cerrar el hito `v0.2.0` si aplica), hacer `push` de `main` cuando el usuario lo autorice, y continuar con **Bloque 3** (Botón flotante + `AccessibilityService` + Spike 2 Gboard) vía `/trabajar`.

## Pendientes de Control

- **Hitos diferidos**: ninguno
- **Observaciones diferidas (`/revisar`)**: ninguna — bloquean Puerta 1.0
- **Anomalías / Rollbacks abiertos**: ninguna
