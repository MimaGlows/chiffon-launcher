package dev.chiffon.launcher.adapter;

/**
 * Placeholder boundary for resolving and installing official Minecraft versions and mod loaders
 * (Fabric / NeoForge) via {@code HMCLCore}.
 *
 * <p><strong>Hard Boundary (SPEC Section 5.2):</strong>
 * Under multi-source concurrency, implementations must never execute
 * {@code DefaultGameRepository.refresh()} concurrently on the same repository instance;
 * repository mutations and shared pool installations must be serialized via keyed locks /
 * single-flight coordination.
 */
public interface GameInstallAdapter {
}
