package com.dripps.voxyserver.client;

import com.dripps.voxyserver.VoxyServerChannels;
import io.netty.buffer.Unpooled;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

public class ClientLodReceiver {

    public static void register() {
        // Send ready handshake when joining a server
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            ClientLodSettings.prepareForCurrentConnection();
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                ClientPlayNetworking.send(VoxyServerChannels.LOD_READY, buf);
            } finally {
                buf.release();
            }
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            ClientLodSettings.reset();
            biomeByIdCache = null; // Clear stale biome cache
        });

        // Receive server settings (caps)
        ClientPlayNetworking.registerGlobalReceiver(VoxyServerChannels.LOD_SERVER_SETTINGS,
            (client, handler, buf, responseSender) -> {
                int maxRadius = buf.readVarInt();
                int maxSections = buf.readVarInt();
                client.execute(() -> ClientLodSettings.applyServerSettings(maxRadius, maxSections));
            });

        // Receive pre-serialized LOD bulk data
        ClientPlayNetworking.registerGlobalReceiver(VoxyServerChannels.LOD_PRESERIALIZED,
            (client, handler, buf, responseSender) -> {
                int len = buf.readVarInt();
                byte[] data = new byte[len];
                buf.readBytes(data);
                client.execute(() -> handlePreSerialized(data));
            });

        // Receive clear-cache command
        ClientPlayNetworking.registerGlobalReceiver(VoxyServerChannels.LOD_CLEAR,
            (client, handler, buf, responseSender) -> {
                boolean hasDimension = buf.readBoolean();
                ResourceLocation clearDim = hasDimension ? buf.readResourceLocation() : null;
                client.execute(() -> {
                    // Clear stale biome cache to force fresh mapping lookups
                    biomeByIdCache = null;
                    if (hasDimension) {
                        VoxyserverClient.LOGGER.info("LOD clear requested for dimension {}", clearDim);
                    } else {
                        VoxyserverClient.LOGGER.info("LOD clear requested for all dimensions");
                    }
                });
            });
    }

    private static void handlePreSerialized(byte[] data) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;

        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
        try {
            ResourceLocation dimension = buf.readResourceLocation();
            int count = buf.readVarInt();
            for (int s = 0; s < count; s++) {
                handleSection(buf, dimension);
            }
        } finally {
            // Unpooled.wrappedBuffer doesn't need release
        }
    }

    private static void handleSection(FriendlyByteBuf buf, ResourceLocation dimension) {
        long sectionKey = buf.readLong();
        int lutLen = buf.readVarInt();
        int[] blockStateIds = new int[lutLen];
        int[] biomeIds = new int[lutLen];
        byte[] light = new byte[lutLen];
        for (int i = 0; i < lutLen; i++) {
            blockStateIds[i] = buf.readVarInt();
            biomeIds[i] = buf.readVarInt();
            light[i] = buf.readByte();
        }

        int indexLen = buf.readVarInt();
        int bitsPerEntry = buf.readByte() & 0xFF;
        int entriesPerLong = 64 / bitsPerEntry;
        long mask = (1L << bitsPerEntry) - 1;
        short[] indexArray = new short[indexLen];
        int idx = 0;
        while (idx < indexLen) {
            long packed = buf.readLong();
            for (int ei = 0; ei < entriesPerLong && idx < indexLen; ei++, idx++) {
                indexArray[idx] = (short) ((packed >> (ei * bitsPerEntry)) & mask);
            }
        }

        ingestSection(sectionKey, blockStateIds, biomeIds, light, indexArray);
    }

    @SuppressWarnings("removal")
    private static void ingestSection(long sectionKey,
                                       int[] blockStateIds, int[] biomeIds,
                                       byte[] light, short[] indexArray) {
        var instance = VoxyCommon.getInstance();
        if (instance == null) return;

        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;

        WorldIdentifier worldId = WorldIdentifier.of(level);
        if (worldId == null) return;

        WorldEngine engine = instance.getOrCreate(worldId);
        Mapper mapper = engine.getMapper();

        long[] remappedLut = remapLut(blockStateIds, biomeIds, light, mapper, level);

        int secX = WorldEngine.getX(sectionKey);
        int secY = WorldEngine.getY(sectionKey);
        int secZ = WorldEngine.getZ(sectionKey);

        // Split 32x32x32 world section into 8 VoxelizedSections (16x16x16 each)
        for (int oy = 0; oy < 2; oy++) {
            for (int oz = 0; oz < 2; oz++) {
                for (int ox = 0; ox < 2; ox++) {
                    VoxelizedSection vs = VoxelizedSection.createEmpty();
                    vs.setPosition(secX * 2 + ox, secY * 2 + oy, secZ * 2 + oz);

                    int nonAirCount = 0;
                    for (int vy = 0; vy < 16; vy++) {
                        for (int vz = 0; vz < 16; vz++) {
                            for (int vx = 0; vx < 16; vx++) {
                                int wsIdx = ((oy * 16 + vy) << 10) | ((oz * 16 + vz) << 5) | (ox * 16 + vx);
                                int vsIdx = (vy << 8) | (vz << 4) | vx;
                                long id = remappedLut[indexArray[wsIdx] & 0xFFFF];
                                vs.section[vsIdx] = id;
                                if (!Mapper.isAir(id)) nonAirCount++;
                            }
                        }
                    }
                    vs.lvl0NonAirCount = nonAirCount;

                    WorldConversionFactory.mipSection(vs, mapper);
                    WorldUpdater.insertUpdate(engine, vs);
                }
            }
        }
    }

    private static long[] remapLut(int[] blockStateIds, int[] biomeIds, byte[] light,
                                    Mapper mapper, ClientLevel level) {
        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        long[] remapped = new long[blockStateIds.length];

        for (int i = 0; i < blockStateIds.length; i++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(blockStateIds[i]);
            int clientBlockId = (state != null) ? mapper.getIdForBlockState(state) : 0;

            // Resolve numeric biome ID → Holder<Biome> via dynamic registry lookup
            Biome biome = getBiomeById(biomeIds[i], biomeRegistry);
            int clientBiomeId = 0;
            if (biome != null) {
                var key = biomeRegistry.getResourceKey(biome);
                if (key.isPresent()) {
                    var holder = biomeRegistry.getHolder(key.get());
                    if (holder.isPresent()) {
                        clientBiomeId = mapper.getIdForBiome(holder.get());
                    }
                }
            }

            remapped[i] = Mapper.composeMappingId(light[i], clientBlockId, clientBiomeId);
        }

        return remapped;
    }

    // Lazy cache: numeric ID → Biome, built from dynamic registry
    private static volatile Biome[] biomeByIdCache;

    @SuppressWarnings("removal")
    private static Biome getBiomeById(int id, Registry<Biome> reg) {
        Biome[] cache = biomeByIdCache;
        if (cache == null) {
            synchronized (ClientLodReceiver.class) {
                cache = biomeByIdCache;
                if (cache == null) {
                    int maxId = 0;
                    for (Biome b : reg) {
                        int bid = reg.getId(b);
                        if (bid > maxId) maxId = bid;
                    }
                    Biome[] arr = new Biome[maxId + 1];
                    for (Biome b : reg) {
                        arr[reg.getId(b)] = b;
                    }
                    biomeByIdCache = arr;
                    cache = arr;
                }
            }
        }
        if (id < 0 || id >= cache.length) return null;
        return cache[id];
    }
}
