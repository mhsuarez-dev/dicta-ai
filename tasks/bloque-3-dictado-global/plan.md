# Plan: Bloque 3 — Botón flotante global, Accesibilidad (Gboard) e Historial

- **Origen**: `./spec.md` · **Estado**: `cerrada (sin /revisar)`

## Diseño técnico y alcance
- **Contrato técnico**:
  - **`:core` (`dev.dictaai.core.dictation`)**: `FloatingDictationState`, `TargetFieldFingerprint`, `TargetFieldSnapshot`, `TextInsertionCalculator` (reconstruye `antes + dictado + después` ignorando `isShowingHintText`, o pide fallback si `selectionStart < 0` con texto previo), `TargetFocusPort`, `ClipboardFallbackPort` y `GlobalDictationCoordinator` (máquina de estados unívoca + validación de foco/contraseña + tope `5:00` + fallback `15_000 ms`). *No altera comportamiento existente de captura ni transcripción en `MainActivity`.*
  - **`:app`**: `DictaSessionController` (singleton de aplicación con `MutableStateFlow.update {}` y ejecutores separados; `MainActivity.onStop` respeta sesión flotante activa), `NodeFieldInspector` + `DictaAccessibilityService` (`ACTION_SET_TEXT` + `ACTION_SET_SELECTION` sin `flagRequestFilterKeyEvents`), `AndroidClipboardFallback` (`EXTRA_IS_SENSITIVE` API 33+ + borrado a los `15_000 ms`), `FloatingDictationService` (`ForegroundService` `microphone`, `FLAG_NOT_FOCUSABLE`, `WindowInsets`) y tarjeta de **Dictado flotante** + aviso transparente en `MainActivity`.
- **Archivos permitidos**:
  - `core/src/main/kotlin/dev/dictaai/core/dictation/GlobalDictationModels.kt`
  - `core/src/main/kotlin/dev/dictaai/core/dictation/TextInsertionCalculator.kt`
  - `core/src/main/kotlin/dev/dictaai/core/dictation/GlobalDictationCoordinator.kt`
  - `app/src/main/AndroidManifest.xml`
  - `app/src/main/res/values/strings.xml`
  - `app/src/main/res/xml/accessibility_service_config.xml`
  - `app/src/main/kotlin/dev/dictaai/session/DictaSessionController.kt`
  - `app/src/main/kotlin/dev/dictaai/accessibility/NodeFieldInspector.kt`
  - `app/src/main/kotlin/dev/dictaai/accessibility/DictaAccessibilityService.kt`
  - `app/src/main/kotlin/dev/dictaai/overlay/AndroidClipboardFallback.kt`
  - `app/src/main/kotlin/dev/dictaai/overlay/FloatingDictationService.kt`
  - `app/src/main/kotlin/dev/dictaai/MainActivity.kt`
