package dev.chiffon.launcher.adapter;

import org.jackhuang.hmcl.auth.AuthInfo;

/**
 * Placeholder boundary for official Microsoft OAuth 2.0 authentication.
 *
 * <p><strong>Hard Boundary (SPEC Section 5.2):</strong>
 * Implementations must use pure Java {@link java.net.http.HttpClient} directly for
 * Microsoft -&gt; Xbox Live -&gt; XSTS -&gt; Minecraft Services exchanges, must never reference
 * {@code org.jackhuang.hmcl.auth.microsoft.MicrosoftAccount} or other JavaFX-bound HMCL
 * account classes, must never persist tokens to disk, and only supply an immutable
 * {@link AuthInfo} value object to the game launcher.
 */
public interface AuthProviderAdapter {
}
