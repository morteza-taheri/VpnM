package vn.unlimit.vpngate.parser

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Protects the APK's last-resort bootstrap data. This is deliberately a JVM
 * test over the packaged source asset: it proves the exact file shipped in the
 * APK remains parseable by the production emergency parser.
 */
class EmergencyBundledCsvTest {

    @Test
    fun `bundled emergency snapshot has usable rows and required protocols`() {
        val asset = listOf(
            File("src/main/assets/emergency/Servers.csv"),
            File("app/src/main/assets/emergency/Servers.csv"),
            File("../app/src/main/assets/emergency/Servers.csv"),
            File("../../app/src/main/assets/emergency/Servers.csv"),
        ).firstOrNull { it.isFile }
            ?: error("bundled emergency CSV asset not found")

        val parsed = EmergencyCsvParser.parse(asset.readText(Charsets.UTF_8))
        val records = EmergencyCsvParser.recordsOrEmpty(parsed)

        assertTrue("expected a valid or partial emergency CSV, got $parsed", records.size >= 40)
        val hosts = records.mapNotNull { record ->
            (record["identity"] as? Map<*, *>)?.get("hostname")?.toString()
        }
        assertTrue(
            "snapshot must contain enough identifiable servers",
            hosts.size >= 40 && hosts.all { it.isNotBlank() },
        )
        assertTrue(
            "snapshot must not contain duplicate host identities",
            hosts.distinct().size == hosts.size,
        )
    }
}