- **Patrón**: `core/src/main/kotlin/dev/dictaai/core/stt/OfflineTranscriptionController.kt` (puertos puros en `:core`) + `app/src/main/kotlin/dev/dictaai/MainActivity.kt` (ejecutores dedicados + `MutableStateFlow.update {}`).
- **Tests existentes del área**: `0 cobertura previa` en Accesibilidad, Overlay y portapapeles fallback; regresión vecina en `core/src/test/...` (`AudioCaptureControllerTest`, `OfflineTranscriptionControllerTest`, `DictationHistoryRepositoryTest`) y `app/src/test/...` (`FileDictationHistoryRepositoryTest`, `AppCoreSmokeTest`).
- **Riesgos y Seguridad**: bloqueo estricto de `TYPE_TEXT_VARIATION_PASSWORD` y variantes + `isPassword`; sin lectura de otros nodos ni logs de texto; `FLAG_NOT_FOCUSABLE` para no ocultar Gboard; `android:allowBackup="false"` intacto; `clipboard` sensible con borrado `15 s`.
- **Setup**: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` · **Skill**: `trabajar`

## Orden de trabajo (≤ 5 pasos)
1. [x] `T1` — Crear modelos, puertos, `TextInsertionCalculator` y `GlobalDictationCoordinator` en `:core` (puro JVM, sin `android.*`). · Ancla: `3cff636` · Impl: `e658533`
2. [x] `T2` — Extraer `DictaSessionController` en `:app` compartiendo captura, transcripción e historial entre `MainActivity` y el servicio flotante (respetando `onStop` si hay sesión flotante). · Ancla: `3cff636` · Impl: `e658533`
3. [x] `T3` — Implementar `NodeFieldInspector` + `DictaAccessibilityService` + `accessibility_service_config.xml` (detección de contraseñas/foco, `ACTION_SET_TEXT` con `isShowingHintText`, sin `flagRequestFilterKeyEvents`). · Ancla: `3cff636` · Impl: `e658533`
4. [x] `T4` — Implementar `AndroidClipboardFallback` (`15 s`, `EXTRA_IS_SENSITIVE`) + `FloatingDictationService` (`FGS microphone`, `FLAG_NOT_FOCUSABLE`, `WindowInsets`, botón principal + `X` cancelar). · Ancla: `3cff636` · Impl: `e658533`
5. [x] `T5` — Actualizar `AndroidManifest.xml`, `strings.xml` y `MainActivity.kt` con aviso transparente de Accesibilidad, estado de permisos/ajustes y control del botón flotante. · Ancla: `3cff636` · Impl: `e658533`

## Trazabilidad (`G4`) y Evidencia Real (Tests elegidos en Pausa 3)

| Criterio | Test y método aprobado (en llano) | Estado |
| :--- | :--- | :--- |
| `C1` (`T1`) | `[ADV]` Aviso transparente, permisos y `MainActivity.onStop` con sesión flotante (Unitario + estado de sesión) | `VERDE` |
| `C2` (`T2`) | `[ADV]` Bloqueo de contraseñas/PIN/OTP y foco ausente (Matriz parametrizada de nodos) | `VERDE` |
| `C2` (`T3`) | `[ADV]` Inserción en cursor, `isShowingHintText` y rangos negativos/invertidos (Matriz + propiedades Unicode/rangos) | `VERDE` |
| `C2` (`T4`) | `[ADV]` Límites `499 ms`, `5:00` simultáneo y texto vacío/espacios (Fakes deterministas con reloj virtual) | `VERDE` |
| `C2`/`C3` (`T5`) | `[ADV]` Cambio de campo/app (incl. sin `viewId`) o revocación de Accesibilidad (Integración con fakes + sin `viewId`) | `VERDE` |
| `C2`/`C3` (`T6`) | `[ADV]` Cancelación rápida y toque en `Error/Aviso` sin grabación/inyección fantasma (Tabla `Estado × Evento` + STT tardío) | `VERDE` |
| `C3`/`C1` (`T7`) | `[ADV]` Fallback portapapeles `15 s` + `EXTRA_IS_SENSITIVE` + XML/Gboard/`allowBackup="false"` (Portapapeles `15 s` + chequeo XML/Gboard) | `VERDE` |

- **ROJO post-ancla**: `ee2e6b7` (ancla inicial) / `3cff636` (ajuste `CaptureState.Discarded`) — `./gradlew :core:test :app:testDebugUnitTest` falló antes de implementar `:core` y `:app`.
- **VERDE + Regresión área**: `./gradlew :core:test :app:testDebugUnitTest --rerun-tasks` (`BUILD SUCCESSFUL`, 58 `:core` + 45 `:app` en verde) + `:app:lintDebug` (0 errores) + `:app:assembleDebug` OK. · **UI / Manual**: `Pendiente de prueba física en dispositivo Android (Spike 2 Gboard)`
- **`verificar-cierre.mjs` (`G1–G4`)**: `en verificación`

## Revisión (`/revisar`) y Notas
- **Veredicto**: `pendiente`
- **Observaciones / diferidas**: `ninguna`
