package dev.chiffon.launcher.status;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Hashtable;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Pure {@link java.net.Socket} Minecraft 1.7+ modern Server List Ping (SLP) client (zero Netty dependencies).
 *
 * <p>Security &amp; resilience invariants:
 * <ul>
 *   <li>DNS SRV lookup ({@code _minecraft._tcp.<host>}) executes ONLY when no explicit port is given
 *       and the host is a domain name (not an IP literal), with initial timeout 1000ms and 1 retry,
 *       falling back to direct {@code host:25565} on any failure or timeout.</li>
 *   <li>Handshake ({@code 0x00}, state {@code 1}) ALWAYS sends the original {@code host} and {@code port}
 *       for virtual-host / proxy routing compatibility.</li>
 *   <li>Strict VarInt decoding (max 5 bytes; rejects negative values and 32-bit overflow).</li>
 *   <li>Pre-allocation bounds check: {@code packetLength} and {@code jsonLength} must each be
 *       {@code <= 524,288} bytes (512 KB) BEFORE allocating any byte array ({@code RESPONSE_TOO_LARGE}).</li>
 *   <li>Total deadline enforced via {@link System#nanoTime()}, dynamically re-applying
 *       {@link Socket#setSoTimeout(int)} on every read to defeat slow-drip responses.</li>
 *   <li>Explicitly discards {@code favicon}, {@code players.sample}, {@code forgeData}, and {@code modinfo}.</li>
 *   <li>Flattens string or JSON Chat Component MOTD with max depth 16 and max 256 visited nodes,
 *       strips {@code §[0-9a-fk-orA-FK-OR]} and control characters, and caps lengths
 *       ({@code motd_plain <= 256}, {@code version_name <= 64}).</li>
 *   <li>Optional Ping/Pong ({@code 0x01}): if Ping/Pong fails or times out after a valid Status Response,
 *       still returns {@code ONLINE} with {@code latency_ms = null}.</li>
 * </ul>
 */
public final class MinecraftSlpClient {
    public static final int MAX_RESPONSE_BYTES = 512 * 1024; // 524,288 bytes
    public static final int MAX_MOTD_DEPTH = 16;
    public static final int MAX_MOTD_NODES = 256;
    public static final int MAX_MOTD_CHARS = 256;
    public static final int MAX_VERSION_NAME_CHARS = 64;
    public static final int DEFAULT_PROTOCOL_VERSION = 767;
    public static final int SRV_TIMEOUT_INITIAL_MS = 1000;
    public static final int SRV_TIMEOUT_RETRIES = 1;

    public static final String STATUS_ONLINE = "ONLINE";
    public static final String STATUS_OFFLINE = "OFFLINE";

    public static final String REASON_TIMEOUT = "TIMEOUT";
    public static final String REASON_CONNECTION_REFUSED = "CONNECTION_REFUSED";
    public static final String REASON_DNS_FAILED = "DNS_FAILED";
    public static final String REASON_RESPONSE_TOO_LARGE = "RESPONSE_TOO_LARGE";
    public static final String REASON_INVALID_RESPONSE = "INVALID_RESPONSE";
    public static final String REASON_NETWORK_ERROR = "NETWORK_ERROR";

    private static final Pattern SECTION_FORMAT_PATTERN = Pattern.compile("\u00A7[0-9a-fk-orA-FK-OR]");

    @FunctionalInterface
    public interface SrvResolver {
        Optional<ResolvedTarget> resolve(String host, int timeoutMs);
    }

    public record ResolvedTarget(String host, int port) {
        public ResolvedTarget {
            Objects.requireNonNull(host, "host");
        }
    }

    public record SlpQueryResult(
            boolean online,
            String resolvedHost,
            int resolvedPort,
            boolean srvResolved,
            Integer onlinePlayers,
            Integer maxPlayers,
            String versionName,
            Integer protocolVersion,
            String motdPlain,
            Long latencyMs,
            String reason
    ) {
        public static SlpQueryResult offline(
                String resolvedHost,
                int resolvedPort,
                boolean srvResolved,
                String reason
        ) {
            return new SlpQueryResult(
                    false,
                    resolvedHost,
                    resolvedPort,
                    srvResolved,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    reason
            );
        }
    }

    private final SrvResolver srvResolver;

    public MinecraftSlpClient() {
        this(MinecraftSlpClient::resolveSrvViaJndi);
    }

    public MinecraftSlpClient(SrvResolver srvResolver) {
        this.srvResolver = Objects.requireNonNull(srvResolver, "srvResolver");
    }

    public SlpQueryResult query(ServerAddressParser.ParsedServerAddress address, int timeoutMs) {
        Objects.requireNonNull(address, "address");
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMs));

        String connectHost = address.host();
        int connectPort = address.port();
        boolean srvResolved = false;

        // DNS SRV lookup ONLY when port is omitted AND host is a domain name (not an IP literal)
        if (!address.explicitPort() && !address.ipLiteral()) {
            int srvBudgetMs = Math.min(SRV_TIMEOUT_INITIAL_MS, Math.max(100, (int) remainingMillisRaw(deadlineNanos)));
            try {
                Optional<ResolvedTarget> srv = srvResolver.resolve(address.host(), srvBudgetMs);
                if (srv.isPresent()) {
                    connectHost = srv.get().host();
                    connectPort = srv.get().port();
                    srvResolved = true;
                }
            } catch (RuntimeException ignored) {
                // Fall back to direct host:25565
            }
        }

        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            int connectTimeout = requireRemainingTimeoutMs(deadlineNanos);
            socket.connect(new InetSocketAddress(connectHost, connectPort), connectTimeout);

            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            // 1. Handshake packet (0x00, state=1) carrying ORIGINAL host and port
            byte[] handshakePacket = buildHandshakePacket(address.host(), address.port());
            // 2. Status Request packet (0x00)
            byte[] statusRequestPacket = new byte[]{0x01, 0x00};

            out.write(handshakePacket);
            out.write(statusRequestPacket);
            out.flush();

            // 3. Status Response packet (0x00)
            VarIntRead packetLenRead = readVarInt(socket, in, deadlineNanos);
            int packetLength = packetLenRead.value();
            if (packetLength > MAX_RESPONSE_BYTES) {
                return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_RESPONSE_TOO_LARGE);
            }
            if (packetLength <= 0) {
                return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_INVALID_RESPONSE);
            }

            VarIntRead packetIdRead = readVarInt(socket, in, deadlineNanos);
            if (packetIdRead.value() != 0x00) {
                return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_INVALID_RESPONSE);
            }

            VarIntRead jsonLenRead = readVarInt(socket, in, deadlineNanos);
            int jsonLength = jsonLenRead.value();
            // Validate jsonLength BEFORE allocating byte[]
            if (jsonLength > MAX_RESPONSE_BYTES) {
                return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_RESPONSE_TOO_LARGE);
            }
            int headerBytes = packetIdRead.bytesRead() + jsonLenRead.bytesRead();
            if (jsonLength < 0 || headerBytes + jsonLength > packetLength) {
                return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_INVALID_RESPONSE);
            }

            byte[] jsonBytes = new byte[jsonLength];
            readFully(socket, in, jsonBytes, deadlineNanos);

            int trailingBytes = packetLength - headerBytes - jsonLength;
            if (trailingBytes > 0) {
                skipFully(socket, in, trailingBytes, deadlineNanos);
            }

            ParsedStatusPayload payload = parseStatusJson(new String(jsonBytes, StandardCharsets.UTF_8));

            // 4. Optional Ping/Pong (0x01) for latency_ms; failures still return ONLINE with latency_ms = null
            Long latencyMs = tryPingPong(socket, out, in, deadlineNanos);

            return new SlpQueryResult(
                    true,
                    connectHost,
                    connectPort,
                    srvResolved,
                    payload.onlinePlayers(),
                    payload.maxPlayers(),
                    payload.versionName(),
                    payload.protocolVersion(),
                    payload.motdPlain(),
                    latencyMs,
                    null
            );
        } catch (ResponseTooLargeException e) {
            return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_RESPONSE_TOO_LARGE);
        } catch (InvalidResponseException e) {
            return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_INVALID_RESPONSE);
        } catch (SocketTimeoutException e) {
            return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_TIMEOUT);
        } catch (ConnectException e) {
            return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_CONNECTION_REFUSED);
        } catch (UnknownHostException e) {
            return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_DNS_FAILED);
        } catch (IOException e) {
            return SlpQueryResult.offline(connectHost, connectPort, srvResolved, REASON_NETWORK_ERROR);
        }
    }

    private static Long tryPingPong(Socket socket, OutputStream out, InputStream in, long deadlineNanos) {
        try {
            if (remainingMillisRaw(deadlineNanos) <= 0) {
                return null;
            }
            long pingPayload = System.nanoTime();
            byte[] pingPacket = new byte[10];
            pingPacket[0] = 0x09; // length: 1 (packetId) + 8 (long)
            pingPacket[1] = 0x01; // packetId: Ping
            writeLongBigEndian(pingPacket, 2, pingPayload);

            long pingStartNanos = System.nanoTime();
            out.write(pingPacket);
            out.flush();

            VarIntRead pongLenRead = readVarInt(socket, in, deadlineNanos);
            int pongLen = pongLenRead.value();
            if (pongLen < 9 || pongLen > 64) {
                return null;
            }
            VarIntRead pongIdRead = readVarInt(socket, in, deadlineNanos);
            if (pongIdRead.value() != 0x01) {
                return null;
            }
            if (pongLen - pongIdRead.bytesRead() < 8) {
                return null;
            }
            byte[] echoedBytes = new byte[8];
            readFully(socket, in, echoedBytes, deadlineNanos);
            long echoed = readLongBigEndian(echoedBytes);
            if (echoed != pingPayload) {
                return null;
            }
            return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStartNanos));
        } catch (IOException | InvalidResponseException e) {
            return null;
        }
    }

    private record ParsedStatusPayload(
            Integer onlinePlayers,
            Integer maxPlayers,
            String versionName,
            Integer protocolVersion,
            String motdPlain
    ) {
    }

    static ParsedStatusPayload parseStatusJson(String jsonText) {
        JsonElement rootEl;
        try {
            rootEl = JsonParser.parseString(jsonText);
        } catch (JsonParseException e) {
            throw new InvalidResponseException("Malformed SLP JSON payload", e);
        }
        if (!rootEl.isJsonObject()) {
            throw new InvalidResponseException("SLP JSON payload must be an object");
        }
        JsonObject root = rootEl.getAsJsonObject();

        // Explicitly ignore favicon, players.sample, forgeData, and modinfo.
        Integer onlinePlayers = null;
        Integer maxPlayers = null;
        JsonElement playersEl = root.get("players");
        if (playersEl != null && playersEl.isJsonObject()) {
            JsonObject playersObj = playersEl.getAsJsonObject();
            onlinePlayers = extractNonNegativeInt(playersObj.get("online"));
            maxPlayers = extractNonNegativeInt(playersObj.get("max"));
        }

        String versionName = null;
        Integer protocolVersion = null;
        JsonElement versionEl = root.get("version");
        if (versionEl != null && versionEl.isJsonObject()) {
            JsonObject versionObj = versionEl.getAsJsonObject();
            JsonElement nameEl = versionObj.get("name");
            if (nameEl != null && nameEl.isJsonPrimitive()) {
                String cleaned = sanitizeText(nameEl.getAsString(), MAX_VERSION_NAME_CHARS);
                if (!cleaned.isEmpty()) {
                    versionName = cleaned;
                }
            }
            protocolVersion = extractInt(versionObj.get("protocol"));
        }

        String motdPlain = null;
        JsonElement descEl = root.get("description");
        if (descEl != null && !descEl.isJsonNull()) {
            String flattened = flattenMotd(descEl);
            String cleaned = sanitizeText(flattened, MAX_MOTD_CHARS);
            if (!cleaned.isEmpty()) {
                motdPlain = cleaned;
            }
        }

        return new ParsedStatusPayload(onlinePlayers, maxPlayers, versionName, protocolVersion, motdPlain);
    }

    /**
     * Recursively flattens a Minecraft MOTD (plain string or JSON Chat Component object/array)
     * into raw text with strict depth ({@value #MAX_MOTD_DEPTH}) and node ({@value #MAX_MOTD_NODES}) bounds.
     */
    static String flattenMotd(JsonElement element) {
        StringBuilder sb = new StringBuilder();
        int[] visitedNodes = new int[]{0};
        flattenMotdRecursive(element, 0, visitedNodes, sb);
        return sb.toString();
    }

    private static void flattenMotdRecursive(JsonElement el, int depth, int[] visitedNodes, StringBuilder sb) {
        if (el == null || el.isJsonNull() || depth > MAX_MOTD_DEPTH || visitedNodes[0] >= MAX_MOTD_NODES) {
            return;
        }
        if (sb.length() >= MAX_MOTD_CHARS * 4) {
            return;
        }
        visitedNodes[0]++;

        if (el.isJsonPrimitive()) {
            sb.append(el.getAsString());
            return;
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            for (JsonElement child : arr) {
                if (visitedNodes[0] >= MAX_MOTD_NODES || sb.length() >= MAX_MOTD_CHARS * 4) {
                    break;
                }
                flattenMotdRecursive(child, depth + 1, visitedNodes, sb);
            }
            return;
        }
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            JsonElement textEl = obj.get("text");
            if (textEl != null && textEl.isJsonPrimitive()) {
                sb.append(textEl.getAsString());
            } else {
                JsonElement translateEl = obj.get("translate");
                if (translateEl != null && translateEl.isJsonPrimitive()) {
                    sb.append(translateEl.getAsString());
                }
            }
            JsonElement extraEl = obj.get("extra");
            if (extraEl != null && extraEl.isJsonArray()) {
                JsonArray extraArr = extraEl.getAsJsonArray();
                for (JsonElement child : extraArr) {
                    if (visitedNodes[0] >= MAX_MOTD_NODES || sb.length() >= MAX_MOTD_CHARS * 4) {
                        break;
                    }
                    flattenMotdRecursive(child, depth + 1, visitedNodes, sb);
                }
            }
        }
    }

    static String sanitizeText(String raw, int maxChars) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String withoutCodes = SECTION_FORMAT_PATTERN.matcher(raw).replaceAll("");
        StringBuilder sb = new StringBuilder(Math.min(withoutCodes.length(), maxChars));
        boolean prevSpace = false;
        for (int i = 0; i < withoutCodes.length(); i++) {
            char c = withoutCodes.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                if (sb.length() > 0 && !prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
                continue;
            }
            if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                continue;
            }
            if (c == ' ') {
                if (sb.length() > 0 && !prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
                continue;
            }
            sb.append(c);
            prevSpace = false;
            if (sb.length() >= maxChars) {
                break;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        // Avoid leaving a dangling high surrogate at truncation boundary
        if (end > 0 && Character.isHighSurrogate(sb.charAt(end - 1))) {
            end--;
        }
        return sb.substring(0, end);
    }

    private static Integer extractInt(JsonElement el) {
        if (el == null || !el.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (!prim.isNumber()) {
            return null;
        }
        try {
            double d = prim.getAsDouble();
            int i = prim.getAsInt();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != i) {
                return null;
            }
            return i;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer extractNonNegativeInt(JsonElement el) {
        Integer v = extractInt(el);
        return (v != null && v >= 0) ? v : null;
    }

    private static byte[] buildHandshakePacket(String host, int port) {
        byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream payload = new ByteArrayOutputStream(16 + hostBytes.length);
        writeVarInt(payload, 0x00); // Handshake packet ID
        writeVarInt(payload, DEFAULT_PROTOCOL_VERSION);
        writeVarInt(payload, hostBytes.length);
        payload.write(hostBytes, 0, hostBytes.length);
        payload.write((port >>> 8) & 0xFF);
        payload.write(port & 0xFF);
        writeVarInt(payload, 1); // Next state = Status (1)

        byte[] body = payload.toByteArray();
        ByteArrayOutputStream framed = new ByteArrayOutputStream(5 + body.length);
        writeVarInt(framed, body.length);
        framed.write(body, 0, body.length);
        return framed.toByteArray();
    }

    public static void writeVarInt(OutputStream out, int value) {
        int v = value;
        try {
            while ((v & ~0x7F) != 0) {
                out.write((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            out.write(v);
        } catch (IOException e) {
            throw new IllegalStateException("Unexpected IOException writing VarInt to buffer", e);
        }
    }

    private record VarIntRead(int value, int bytesRead) {
    }

    /**
     * Reads a non-negative 32-bit VarInt (strictly max 5 bytes, rejecting negative values and overflow),
     * refreshing {@link Socket#setSoTimeout(int)} from {@code deadlineNanos} before every byte read.
     */
    private static VarIntRead readVarInt(Socket socket, InputStream in, long deadlineNanos) throws IOException {
        int value = 0;
        int shift = 0;
        for (int i = 0; i < 5; i++) {
            socket.setSoTimeout(requireRemainingTimeoutMs(deadlineNanos));
            int b = in.read();
            if (b == -1) {
                throw new InvalidResponseException("Unexpected EOF while reading VarInt");
            }
            if (i == 4) {
                // 5th byte: bit 7 is continuation (>5 bytes), bits 4..6 overflow 32-bit, bit 3 sets negative sign
                if ((b & 0xF8) != 0) {
                    throw new InvalidResponseException("VarInt overflow, negative value, or exceeds 5 bytes");
                }
            }
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                if (value < 0) {
                    throw new InvalidResponseException("Negative VarInt value rejected");
                }
                return new VarIntRead(value, i + 1);
            }
            shift += 7;
        }
        throw new InvalidResponseException("VarInt exceeds maximum 5 bytes");
    }

    private static void readFully(Socket socket, InputStream in, byte[] dest, long deadlineNanos) throws IOException {
        int offset = 0;
        while (offset < dest.length) {
            socket.setSoTimeout(requireRemainingTimeoutMs(deadlineNanos));
            int read = in.read(dest, offset, dest.length - offset);
            if (read == -1) {
                throw new InvalidResponseException("Unexpected EOF while reading SLP payload");
            }
            offset += read;
        }
    }

    private static void skipFully(Socket socket, InputStream in, int count, long deadlineNanos) throws IOException {
        int remaining = count;
        byte[] scratch = new byte[Math.min(remaining, 1024)];
        while (remaining > 0) {
            socket.setSoTimeout(requireRemainingTimeoutMs(deadlineNanos));
            int read = in.read(scratch, 0, Math.min(remaining, scratch.length));
            if (read == -1) {
                throw new InvalidResponseException("Unexpected EOF while draining SLP packet tail");
            }
            remaining -= read;
        }
    }

    private static long remainingMillisRaw(long deadlineNanos) {
        long diffNanos = deadlineNanos - System.nanoTime();
        if (diffNanos <= 0L) {
            return 0L;
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(diffNanos));
    }

    private static int requireRemainingTimeoutMs(long deadlineNanos) throws SocketTimeoutException {
        long rem = remainingMillisRaw(deadlineNanos);
        if (rem <= 0L) {
            throw new SocketTimeoutException("SLP query exceeded total timeout deadline");
        }
        return (int) Math.min(Integer.MAX_VALUE, rem);
    }

    private static void writeLongBigEndian(byte[] buf, int offset, long value) {
        for (int i = 0; i < 8; i++) {
            buf[offset + i] = (byte) ((value >>> (56 - i * 8)) & 0xFF);
        }
    }

    private static long readLongBigEndian(byte[] buf) {
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (buf[i] & 0xFFL);
        }
        return v;
    }

    /**
     * Resolves {@code _minecraft._tcp.<host>} SRV record via JDK JNDI DNS with bounded timeout and retry cap.
     */
    public static Optional<ResolvedTarget> resolveSrvViaJndi(String host, int timeoutMs) {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
        env.put(Context.PROVIDER_URL, "dns:");
        int initialMs = Math.max(100, Math.min(SRV_TIMEOUT_INITIAL_MS, timeoutMs));
        env.put("com.sun.jndi.dns.timeout.initial", String.valueOf(initialMs));
        env.put("com.sun.jndi.dns.timeout.retries", String.valueOf(SRV_TIMEOUT_RETRIES));

        DirContext ctx = null;
        try {
            ctx = new InitialDirContext(env);
            Attributes attrs = ctx.getAttributes("_minecraft._tcp." + host, new String[]{"SRV"});
            Attribute srvAttr = attrs.get("SRV");
            if (srvAttr == null || srvAttr.size() == 0) {
                return Optional.empty();
            }

            int bestPriority = Integer.MAX_VALUE;
            int bestWeight = Integer.MIN_VALUE;
            ResolvedTarget best = null;

            NamingEnumeration<?> all = srvAttr.getAll();
            while (all.hasMore()) {
                Object raw = all.next();
                if (raw == null) {
                    continue;
                }
                String[] parts = raw.toString().trim().split("\\s+");
                if (parts.length < 4) {
                    continue;
                }
                int priority;
                int weight;
                int port;
                try {
                    priority = Integer.parseInt(parts[0]);
                    weight = Integer.parseInt(parts[1]);
                    port = Integer.parseInt(parts[2]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (port < ServerAddressParser.MIN_PORT || port > ServerAddressParser.MAX_PORT) {
                    continue;
                }
                String target = parts[3];
                if (target.endsWith(".")) {
                    target = target.substring(0, target.length() - 1);
                }
                if (target.isEmpty()) {
                    continue;
                }
                try {
                    ServerAddressParser.ParsedServerAddress validated = ServerAddressParser.parse(target + ":" + port);
                    if (priority < bestPriority || (priority == bestPriority && weight > bestWeight)) {
                        bestPriority = priority;
                        bestWeight = weight;
                        best = new ResolvedTarget(validated.host(), validated.port());
                    }
                } catch (RuntimeException ignored) {
                    // Reject invalid or unspecified SRV targets
                }
            }
            return Optional.ofNullable(best);
        } catch (NamingException | RuntimeException e) {
            return Optional.empty();
        } finally {
            if (ctx != null) {
                try {
                    ctx.close();
                } catch (NamingException ignored) {
                }
            }
        }
    }

    private static final class InvalidResponseException extends RuntimeException {
        InvalidResponseException(String message) {
            super(message);
        }

        InvalidResponseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class ResponseTooLargeException extends RuntimeException {
        ResponseTooLargeException(String message) {
            super(message);
        }
    }
}
