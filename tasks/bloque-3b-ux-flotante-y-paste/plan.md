# Plan: Bloque 3B — UX Botón Flotante (Círculo `🎙`, Opacidad, Zona `✕`) + Fix Pegado Google Keep

- **Origen**: `./spec.md` · **Estado**: `cerrada (sin /revisar)`

## Diseño técnico y alcance
- **Contrato técnico**:
  - `NodeFieldInspector` (`:app`): añade `val supportsPasteAction: Boolean = false` a `RawNodeInfo`; `inspect(raw)` marca `preferPasteInsertion = !sensitive && (webEnv || raw.supportsPasteAction)`. *Altera comportamiento de inserción en apps nativas que exponen `ACTION_PASTE` (Google Keep, Compose, WhatsApp) priorizando `ACTION_PASTE` sobre `ACTION_SET_TEXT` para sincronizar su estado interno.*
  - `DictaAccessibilityService` (`:app`): detecta `ACTION_PASTE` en `node.actionList` dentro de `extractRawNodeInfo(node)`.
  - `OverlayOverlayBehavior` / `OverlayWindowConfig` (`:app`, `FloatingDictationService.kt`):
    - `OverlayAppearancePolicy`: constantes `MIN_IDLE_OPACITY = 0.15f`, `DEFAULT_IDLE_OPACITY = 0.30f`, `MAX_IDLE_OPACITY = 1.0f`, `clampIdleOpacity(value: Float): Float` y `effectiveAlpha(isIdle: Boolean, isDragging: Boolean, configuredIdleOpacity: Float): Float`.
    - `DismissZoneGeometry`: `buildDismissZoneFlags(): Int` (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN`) y `isInsideDismissZone(buttonCenterX: Float, buttonCenterY: Float, zoneCenterX: Float, zoneCenterY: Float, radiusPx: Float): Boolean` (inclusivo `<= radiusPx`).
  - `DictaSessionController` (`:app`): añade `floatingIdleOpacity: Float` a `DictaMainUiState`, carga/guarda en `SharedPreferences("dicta_overlay_prefs")` (`key = "floating_idle_opacity"`) y expone `setFloatingIdleOpacity(opacity: Float)` (acotado con `clampIdleOpacity`).
  - `FloatingDictationService` (`:app`): círculo compacto `🎙` en `Idle` con `alpha = effectiveAlpha(...)`, expansión a píldora en estados activos/aviso (`alpha = 1.0f`), y vista circular `✕` centrada abajo al arrastrar (`showDismissZone`, resaltado al entrar, `stopSelf()` limpiando dictado/audio/portapapeles al soltar dentro, ocultar en `ACTION_UP` fuera / `ACTION_CANCEL` / `onDestroy`).
  - `MainActivity` (`:app`) + `strings.xml`: `floating_idle_label = "🎙"`, `Slider` de opacidad (`15%–100%`) dentro de `FloatingDictationCard`.
- **Archivos permitidos**:
  - `app/src/main/kotlin/dev/dictaai/accessibility/NodeFieldInspector.kt`
  - `app/src/main/kotlin/dev/dictaai/accessibility/DictaAccessibilityService.kt`
  - `app/src/main/kotlin/dev/dictaai/session/DictaSessionController.kt`
  - `app/src/main/kotlin/dev/dictaai/overlay/FloatingDictationService.kt`
  - `app/src/main/kotlin/dev/dictaai/MainActivity.kt`
  - `app/src/main/res/values/strings.xml`
- **Patrón**: `OverlayWindowConfig` y `FloatingSessionPolicy` (objetos puros testeables en `:app` sin Robolectric) + `MutableStateFlow.update {}` en `DictaSessionController`.
- **Tests existentes del área**: `app/src/test/kotlin/dev/dictaai/overlay/DictationGlobalSecurityAndSessionTest.kt`, `app/src/test/kotlin/dev/dictaai/accessibility/NodeFieldInspectorTest.kt`, `app/src/test/kotlin/dev/dictaai/accessibility/WebEditorInspectionTest.kt` y `core/src/test/kotlin/dev/dictaai/core/dictation/*`.
- **Riesgos y Seguridad**: `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE` en la vista `✕`; `isSensitive == true` fuerza `preferPasteInsertion = false`; cierre desde `✕` cancela grabación y borra audio efímero vía `setFloatingServiceRunning(false)`; cero PII en `SharedPreferences`.
- **Setup**: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` · **Skill**: `trabajar`

## Orden de trabajo (≤ 5 pasos)
1. [x] `T1` — Añadir `supportsPasteAction` a `RawNodeInfo` / `NodeFieldInspector` y detección de `ACTION_PASTE` en `DictaAccessibilityService` (fix Google Keep y editores modernos). · Ancla: `2116126` · Impl: `47dc01f`
2. [x] `T2` — Implementar `OverlayAppearancePolicy` y `DismissZoneGeometry` (opacidad `15%–100%`, alpha efectivo, flags no-foco/no-toque y hit-test euclidiano inclusivo). · Ancla: `2116126` · Impl: `47dc01f`
3. [x] `T3` — Persistir y exponer `floatingIdleOpacity` en `DictaSessionController` (`SharedPreferences` sin PII + `MutableStateFlow.update {}`). · Ancla: `2116126` · Impl: `47dc01f`
4. [x] `T4` — Actualizar `FloatingDictationService` y `strings.xml`: círculo `🎙` en reposo con opacidad configurable, píldora opaca en grabación/aviso y zona inferior `✕` al arrastrar con cierre limpio. · Ancla: `2116126` · Impl: `47dc01f`
5. [x] `T5` — Añadir el `Slider` de opacidad en reposo (`15%–100%`) dentro de `FloatingDictationCard` en `MainActivity.kt`. · Ancla: `2116126` · Impl: `47dc01f`

## Trazabilidad (`G4`) y Evidencia Real (Tests elegidos en Pausa 3)

| Criterio | Test y método aprobado (en llano) | Estado |
| :--- | :--- | :--- |
| `C1` | `T1 [ADV]` Google Keep con `ACTION_PASTE` activa pegado real y contraseña sensible lo bloquea (Unitario Keep + contraseña sensible) | `VERDE` |
| `C2` | `T2` Opacidad en reposo `30%` y opacidad `100%` en interacción/arrastre/grabación (Unitario simple: solo `30%` y `100%`) | `VERDE` |
| `C3` | `T3 [ADV]` Zona inferior `✕` en borde exacto (`r` / `r+1`) y flags `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE` (Borde exacto + flags ventana) | `VERDE` |

- **ROJO post-ancla**: `2116126` — `:app:compileDebugUnitTestKotlin FAILED` (`supportsPasteAction`, `OverlayAppearancePolicy`, `DismissZoneGeometry` aún sin implementar).
- **VERDE + Regresión área**: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` (`BUILD SUCCESSFUL`) + `FloatingUxAndKeepPasteTest --rerun-tasks` VERDE. · **UI / Manual**: `Pendiente de prueba en dispositivo físico (Google Keep, Chrome chat y gesto ✕)`
- **`verificar-cierre.mjs` (`G1–G4`)**: `PASA — ancla 2116126, 0 tests alterados, autoría OK`

## Revisión (`/revisar`) y Notas
- **Veredicto**: `pendiente`
- **Observaciones / diferidas**: `ninguna`
