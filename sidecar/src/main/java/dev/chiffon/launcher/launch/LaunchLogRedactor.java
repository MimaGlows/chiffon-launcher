package dev.chiffon.launcher.launch;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Utility for redacting sensitive Minecraft/Microsoft {@code access_token} values from
 * command-line argument lists, log messages, and exception messages.
 */
public final class LaunchLogRedactor {
    public static final String REDACTED = "[REDACTED]";

    private static final Pattern ACCESS_TOKEN_FLAG_PATTERN =
            Pattern.compile("(--accessToken(?:=|\\s+))([^\\s\"']+)");
    private static final Pattern JSON_ACCESS_TOKEN_PATTERN =
            Pattern.compile("(\"access_token\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern KV_ACCESS_TOKEN_PATTERN =
            Pattern.compile("(\\baccess_token=)([^\\s,;\"'}\\]\\)]+)");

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
     * Redacts {@code --accessToken} values, JSON {@code "access_token"} fields, key-value
     * {@code access_token=} tokens, and any literal occurrence of {@code knownAccessToken}.
     */
    public static String redactText(String text, String knownAccessToken) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        if (knownAccessToken != null && !knownAccessToken.isBlank()) {
            result = result.replace(knownAccessToken, REDACTED);
        }
        result = ACCESS_TOKEN_FLAG_PATTERN.matcher(result)
                .replaceAll("$1" + Matcher.quoteReplacement(REDACTED));
        result = JSON_ACCESS_TOKEN_PATTERN.matcher(result)
                .replaceAll("$1" + Matcher.quoteReplacement(REDACTED) + "$3");
        result = KV_ACCESS_TOKEN_PATTERN.matcher(result)
                .replaceAll("$1" + Matcher.quoteReplacement(REDACTED));
        return result;
    }

    /**
     * Extracts and redacts the message from {@code throwable} (falling back to simple class name).
     */
    public static String redactThrowableMessage(Throwable throwable, String knownAccessToken) {
        if (throwable == null) {
            return "";
        }
        String msg = throwable.getMessage();
        if (msg == null || msg.isBlank()) {
            return throwable.getClass().getSimpleName();
        }
        return redactText(msg, knownAccessToken);
    }
}
