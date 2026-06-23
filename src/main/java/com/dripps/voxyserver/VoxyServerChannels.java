package com.dripps.voxyserver;

import net.minecraft.resources.ResourceLocation;

/**
 * Shared channel identifiers for the VoxyServer networking protocol.
 * Used by both server-side (VoxyServerNetworking) and client-side (ClientLodReceiver).
 */
public final class VoxyServerChannels {
    private VoxyServerChannels() {}

    public static final ResourceLocation LOD_READY          = id("lod_ready");
    public static final ResourceLocation LOD_PREFERENCES    = id("lod_preferences");
    public static final ResourceLocation LOD_SERVER_SETTINGS = id("lod_server_settings");
    public static final ResourceLocation LOD_SECTION        = id("lod_section");
    public static final ResourceLocation LOD_BULK           = id("lod_bulk");
    public static final ResourceLocation LOD_PRESERIALIZED  = id("lod_preserialized");
    public static final ResourceLocation LOD_CLEAR          = id("lod_clear");

    private static ResourceLocation id(String path) {
        return new ResourceLocation("voxyserver", path);
    }
}
