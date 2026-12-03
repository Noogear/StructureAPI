package com.aether.structure.api;

import com.aether.structure.api.model.OperationReport;
import org.bukkit.World;

import java.util.Base64;
import java.util.concurrent.CompletableFuture;

/**
 * Actionable, serializable handle returned by {@link StructureEditBuilder#apply()}.
 * Persist via {@link #toBytes()} / {@link #toBase64()} and reconstruct after a restart via
 * {@link StructureAPI#handleFromBytes(byte[])}.
 */
public interface StructureHandle {
    String worldName();
    /** Resolves the live Bukkit World (may be null if unloaded). */
    World world();
    /** Reconstructs the {@link StructureTarget} this handle represents. */
    StructureTarget target();
    /** Execution metrics from the commit that created this handle (empty if deserialized). */
    OperationReport report();
    /** Resets the exact target covered by this handle back to vanilla seed-native structures. */
    CompletableFuture<OperationReport> reset();

    /** Serializes this handle's target descriptor into a compact byte[]. */
    byte[] toBytes();

    /**
     * Serializes this handle into a Base64 string, for storage in text formats such as YAML.
     *
     * @return the Base64-encoded handle
     */
    default String toBase64() { return Base64.getEncoder().encodeToString(toBytes()); }
}
