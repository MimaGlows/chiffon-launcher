package dev.chiffon.launcher.launch;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Utility for redacting sensitive Minecraft/Microsoft authentication secrets from
 * command-line argument lists, log messages, and exception messages.
 *
 * <p>Covers {@code --accessToken}, {@code access_token}, {@code refresh_token}, {@code code},
 * {@code code_verifier}, {@code device_code}, {@code RpsTicket}, {@code identityToken},
 * {@code Authorization: Bearer ...}, and {@code XBL3.0 x=...} tokens.
 */
public final class LaunchLogRedactor {
    public static final String REDACTED = "[REDACTED]";

    private static final Pattern ACCESS_TOKEN_FLAG_PATTERN =
            Pattern.compile("(--accessToken(?:=|\\s+)|--access-token(?:=|\\s+))([^\\s\"']+)");
    private static final Pattern JSON_SECRET_FIELD_PATTERN =
            Pattern.compile(
                    "(\"(?:access_token|refresh_token|code|code_verifier|device_code|RpsTicket|identityToken)\"\\s*:\\s*\")([^\"]*)(\")"
            );
    private static final Pattern KV_SECRET_PATTERN =
            Pattern.compile(
                    "(\\b(?:access_token|refresh_token|code|code_verifier|device_code|RpsTicket|identityToken)=)([^&\\s,;\"'}\\]\\)]+)"
            );
    private static final Pattern BEARER_AUTH_PATTERN =
            Pattern.compile("(?i)(\\bAuthorization\\s*:\\s*Bearer\\s+)([^\\s,;\"'}\\]\\)]+)");
    private static final Pattern XBL3_TOKEN_PATTERN =
            Pattern.compile("(XBL3\\.0\\s+x=)([^\\s,;\"'}\\]\\)]+)");

    private LaunchLogRedactor() {
    }

    /**
     * Returns a copy of {@code args} with any {@code --accessToken} value (both separate-element
     * {@code ["--accessToken", "<value>"]} and inline {@code "--accessToken=<value>"}) and any
     * occurrence of {@code knownAccessToken} replaced by {@value #REDACTED}.
     */
    public static List<String> redactArgs(List<String> args, String knownAccessToken) {
        if (args == null || args.isEmpty()) {
            return List.of();
        }
        List<String> sanitized = new ArrayList<>(args.size());
        boolean redactNext = false;
        for (String arg : args) {
            if (redactNext) {
                sanitized.add(REDACTED);
                redactNext = false;
                continue;
            }
            if (arg == null) {
                sanitized.add(null);
                continue;
            }
            if ("--accessToken".equals(arg) || "--access-token".equals(arg)) {
                sanitized.add(arg);
                redactNext = true;
            } else if (arg.startsWith("--accessToken=")) {
                sanitized.add("--accessToken=" + REDACTED);
            } else if (arg.startsWith("--access-token=")) {
                sanitized.add("--access-token=" + REDACTED);
            } else {
                sanitized.add(redactText(arg, knownAccessToken));
            }
        }
        return List.copyOf(sanitized);
    }

    /**
     * Redacts sensitive authentication fields, bearer headers, flags, and any literal occurrences
     * of {@code knownSecrets}.
     */
    public static String redactText(String text, String... knownSecrets) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        if (knownSecrets != null) {
            for (String secret : knownSecrets) {
                if (secret != null && !secret.isBlank()) {
                    result = result.replace(secret, REDACTED);
                }
            }
        }
        String quotedRedacted = Matcher.quoteReplacement(REDACTED);
        result = ACCESS_TOKEN_FLAG_PATTERN.matcher(result)
                .replaceAll("$1" + quotedRedacted);
        result = JSON_SECRET_FIELD_PATTERN.matcher(result)
                .replaceAll("$1" + quotedRedacted + "$3");
        result = KV_SECRET_PATTERN.matcher(result)
                .replaceAll("$1" + quotedRedacted);
        result = BEARER_AUTH_PATTERN.matcher(result)
                .replaceAll("$1" + quotedRedacted);
        result = XBL3_TOKEN_PATTERN.matcher(result)
                .replaceAll("$1" + quotedRedacted);
        return result;
    }

    /**
     * Extracts and redacts the message from {@code throwable} (falling back to simple class name),
     * masking any known secret literals as well as common token patterns.
     */
    public static String redactThrowableMessage(Throwable throwable, String... knownSecrets) {
        if (throwable == null) {
            return "";
        }
        String msg = throwable.getMessage();
        if (msg == null || msg.isBlank()) {
            return throwable.getClass().getSimpleName();
        }
        return redactText(msg, knownSecrets);
    }
}
