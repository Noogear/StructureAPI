package com.aether.structure.api;

import com.aether.structure.api.model.OperationReport;
import org.bukkit.World;

import java.util.Base64;
import java.util.concurrent.CompletableFuture;

/**
 * Actionable, serializable handle returned by {@link StructureEditBuilder#apply()}.
 *
 * <p>Persist via {@link #toBytes()} / {@link #toBase64()} and reconstruct after a restart via
 * {@link StructureAPI#handleFromBytes(byte[])}. A handle only stores its target descriptor, so it
 * stays valid across restarts as long as the world still exists.</p>
 */
public interface StructureHandle {

    /**
     * Name of the world this handle targets.
     *
     * @return the world name recorded at commit time
     */
    String worldName();

    /**
     * Resolves the live Bukkit World.
     *
     * @return the live world, or {@code null} if it is not currently loaded
     */
    World world();

    /**
     * Reconstructs the {@link StructureTarget} this handle represents.
     *
     * @return a target covering the same scope as the original commit
     * @throws IllegalStateException if the target's world is not loaded
     */
    StructureTarget target();

    /**
     * Execution metrics from the commit that created this handle.
     *
     * @return the recorded metrics, or an empty report when this handle was deserialized
     */
    OperationReport report();

    /**
     * Resets the exact target covered by this handle back to vanilla seed-native structures.
     *
     * @return a future completing with per-batch metrics
     */
    CompletableFuture<OperationReport> reset();

    /**
     * Serializes this handle's target descriptor into a compact byte array.
     *
     * @return the serialized handle
     */
    byte[] toBytes();

    /**
     * Serializes this handle into a Base64 string, for storage in text formats such as YAML.
     *
     * @return the Base64-encoded handle
     */
    default String toBase64() { return Base64.getEncoder().encodeToString(toBytes()); }
}
