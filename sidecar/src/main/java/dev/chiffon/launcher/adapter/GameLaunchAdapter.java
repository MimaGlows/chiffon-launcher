package dev.chiffon.launcher.adapter;

/**
 * Placeholder boundary for assembling launch arguments and spawning detached Minecraft processes
 * via {@code HMCLCore}.
 *
 * <p><strong>Hard Boundary (SPEC Section 5.2):</strong>
 * Implementations are strictly prohibited from using HMCL's {@code QuickPlayOption}.
 * For Minecraft 1.20+, the adapter must construct and append {@code --quickPlayMultiplayer}
 * arguments directly.
 */
public interface GameLaunchAdapter {
}
