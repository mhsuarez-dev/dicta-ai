package dev.dictaai.accessibility

import dev.dictaai.session.GlobalPermissionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityConnectionStateTest {

    @Test
    fun `resolve devuelve CONNECTED siempre que isConnected sea true`() {
        val cases = listOf(
            Triple(true, false, false),
            Triple(true, true, false),
            Triple(true, false, true),
            Triple(true, true, true),
        )

        cases.forEach { (isConnected, inManager, inSettings) ->
            val status = AccessibilityStatusResolver.resolve(
                isConnected = isConnected,
                enabledInManager = inManager,
                enabledInSettings = inSettings,
            )
            assertEquals(AccessibilityConnectionStatus.CONNECTED, status)
            assertTrue(AccessibilityStatusResolver.isReadyForFloating(status))
        }
    }

    @Test
    fun `resolve devuelve ENABLED_BUT_DISCONNECTED si figura en Ajustes o Manager sin instancia conectada`() {
        val cases = listOf(
            Triple(false, true, false),
            Triple(false, false, true),
            Triple(false, true, true),
        )

        cases.forEach { (isConnected, inManager, inSettings) ->
            val status = AccessibilityStatusResolver.resolve(
                isConnected = isConnected,
                enabledInManager = inManager,
                enabledInSettings = inSettings,
            )
            assertEquals(AccessibilityConnectionStatus.ENABLED_BUT_DISCONNECTED, status)
            assertFalse(
                "No debe considerarse listo para botón flotante si está ENABLED_BUT_DISCONNECTED",
                AccessibilityStatusResolver.isReadyForFloating(status),
            )
        }
    }

    @Test
    fun `resolve devuelve DISABLED cuando no esta conectado ni habilitado en Manager ni Ajustes`() {
        val status = AccessibilityStatusResolver.resolve(
            isConnected = false,
            enabledInManager = false,
            enabledInSettings = false,
        )

        assertEquals(AccessibilityConnectionStatus.DISABLED, status)
        assertFalse(AccessibilityStatusResolver.isReadyForFloating(status))
    }

    @Test
    fun `AccessibilityDiagnostics expone status calculado defaults y compactSummary tecnico`() {
        val defaults = AccessibilityDiagnostics(
            isConnected = true,
            enabledInManager = false,
            enabledInSettings = false,
        )
        assertEquals(0, defaults.createCount)
        assertEquals(0, defaults.connectedCount)
        assertEquals(0, defaults.unbindCount)
        assertEquals(0, defaults.destroyCount)
        assertEquals(AccessibilityConnectionStatus.CONNECTED, defaults.status)

        val disconnected = AccessibilityDiagnostics(
            isConnected = false,
            enabledInManager = true,
            enabledInSettings = true,
            createCount = 3,
            connectedCount = 2,
            unbindCount = 4,
            destroyCount = 5,
        )
        assertEquals(AccessibilityConnectionStatus.ENABLED_BUT_DISCONNECTED, disconnected.status)

        val summary = disconnected.compactSummary()
        assertTrue(summary.isNotBlank())
        assertFalse(summary.contains("\n"))
        assertTrue(summary.contains("3"))
        assertTrue(summary.contains("2"))
        assertTrue(summary.contains("4"))
        assertTrue(summary.contains("5"))
        assertNotEquals(defaults.compactSummary(), summary)
    }

    @Test
    fun `GlobalPermissionStatus nunca habilita allReadyForFloating si Accesibilidad solo figura en Ajustes`() {
        val enabledInSettingsOnly = GlobalPermissionStatus(
            hasMic = true,
            hasOverlay = true,
            hasAccessibility = false,
            hasAccessibilityInSettings = true,
            hasNotifications = true,
            hasActiveModel = true,
        )
        assertFalse(
            "No debe habilitar botón flotante cuando Accesibilidad está desconectada aunque figure en Ajustes",
            enabledInSettingsOnly.allReadyForFloating,
        )

        val fullyConnected = GlobalPermissionStatus(
            hasMic = true,
            hasOverlay = true,
            hasAccessibility = true,
            hasAccessibilityInSettings = true,
            hasNotifications = true,
            hasActiveModel = true,
        )
        assertTrue(fullyConnected.allReadyForFloating)
    }
}
