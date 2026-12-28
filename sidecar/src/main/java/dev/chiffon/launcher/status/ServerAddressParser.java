package dev.chiffon.launcher.status;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;

import java.util.Locale;
import java.util.Objects;

/**
 * Strict parser and validator for Minecraft Java Edition server addresses ({@code host[:port]}).
 *
 * <p>Supported forms:
 * <ul>
 *   <li>Domain hostname with optional port: {@code play.example.com}, {@code play.example.com:25566}, {@code localhost}</li>
 *   <li>IPv4 literal with optional port: {@code 127.0.0.1}, {@code 192.168.1.10:25565}</li>
 *   <li>Bracketed IPv6 literal with optional port: {@code [::1]}, {@code [::1]:25565}, {@code [2001:db8::1]:25566}</li>
 * </ul>
 *
 * <p>Explicitly allows loopback ({@code 127.0.0.1}, {@code ::1}, {@code localhost}) and private LAN IPs,
 * while rejecting unspecified addresses ({@code 0.0.0.0}, {@code ::}, {@code ::ffff:0.0.0.0}),
 * whitespace, control characters, URL schemes, paths, {@code userinfo@}, ports outside {@code 1..65535},
 * and total lengths exceeding {@value #MAX_ADDRESS_LENGTH}.
 */
public final class ServerAddressParser {
    public static final int DEFAULT_PORT = 25565;
    public static final int MIN_PORT = 1;
    public static final int MAX_PORT = 65535;
    public static final int MAX_ADDRESS_LENGTH = 259;
    private static final int MAX_HOSTNAME_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;

    private ServerAddressParser() {
    }

    public record ParsedServerAddress(
            String host,
            int port,
            boolean explicitPort,
            boolean ipLiteral,
            boolean ipv6,
            String normalized
    ) {
        public ParsedServerAddress {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(normalized, "normalized");
        }
    }

