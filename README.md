# dicta-ai

App Android de dictado por voz con **STT 100% local**, pulido inteligente opcional (mini-LLM local en ejecución secuencial o BYOK nube solo LLM con HTTPS estricto), botón flotante compatible con Gboard e historial Local-First.

## Arquitectura del Esqueleto

- **`:core`** (Kotlin JVM puro, sin `android.*`): entidades Local-First (`DictationEntry`), contratos de repositorio y futura lógica de motores/BYOK portable a escritorio.
- **`:app`** (Android nativo + Jetpack Compose + Material 3 neutro): interfaz móvil, `allowBackup="false"` y `network_security_config` con HTTPS estricto.

## Requisitos y Comandos

- **Requisitos**: JDK 21, Android SDK (`compileSdk 36`, `targetSdk 35`, `minSdk 26`), Node.js `>= 20` (para scripts del arnés `ai-dev`).
- **Tests rápidos (`:core` JVM)**: `./gradlew :core:test`
- **Tests completos (JVM + `:app`)**: `./gradlew testDebugUnitTest :core:test`
- **Build APK debug**: `./gradlew :app:assembleDebug`
- **Lint Android**: `./gradlew :app:lintDebug`

## Documentación

- [docs/PRD.md](./docs/PRD.md) — Alcance macro, privacidad, decisiones caras y backlog v1.
- [AGENTS.md](./AGENTS.md) — Reglas operativas, comandos y equipo de agentes.
- [MEMORY.md](./MEMORY.md) — Estado operativo actual y próximos pasos.
