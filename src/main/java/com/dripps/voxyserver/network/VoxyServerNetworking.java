package com.dripps.voxyserver.network;

import com.dripps.voxyserver.VoxyServerChannels;
import com.dripps.voxyserver.config.VoxyServerConfig;
import com.dripps.voxyserver.server.LodStreamingService;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

/**
 * 1.20.1 compatible networking using Identifier-based channels.
 * Wire format is identical to the original VoxyServer protocol.
 */
public class VoxyServerNetworking {

    /** Reference to streaming service, set during registration */
    private static LodStreamingService streamingService;

    public static void setStreamingService(LodStreamingService service) {
        streamingService = service;
    }

    public static void register() {
        // C2S: client signals ready
        ServerPlayNetworking.registerGlobalReceiver(VoxyServerChannels.LOD_READY,
            (server, player, handler, buf, responseSender) -> {
                if (streamingService != null) {
                    server.execute(() -> streamingService.onPlayerReady(player));
                }
            });

        // C2S: client sends preferences
        ServerPlayNetworking.registerGlobalReceiver(VoxyServerChannels.LOD_PREFERENCES,
            (server, player, handler, buf, responseSender) -> {
                boolean enabled = buf.readBoolean();
                int lodStreamRadius = buf.readVarInt();
                int maxSectionsPerTick = buf.readVarInt();
                if (streamingService != null) {
                    server.execute(() -> streamingService.onPlayerPreferences(player, enabled, lodStreamRadius, maxSectionsPerTick));
                }
            });
    }

    // ===== S2C send helpers =====

    /** Send the server's capability caps to the client */
    public static void sendServerSettings(ServerPlayer player, VoxyServerConfig config) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeVarInt(config.lodStreamRadius);       // maxLodStreamRadius
            buf.writeVarInt(config.maxSectionsPerTickPerPlayer); // maxSectionsPerTick
            ServerPlayNetworking.send(player, VoxyServerChannels.LOD_SERVER_SETTINGS, buf);
        } finally {
            buf.release();
        }
    }

    /** Send pre-serialized LOD bulk data (encoded on streaming thread) */
    public static void sendPreSerialized(ServerPlayer player, byte[] data) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeVarInt(data.length);
            buf.writeBytes(data);
            ServerPlayNetworking.send(player, VoxyServerChannels.LOD_PRESERIALIZED, buf);
        } finally {
            buf.release();
        }
    }

    /** Send LOD section data directly (for single sections) */
    public static void sendLodSection(ServerPlayer player,
                                       ResourceLocation dimension,
                                       long sectionKey,
                                       int[] lutBlockStateIds,
                                       int[] lutBiomeIds,
                                       byte[] lutLight,
                                       short[] indexArray) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            writeLodSectionPayload(buf, dimension, sectionKey, lutBlockStateIds, lutBiomeIds, lutLight, indexArray);
            ServerPlayNetworking.send(player, VoxyServerChannels.LOD_SECTION, buf);
        } finally {
            buf.release();
        }
    }

    /** Send clear-cache command to client */
    public static void sendClearAll(ServerPlayer player) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeBoolean(false); // no dimension = clear all
            ServerPlayNetworking.send(player, VoxyServerChannels.LOD_CLEAR, buf);
        } finally {
            buf.release();
        }
    }

    /** Send clear-cache for one dimension */
    public static void sendClearDimension(ServerPlayer player, ResourceLocation dimension) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeBoolean(true);
            buf.writeResourceLocation(dimension);
            ServerPlayNetworking.send(player, VoxyServerChannels.LOD_CLEAR, buf);
        } finally {
            buf.release();
        }
    }

    // ===== Serialization helpers (wire format identical to original) =====

    /**
     * Encode a LOD section payload into the buffer.
     * Wire format: sectionKey (long), lutLen (varint),
     * then per LUT entry: blockStateId(varint), biomeId(varint), light(byte),
     * then indexArray length(varint), bitsPerEntry(byte), packed longs.
     */
    public static void writeLodSectionPayload(FriendlyByteBuf buf,
                                               ResourceLocation dimension,
                                               long sectionKey,
                                               int[] lutBlockStateIds,
                                               int[] lutBiomeIds,
                                               byte[] lutLight,
                                               short[] indexArray) {
        buf.writeLong(sectionKey);

        int lutLen = lutBlockStateIds.length;
        buf.writeVarInt(lutLen);
        for (int i = 0; i < lutLen; i++) {
            buf.writeVarInt(lutBlockStateIds[i]);
            buf.writeVarInt(lutBiomeIds[i]);
            buf.writeByte(lutLight[i]);
        }

        int bitsPerEntry = Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(lutLen - 1, 0)));
        int entriesPerLong = 64 / bitsPerEntry;
        int longCount = (indexArray.length + entriesPerLong - 1) / entriesPerLong;

        buf.writeVarInt(indexArray.length);
        buf.writeByte(bitsPerEntry);
        for (int li = 0; li < longCount; li++) {
            long packed = 0L;
            int base = li * entriesPerLong;
            for (int ei = 0; ei < entriesPerLong && base + ei < indexArray.length; ei++) {
                packed |= ((long) (indexArray[base + ei] & 0xFFFF)) << (ei * bitsPerEntry);
            }
            buf.writeLong(packed);
        }
    }

    /**
     * Pre-serialize a batch of LOD sections into raw bytes.
     * Called from streaming thread to avoid heavy encoding on the server tick thread.
     */
    public static byte[] preSerializeBulk(ResourceLocation dimension, java.util.List<LodSectionData> sections) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeResourceLocation(dimension);
        buf.writeVarInt(sections.size());
        for (LodSectionData s : sections) {
            writeLodSectionPayload(buf, dimension, s.sectionKey,
                s.lutBlockStateIds, s.lutBiomeIds, s.lutLight, s.indexArray);
        }
        byte[] data = new byte[buf.readableBytes()];
        buf.readBytes(data);
        buf.release();
        return data;
    }

    /** Lightweight data holder for pre-serialization */
    public static class LodSectionData {
        public final long sectionKey;
        public final int[] lutBlockStateIds;
        public final int[] lutBiomeIds;
        public final byte[] lutLight;
        public final short[] indexArray;

        public LodSectionData(long sectionKey, int[] lutBlockStateIds, int[] lutBiomeIds,
                               byte[] lutLight, short[] indexArray) {
            this.sectionKey = sectionKey;
            this.lutBlockStateIds = lutBlockStateIds;
            this.lutBiomeIds = lutBiomeIds;
            this.lutLight = lutLight;
            this.indexArray = indexArray;
        }
    }
}
