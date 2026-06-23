package com.dripps.voxyserver.util;

import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

public class IdRemapper {

    public static int toVanillaBlockStateId(Mapper mapper, long mappingId) {
        int blockId = Mapper.getBlockId(mappingId);
        if (blockId == 0) return 0; // air
        BlockState state = mapper.getBlockStateFromBlockId(blockId);
        return Block.BLOCK_STATE_REGISTRY.getId(state);
    }

    public static int toVanillaBiomeId(ServerLevel level, Mapper mapper, long mappingId) {
        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        return toVanillaBiomeIdFromMapper(mapper, mappingId, biomeRegistry);
    }

    // raw biome id fallback (off-thread safe)
    public static int toVanillaBiomeIdFromMapper(Mapper mapper, long mappingId) {
        return Mapper.getBiomeId(mappingId);
    }

    public static int toVanillaBiomeIdFromMapper(Mapper mapper, long mappingId, Registry<Biome> biomeRegistry) {
        int biomeId = Mapper.getBiomeId(mappingId);
        Mapper.BiomeEntry[] entries = mapper.getBiomeEntries();
        if (biomeId >= entries.length) return 0;
        String biomeName = entries[biomeId].biome;
        if (biomeName == null) return 0;
        ResourceLocation biomeKey = new ResourceLocation(biomeName);
        Biome biome = biomeRegistry.get(biomeKey);
        if (biome == null) return 0;
        return biomeRegistry.getId(biome);
    }

    public static int getLightFromMapping(long mappingId) {
        return Mapper.getLightId(mappingId);
    }
}