    /**
     * Parses and validates a raw server address string.
     *
     * @throws RpcException with {@link RpcErrorCode#INVALID_SERVER_ADDRESS} on any syntax or policy violation
     */
    public static ParsedServerAddress parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw invalid("Server address must not be empty");
        }
        if (raw.length() > MAX_ADDRESS_LENGTH) {
            throw invalid("Server address exceeds maximum length of " + MAX_ADDRESS_LENGTH + " characters");
        }
        if (raw.contains("://")) {
            throw invalid("Server address must not include a URL scheme");
        }

        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                throw invalid("Server address must not contain whitespace or control characters");
            }
            if (c == '/' || c == '\\' || c == '@' || c == '?' || c == '#') {
                throw invalid("Server address contains forbidden character '" + c + "'");
            }
        }

        if (raw.charAt(0) == '[') {
            return parseBracketedIpv6(raw);
        }
        return parseHostOrIpv4(raw);
    }

    private static ParsedServerAddress parseBracketedIpv6(String raw) {
        int closeIdx = raw.indexOf(']');
        if (closeIdx <= 1) {
            throw invalid("Malformed bracketed IPv6 server address");
        }
        String ipv6Raw = raw.substring(1, closeIdx);
        if (ipv6Raw.indexOf('[') >= 0 || ipv6Raw.indexOf(']') >= 0 || ipv6Raw.indexOf('%') >= 0) {
            throw invalid("Invalid characters inside IPv6 literal");
        }

        String remainder = raw.substring(closeIdx + 1);
        int port = DEFAULT_PORT;
        boolean explicitPort = false;
        if (!remainder.isEmpty()) {
            if (remainder.charAt(0) != ':') {
                throw invalid("Unexpected characters after IPv6 closing bracket");
            }
            port = parsePort(remainder.substring(1));
            explicitPort = true;
        }

        byte[] addrBytes = parseIpv6Bytes(ipv6Raw);
        if (isUnspecifiedIpv6(addrBytes)) {
            throw invalid("Unspecified IPv6 address is not permitted");
        }

        String canonicalHost = ipv6Raw.toLowerCase(Locale.ROOT);
        String normalized = explicitPort ? ("[" + canonicalHost + "]:" + port) : ("[" + canonicalHost + "]");
        return new ParsedServerAddress(canonicalHost, port, explicitPort, true, true, normalized);
    }

    private static ParsedServerAddress parseHostOrIpv4(String raw) {
        if (raw.indexOf('[') >= 0 || raw.indexOf(']') >= 0) {
            throw invalid("Unexpected brackets in server address");
        }

        int firstColon = raw.indexOf(':');
        int lastColon = raw.lastIndexOf(':');
        if (firstColon != lastColon) {
            throw invalid("IPv6 addresses must be enclosed in square brackets, e.g. [::1]:25565");
        }

        String hostPart;
        int port = DEFAULT_PORT;
        boolean explicitPort = false;
        if (firstColon >= 0) {
            hostPart = raw.substring(0, firstColon);
            port = parsePort(raw.substring(firstColon + 1));
            explicitPort = true;
        } else {
            hostPart = raw;
        }

        if (hostPart.isEmpty()) {
            throw invalid("Server address host must not be empty");
        }
        if (hostPart.length() > MAX_HOSTNAME_LENGTH) {
            throw invalid("Server host exceeds maximum length of " + MAX_HOSTNAME_LENGTH + " characters");
        }

        if (looksAllNumericLabels(hostPart)) {
            byte[] ipv4 = parseIpv4Bytes(hostPart);
            if (ipv4 == null) {
                throw invalid("Invalid IPv4 server address: '" + hostPart + "'");
            }
            if (ipv4[0] == 0 && ipv4[1] == 0 && ipv4[2] == 0 && ipv4[3] == 0) {
                throw invalid("Unspecified IPv4 address 0.0.0.0 is not permitted");
            }
            String canonicalHost = (ipv4[0] & 0xFF) + "." + (ipv4[1] & 0xFF) + "."
                    + (ipv4[2] & 0xFF) + "." + (ipv4[3] & 0xFF);
            String normalized = explicitPort ? (canonicalHost + ":" + port) : canonicalHost;
            return new ParsedServerAddress(canonicalHost, port, explicitPort, true, false, normalized);
        }

        String canonicalHost = validateAndNormalizeHostname(hostPart);
        String normalized = explicitPort ? (canonicalHost + ":" + port) : canonicalHost;
        return new ParsedServerAddress(canonicalHost, port, explicitPort, false, false, normalized);
    }

    private static int parsePort(String portStr) {
        if (portStr == null || portStr.isEmpty() || portStr.length() > 5) {
            throw invalid("Invalid port number");
        }
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                throw invalid("Port must contain ASCII digits only");
            }
        }
        int port = Integer.parseInt(portStr);
        if (port < MIN_PORT || port > MAX_PORT) {
            throw invalid("Port must be in range " + MIN_PORT + ".." + MAX_PORT + ", got " + port);
        }
        return port;
    }

    private static boolean looksAllNumericLabels(String host) {
        if (host.isEmpty()) {
            return false;
        }
        boolean sawDigit = false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c >= '0' && c <= '9') {
                sawDigit = true;
            } else if (c != '.') {
                return false;
            }
        }
        return sawDigit;
    }

    private static byte[] parseIpv4Bytes(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            if (part.length() > 1 && part.charAt(0) == '0') {
                return null;
            }
            int val = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            out[i] = (byte) val;
        }
        return out;
    }

    private static String validateAndNormalizeHostname(String host) {
        if (host.startsWith(".") || host.endsWith(".")) {
            throw invalid("Hostname must not start or end with '.'");
        }
        String[] labels = host.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty() || label.length() > MAX_LABEL_LENGTH) {
                throw invalid("Invalid hostname label length in '" + host + "'");
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                throw invalid("Hostname label must not start or end with '-'");
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z')
                        || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c == '-';
                if (!ok) {
                    throw invalid("Hostname contains invalid character '" + c + "'");
                }
            }
        }
        // RFC 1123/3696: top-level label in a multi-label hostname must not be all-numeric
        String lastLabel = labels[labels.length - 1];
        boolean lastAllDigits = true;
        for (int i = 0; i < lastLabel.length(); i++) {
            char c = lastLabel.charAt(i);
            if (c < '0' || c > '9') {
                lastAllDigits = false;
                break;
            }
        }
        if (lastAllDigits) {
            throw invalid("Hostname top-level label must not be purely numeric");
        }
        return host.toLowerCase(Locale.ROOT);
    }

    /**
     * Strictly parses an IPv6 literal into 16 bytes without invoking any DNS resolution.
     * Supports standard {@code ::} zero compression and trailing IPv4-mapped quads (e.g. {@code ::ffff:127.0.0.1}).
     */
    private static byte[] parseIpv6Bytes(String raw) {
        if (raw.isEmpty() || raw.length() > 45) {
            throw invalid("Invalid IPv6 address length");
        }
        if (raw.indexOf(":::") >= 0) {
            throw invalid("Invalid IPv6 triple colon");
        }

        int doubleColon = raw.indexOf("::");
        if (doubleColon >= 0 && raw.indexOf("::", doubleColon + 2) >= 0) {
            throw invalid("IPv6 address must not contain multiple '::' compressions");
        }

        String leftPart;
        String rightPart;
        boolean hasCompression = doubleColon >= 0;
        if (hasCompression) {
            leftPart = raw.substring(0, doubleColon);
            rightPart = raw.substring(doubleColon + 2);
            if (leftPart.startsWith(":") || leftPart.endsWith(":")
                    || rightPart.startsWith(":") || rightPart.endsWith(":")) {
                throw invalid("Malformed IPv6 colon placement");
            }
        } else {
            if (raw.startsWith(":") || raw.endsWith(":")) {
                throw invalid("Malformed IPv6 colon placement");
            }
            leftPart = raw;
            rightPart = "";
        }

        int[] leftGroups = parseIpv6SegmentGroups(leftPart, !hasCompression);
        int[] rightGroups = hasCompression ? parseIpv6SegmentGroups(rightPart, true) : new int[0];

        int totalGroups = leftGroups.length + rightGroups.length;
        if (hasCompression) {
            if (totalGroups > 7) {
                throw invalid("Too many groups in compressed IPv6 address");
            }
        } else if (totalGroups != 8) {
            throw invalid("Uncompressed IPv6 address must have exactly 8 groups");
        }

        byte[] out = new byte[16];
        int outIdx = 0;
        for (int g : leftGroups) {
            out[outIdx++] = (byte) ((g >>> 8) & 0xFF);
            out[outIdx++] = (byte) (g & 0xFF);
        }
        int zeroGroups = 8 - totalGroups;
        outIdx += zeroGroups * 2;
        for (int g : rightGroups) {
            out[outIdx++] = (byte) ((g >>> 8) & 0xFF);
            out[outIdx++] = (byte) (g & 0xFF);
        }
        return out;
    }

    private static int[] parseIpv6SegmentGroups(String segment, boolean allowTrailingIpv4) {
        if (segment.isEmpty()) {
            return new int[0];
        }
        String[] tokens = segment.split(":", -1);
        int count = 0;
        int[] tmp = new int[8];
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i];
            if (tok.isEmpty()) {
                throw invalid("Empty group in IPv6 address");
            }
            if (tok.indexOf('.') >= 0) {
                if (!allowTrailingIpv4 || i != tokens.length - 1) {
                    throw invalid("Embedded IPv4 is only valid as the final segment of an IPv6 address");
                }
                byte[] ipv4 = parseIpv4Bytes(tok);
                if (ipv4 == null) {
                    throw invalid("Invalid embedded IPv4 in IPv6 address");
                }
                if (count + 2 > 8) {
                    throw invalid("Too many groups in IPv6 address");
                }
                tmp[count++] = ((ipv4[0] & 0xFF) << 8) | (ipv4[1] & 0xFF);
                tmp[count++] = ((ipv4[2] & 0xFF) << 8) | (ipv4[3] & 0xFF);
            } else {
                if (tok.length() > 4) {
                    throw invalid("IPv6 hex group exceeds 4 hex digits");
                }
                int val = 0;
                for (int j = 0; j < tok.length(); j++) {
                    int digit = hexValue(tok.charAt(j));
                    if (digit < 0) {
                        throw invalid("Invalid hex character in IPv6 address");
                    }
                    val = (val << 4) | digit;
                }
                if (count + 1 > 8) {
                    throw invalid("Too many groups in IPv6 address");
                }
                tmp[count++] = val;
            }
        }
        int[] result = new int[count];
        System.arraycopy(tmp, 0, result, 0, count);
        return result;
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static boolean isUnspecifiedIpv6(byte[] addr) {
        boolean allZero = true;
        for (byte b : addr) {
            if (b != 0) {
                allZero = false;
                break;
            }
        }
        if (allZero) {
            return true;
        }
        // Reject IPv4-mapped unspecified ::ffff:0.0.0.0
        for (int i = 0; i < 10; i++) {
            if (addr[i] != 0) {
                return false;
            }
        }
        return (addr[10] & 0xFF) == 0xFF
                && (addr[11] & 0xFF) == 0xFF
                && addr[12] == 0
                && addr[13] == 0
                && addr[14] == 0
                && addr[15] == 0;
    }

    private static RpcException invalid(String message) {
        return new RpcException(RpcErrorCode.INVALID_SERVER_ADDRESS, message);
    }
}
