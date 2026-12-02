package com.aether.structure.api.spi;

import com.aether.structure.api.model.StructureScope;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.util.concurrent.CompletableFuture;

/**
 * Optional block/schematic SPI (e.g., FAWE on Paper or native chunk writer on Folia).
 *
 * <p>Structure metadata and block data are separate concerns: the engine always commits the
 * structure NBT, then hands the same scope to this backend so a custom implementation can place
 * or clear the actual blocks. When nothing is registered, {@link NoOpBlockBackend} is used.</p>
 */
public interface BlockMutationBackend {

    /**
     * Applies blocks belonging to a structure to every chunk in the scope.
     *
     * @param world                  target world
     * @param scope                  chunks and bounds to fill
     * @param targetStructureOrNull  structure whose blocks should be pasted, or {@code null} to
     *                               clear blocks instead
     * @return a future completing when the block work is done
     */
    CompletableFuture<Void> applyBlocks(World world, StructureScope scope, NamespacedKey targetStructureOrNull);

    /**
     * Restores the blocks of every chunk in the scope to their vanilla state.
     *
     * @param world target world
     * @param scope chunks and bounds to restore
     * @return a future completing when the restore is done
     */
    CompletableFuture<Void> restoreBlocks(World world, StructureScope scope);
}
