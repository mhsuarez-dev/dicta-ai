# AGENTS.md — dicta-ai

> App Android (Kotlin `2.3.21` + Jetpack Compose + módulo `:core` JVM puro) de dictado por voz con STT 100% local, pulido mini-LLM/BYOK HTTPS, botón flotante compatible con Gboard e historial Local-First.

## Comandos y Verificación (Salida Sana Esperada)

- **Build APK debug**: `./gradlew :app:assembleDebug` *(BUILD SUCCESSFUL, 0 errores)*
- **Lint Android**: `./gradlew :app:lintDebug` *(0 errores)*
- **Tests acotados (`:core`)**: `./gradlew :core:test --tests "<clase>"` *(BUILD SUCCESSFUL)*
- **Tests completos**: `./gradlew :core:test :app:testDebugUnitTest` *(todos en verde)*
- **Verificar cierre (`G1–G4`)**: `node .agents/scripts/verificar-cierre.mjs` *(veredicto `PASA`)*
- **Commit / Push (autoría GitHub)**: `node .agents/scripts/git-identidad.mjs --commit -m "..."` / `--push`
- **Candado tests**: `node .agents/scripts/ai-dev-lock.mjs on --anchor <hash>` / `off`

## Mapa de Contexto (Leer solo lo necesario)

| Si necesitas… | Lee únicamente… |
| :--- | :--- |
| Estado, versión espejo, próximos pasos | `MEMORY.md` completo |
| Alcance macro, presupuesto, seguridad, decisiones caras | Sección puntual de `docs/PRD.md` |
| Identidad visual / tokens UI | `docs/MARCA.md` (cuando exista) |
| Feature en curso (Intent, Spec, Plan, Contrato) | `tasks/<feature>.md` activa |
| Reglas de revisión independiente | `REVIEW.md` |

## Equipo Persistente y Modelos Asignados (Antigravity)

| Rol | Archivo | Modelo / Tier | Humo |
| :--- | :--- | :--- | :--- |
| `coordinador` | `.agents/agents/coordinador.md` | `inherit` *(UI)* | `activo` |
| `trabajador` | `.agents/agents/trabajador.md` | `flash` | `VERIFICADO*` |
| `tester` | `.agents/agents/tester.md` | `flash` | `VERIFICADO*` |
| `explorador` | `.agents/agents/explorador.md` | `flash_lite` | `VERIFICADO*` |
| `revisor` | `.agents/agents/revisor.md` | `pro` | `VERIFICADO*` |

> **Delegación obligatoria**: pasar siempre `Model` según esta tabla vía `invoke_subagent`. `*`Tiers verificados en sesión vía `define_subagent`; los `.md` en `.agents/agents/` y `.agents/hooks.json` aplican nativamente al abrir nueva sesión. Si la sesión no inició con rol especializado, adoptar `.agents/agents/coordinador.md`.

## Reglas No Negociables

1. **Seguridad y privacidad**: jamás exponer claves/secretos en código o repo (`.env*` prohibido; claves BYOK solo en Android Keystore); `allowBackup="false"` y HTTPS estricto siempre; STT 100% local; cero telemetría (`docs/PRD.md` § 8).
2. **2 Pausas + Integridad de tests**: en toda feature/flujo/UX → (1) pausar para revisar Spec y Plan → (2) explicar tests en lenguaje llano y pausar hasta aprobación → commit ancla (`tester`) → ROJO → código (`trabajador`, tests bloqueados por hook) → VERDE + `verificar-cierre.mjs`.
3. **Preguntas y Micro-Tutor**: herramienta nativa (`ask_question`) siempre que haya opciones; protocolo 2 turnos solo para PRD. Micro-Tutor: 3–4 líneas antes de decidir, cápsula ≤ 150 palabras al cierre (+ 3 recursos si hay concepto nuevo). Sin auto-encadenar ni `push` sin permiso.
4. **Autoría real en Git**: todo commit y `push` va por `git-identidad.mjs` (cuenta `gh` autenticada, sin `GIT_AUTHOR_*` ajenos ni `Co-Authored-By` de IA).

## Errores que la IA Repite (Regla de la 2ª Vez)

- **Scoping estático**: enumerar todas las rutas editables del `trabajador` antes de delegar (`~/.ai-dev/APRENDIZAJES.md`).
- **Memoria gama media-baja**: nunca mantener STT y mini-LLM cargados simultáneamente en RAM.
- **Concurrencia UI/I/O**: mutar `MutableStateFlow` siempre con `.update {}`, no compartir un `SingleThreadExecutor` entre I/O largo y acciones rápidas de UI, nunca ejecutar I/O de disco ni locks compartidos con background en el hilo principal de UI, y jamás ejecutar bloqueos síncronos hacia `MainLooper` (`latch.await`) bajo locks que también adquiera el hilo UI.
- **Accesibilidad `ACTION_PASTE` con portapapeles vacío**: Android `TextView`/`EditText` omite `ACTION_PASTE` de `node.actionList` cuando `ClipboardManager.hasPrimaryClip()` es falso; nunca condicionar `ACTION_PASTE` a `actionList` antes de copiar al portapapeles (y refrescar el nodo con `refresh()` antes de pegar).
- **Segmentación y anti-bucle STT**: nunca emitir un segmento independiente por cada pausa corta (`0,5 s`) en Whisper porque multiplica las pasadas fijas de 30 s; en cambio, **Moonshine** escala con la longitud y alucina/tarda en bloques largos (`22–30 s`), por lo que debe usar bloques cortos (`6–12 s`, cola final `≤ 12 s`) con corte en mínima energía RMS para no partir sílabas.
- **Streaming en vivo sin carrera y foco por app**: inicializar el `LiveChunkerBridge` y encolar `warmup` **antes** de lanzar el hilo `AudioRecord.read` (`onCaptureStarting`, idempotente por `audioId`), o el primer buffer disparará la guarda byte-exacta apagando el streaming silenciosamente; y validar foco por **misma app (`packageName`) + campo editable no sensible** (ignorando `boundsKey`/`windowId`/`viewId` que mutan con Gboard o scroll).
