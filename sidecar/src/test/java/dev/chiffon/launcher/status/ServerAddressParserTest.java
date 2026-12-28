package dev.chiffon.launcher.status;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerAddressParserTest {

    @Test
    void parsesValidDomainsIpv4LanLoopbackAndBracketedIpv6() {
        var domain = ServerAddressParser.parse("Play.Example.COM");
        assertEquals("play.example.com", domain.host());
        assertEquals(25565, domain.port());
        assertFalse(domain.explicitPort());
        assertFalse(domain.ipLiteral());
        assertEquals("play.example.com", domain.normalized());

        var domainPort = ServerAddressParser.parse("mc.example.com:25566");
        assertEquals("mc.example.com", domainPort.host());
        assertEquals(25566, domainPort.port());
        assertTrue(domainPort.explicitPort());
        assertFalse(domainPort.ipLiteral());
        assertEquals("mc.example.com:25566", domainPort.normalized());

        var loopbackV4 = ServerAddressParser.parse("127.0.0.1:25565");
        assertEquals("127.0.0.1", loopbackV4.host());
        assertEquals(25565, loopbackV4.port());
        assertTrue(loopbackV4.explicitPort());
        assertTrue(loopbackV4.ipLiteral());

        var lanIp = ServerAddressParser.parse("192.168.1.42");
        assertEquals("192.168.1.42", lanIp.host());
        assertEquals(25565, lanIp.port());
        assertFalse(lanIp.explicitPort());
        assertTrue(lanIp.ipLiteral());

        var lan10 = ServerAddressParser.parse("10.0.0.5:19132");
        assertEquals("10.0.0.5", lan10.host());
        assertEquals(19132, lan10.port());

        var localhost = ServerAddressParser.parse("localhost:25565");
        assertEquals("localhost", localhost.host());
        assertEquals(25565, localhost.port());

        var ipv6 = ServerAddressParser.parse("[::1]:25565");
        assertEquals("::1", ipv6.host());
        assertEquals(25565, ipv6.port());
        assertTrue(ipv6.explicitPort());
        assertTrue(ipv6.ipLiteral());
        assertTrue(ipv6.ipv6());
        assertEquals("[::1]:25565", ipv6.normalized());

        var ipv6NoPort = ServerAddressParser.parse("[2001:DB8::1]");
        assertEquals("2001:db8::1", ipv6NoPort.host());
        assertEquals(25565, ipv6NoPort.port());
        assertFalse(ipv6NoPort.explicitPort());
        assertEquals("[2001:db8::1]", ipv6NoPort.normalized());
    }

    @Test
    void acceptsBoundaryLength259AndRejects260() {
        // 4 labels of 63 chars + 3 dots = 255? Hostname max is 253, + ":25565" (6 chars) = 259
        String label63 = "a".repeat(63);
        String label61 = "b".repeat(61);
        String host253 = label63 + "." + label63 + "." + label63 + "." + label61; // 63*3 + 3 + 61 = 253
        assertEquals(253, host253.length());

        String addr259 = host253 + ":25565";
        assertEquals(259, addr259.length());
        var parsed = ServerAddressParser.parse(addr259);
        assertEquals(25565, parsed.port());

        String addr260 = host253 + "a:25565";
        assertEquals(260, addr260.length());
        assertInvalid(addr260);
    }

    @Test
    void rejectsInvalidAddressesControlCharsSchemesPortsAndUnspecified() {
        String[] invalidCases = {
                "",
                "   ",
                " play.example.com",
                "play.example.com ",
                "play .example.com",
                "play.example.com\n",
                "play.example.com\r",
                "play.example.com\u0000",
                "https://play.example.com",
                "http://127.0.0.1:25565",
                "minecraft://play.example.com",
                "play.example.com/status",
                "play.example.com\\status",
                "user@play.example.com",
                "user:pass@play.example.com:25565",
                "play.example.com:0",
                "play.example.com:65536",
                "play.example.com:-1",
                "play.example.com:abc",
                "play.example.com:",
                ":25565",
                "::1",
                "[::1]:0",
                "[::1]:70000",
                "[::1]extra",
                "[::1",
                "::1]",
                "0.0.0.0",
                "0.0.0.0:25565",
                "[::]",
                "[::]:25565",
                "[0:0:0:0:0:0:0:0]",
                "[::ffff:0.0.0.0]:25565",
                "999.1.1.1",
                "1.2.3",
                "1.2.3.4.5",
                "01.2.3.4",
                "-bad.example.com",
                "bad-.example.com",
                ".example.com",
                "example.com.",
                "a..b.com"
        };

        for (String raw : invalidCases) {
            assertInvalid(raw);
        }
    }

    private static void assertInvalid(String raw) {
        RpcException ex = assertThrows(
                RpcException.class,
                () -> ServerAddressParser.parse(raw),
                "Expected invalid address to be rejected: '" + raw + "'"
        );
        assertEquals(RpcErrorCode.INVALID_SERVER_ADDRESS, ex.errorCode());
        assertFalse(ex.errorCode().retryable());
    }
}
