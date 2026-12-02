package dev.dictaai.stt

import dev.dictaai.core.stt.CatalogError
import dev.dictaai.core.stt.SttErrorMessages
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class SttSecurityManifestTest {

    @Test
    fun androidManifestDeclaraPermisosDeRedYConfiguracionDeSeguridadEstricta() {
        val manifestFile = resolveAppFile("AndroidManifest.xml")
        assertTrue("No se encontro AndroidManifest.xml en ${manifestFile.absolutePath}", manifestFile.exists())

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        doc.documentElement.normalize()

        val permissions = mutableSetOf<String>()
        val permissionNodes = doc.getElementsByTagName("uses-permission")
        for (i in 0 until permissionNodes.length) {
            val element = permissionNodes.item(i) as Element
            permissions.add(element.getAttribute("android:name"))
        }

        assertTrue(permissions.contains("android.permission.INTERNET"))
        assertTrue(permissions.contains("android.permission.ACCESS_NETWORK_STATE"))

        val appNodes = doc.getElementsByTagName("application")
        assertEquals(1, appNodes.length)
        val appElement = appNodes.item(0) as Element

        assertEquals("false", appElement.getAttribute("android:allowBackup"))
        assertEquals("false", appElement.getAttribute("android:usesCleartextTraffic"))
        assertEquals("@xml/network_security_config", appElement.getAttribute("android:networkSecurityConfig"))

        val networkSecurityConfigFile = resolveAppFile("res/xml/network_security_config.xml")
        assertTrue(
            "No se encontro network_security_config.xml en ${networkSecurityConfigFile.absolutePath}",
            networkSecurityConfigFile.exists(),
        )
        val nscDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(networkSecurityConfigFile)
        nscDoc.documentElement.normalize()
        val baseConfigNodes = nscDoc.getElementsByTagName("base-config")
        assertEquals(1, baseConfigNodes.length)
        val baseConfigElement = baseConfigNodes.item(0) as Element
        assertEquals("false", baseConfigElement.getAttribute("cleartextTrafficPermitted"))
    }

    @Test
    fun mensajesDeErrorNoExponenRutasInternasParaNingunCatalogError() {
        val forbiddenTokens = listOf("/data/", "stt_models", ".staging", "active_model.txt", "filesDir")
        for (error in CatalogError.entries) {
            val message = SttErrorMessages.formatCatalogError(error)
            assertTrue("Mensaje vacio para $error", message.isNotBlank())
            for (token in forbiddenTokens) {
                assertFalse(
                    "Mensaje de $error expone ruta o detalle interno '$token': $message",
                    message.contains(token, ignoreCase = true),
                )
            }
        }
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File("src/main/$relativePath"),
            File("app/src/main/$relativePath"),
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }
}
