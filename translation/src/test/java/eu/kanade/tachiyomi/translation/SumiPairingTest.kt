package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SumiPairingTest {
    // exactly what sumi-server's pairing.rs encodes (its payload_round_trips_and_escapes test)
    private val server =
        "sumi://pair?v=1&url=http%3A%2F%2F192.168.1.5%3A5031&url=http%3A%2F%2F10.0.0.2%3A5031&token=sumi-ab%26c%20d%25"

    @Test
    fun `parses the server payload`() {
        val p = (SumiPairing.parse(server) as SumiPairing.Parsed.Ok).pairing
        assertEquals(listOf("http://192.168.1.5:5031", "http://10.0.0.2:5031"), p.urls)
        assertEquals("sumi-ab&c d%", p.token)
        assertFalse(p.toString().contains("sumi-ab"))
    }

    @Test
    fun `ignores unknown parameters and whitespace`() {
        assertTrue(SumiPairing.parse(" $server&name=pc\n") is SumiPairing.Parsed.Ok)
    }

    @Test
    fun `newer version asks for an update`() {
        assertEquals(SumiPairing.Parsed.NewerVersion, SumiPairing.parse("sumi://pair?v=2&url=http%3A%2F%2Fa%3A1&token=t"))
    }

    @Test
    fun `rejects codes it cannot use`() {
        listOf(
            "http://192.168.1.5:5031",
            "sumi://pair?url=http%3A%2F%2Fa%3A1&token=t",
            "sumi://pair?v=1&token=t",
            "sumi://pair?v=1&url=http%3A%2F%2Fa%3A1",
            "sumi://pair?v=1&url=ftp%3A%2F%2Fa&token=t",
            "sumi://pair?v=1&url=http%3A%2F%2Fa%3A1&token=t%Z1",
        ).forEach { assertEquals(SumiPairing.Parsed.Invalid, SumiPairing.parse(it), it) }
    }
}
