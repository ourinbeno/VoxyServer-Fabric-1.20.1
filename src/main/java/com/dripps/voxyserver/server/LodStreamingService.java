package com.dripps.voxyserver.server;

import com.dripps.voxyserver.Voxyserver;
import com.dripps.voxyserver.network.VoxyServerNetworking;
import com.dripps.voxyserver.util.IdRemapper;
import it.unimi.dsi.fastutil.longs.Long2ShortOpenHashMap;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.biome.Biome;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class LodStreamingService {
    private static final long IDLE_SCAN_RESTART_TICKS = 100L;
    private static final long INITIAL_LOAD_GRACE_TICKS = 20L;
    private static final int INITIAL_LOAD_MIN_CHUNKS_AT_DEADLINE = 3;
    private static final int MAX_DIRTY_SECTIONS_PER_DRAIN = 64;

    private final ServerLodEngine engine;
    private final int lodStreamRadius;
    private final int maxSectionsPerTick;
    private final int sectionsPerPacket;
    private final int tickInterval;
    private final long pendingDirtyTimeoutTicks;
    private final DimensionOrdinals dimOrdinals = new DimensionOrdinals();
    private final ConcurrentHashMap<UUID, PlayerLodTracker> trackers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> sectionVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> pendingDirtySections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> initialLoadSections = new ConcurrentHashMap<>();
    private final Set<Long> loadedChunks = ConcurrentHashMap.newKeySet();
    private final Set<Long> queuedDirtySections = ConcurrentHashMap.newKeySet();
    private final AtomicReference<SnapshotBatch> pendingSnapshotBatch = new AtomicReference<>();
    private final AtomicBoolean streamWorkerScheduled = new AtomicBoolean();
    private volatile ExecutorService streamExecutor = createStreamExecutor();
    private final ExecutorService sectionLoaderPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "VoxyServer Section Loader");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    private static final long ACQUIRE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private volatile MinecraftServer server;
    private int tickCounter = 0;
    private volatile long currentTick = 0L;

    private final IdentityHashMap<Mapper, int[]> biomeIdCaches = new IdentityHashMap<>();

    private final Set<ResourceLocation> corruptedDimensions = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<ResourceLocation, Long> corruptionTimestamps = new ConcurrentHashMap<>();
    private static final long CORRUPTION_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(60);
    private volatile long lastStreamHeartbeat = System.nanoTime();
    private volatile ResourceLocation currentStreamDimension;
    private static final long STREAM_WORKER_STUCK_NANOS = TimeUnit.SECONDS.toNanos(120);

    private record SnapshotBatch(MinecraftServer server, List<PlayerSnapshot> snapshots) {}

    private static final class DimensionOrdinals {
        private final ConcurrentHashMap<ResourceLocation, Integer> dimToOrdinal = new ConcurrentHashMap<>();
        private volatile ResourceLocation[] ordinalToDim = new ResourceLocation[0];

        int getOrdinal(ResourceLocation dim) {
            Integer ord = dimToOrdinal.get(dim);
            if (ord != null) return ord;
            return register(dim);
        }

        private synchronized int register(ResourceLocation dim) {
            Integer ord = dimToOrdinal.get(dim);
            if (ord != null) return ord;
            int o = ordinalToDim.length;
            if (o >= 16) throw new IllegalStateException("too many dimensions for key encoding (max 16)");
            ResourceLocation[] newArr = Arrays.copyOf(ordinalToDim, o + 1);
            newArr[o] = dim;
            ordinalToDim = newArr;
            dimToOrdinal.put(dim, o);
            return o;
        }

        ResourceLocation getDimension(int ordinal) {
            return ordinalToDim[ordinal];
        }
    }

    private static long composeSectionKey(int dimOrdinal, long sectionKey) {
        return sectionKey | ((long)(dimOrdinal & 0xF) << 60);
    }

    private static long extractSectionKey(long compositeKey) {
        return compositeKey & 0x0FFFFFFFFFFFFFFFL;
    }

    private static int extractSectionDimOrdinal(long compositeKey) {
        return (int)(compositeKey >>> 60) & 0xF;
    }

    private static long composeChunkKey(int dimOrdinal, int chunkX, int chunkZ) {
        return ((long)(dimOrdinal & 0xFF) << 56) | ((long)(chunkX & 0x0FFFFFFF) << 28) | (chunkZ & 0x0FFFFFFFL);
    }

    public LodStreamingService(ServerLodEngine engine, com.dripps.voxyserver.config.VoxyServerConfig config) {
        this.engine = engine;
        this.lodStreamRadius = config.lodStreamRadius;
        this.maxSectionsPerTick = config.maxSectionsPerTickPerPlayer;
        this.sectionsPerPacket = config.sectionsPerPacket;
        this.tickInterval = config.tickInterval;
        this.pendingDirtyTimeoutTicks = Math.max(config.dirtyTrackingInterval * 2L, 40L);
        this.engine.setDirtySectionListener(this::onWorldSectionDirty);
    }

    public void register() {
        VoxyServerNetworking.setStreamingService(this);

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            var tracker = new PlayerLodTracker();
            trackers.put(handler.getPlayer().getUUID(), tracker);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            trackers.remove(handler.getPlayer().getUUID());
        });

        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
    }

    // Called by networking layer
    public void onPlayerReady(ServerPlayer player) {
        var tracker = trackers.get(player.getUUID());
        if (tracker != null) {
            tracker.setReady(true);
            Voxyserver.LOGGER.info("player {} is ready for LOD streaming", player.getName().getString());
            VoxyServerNetworking.sendServerSettings(player, Voxyserver.getConfig());
        }
    }

    // Called by networking layer
    public void onPlayerPreferences(ServerPlayer player, boolean enabled, int lodStreamRadius, int maxSectionsPerTick) {
        var tracker = trackers.get(player.getUUID());
        if (tracker == null) return;
        tracker.setLodEnabled(enabled);
        tracker.setPreferredRadius(lodStreamRadius);
        tracker.setPreferredMaxSections(maxSectionsPerTick);
        if (!enabled) {
            tracker.reset();
        }
        Voxyserver.LOGGER.info("player {} updated LOD preferences: enabled={}, radius={}, maxSections={}",
                player.getName().getString(), enabled, lodStreamRadius, maxSectionsPerTick);
    }

    public void markChunkPendingDirty(ResourceLocation dimension, int chunkX, int sectionY, int chunkZ) {
        long key = WorldEngine.getWorldSectionId(0, chunkX >> 1, sectionY, chunkZ >> 1);
        long blockUntilTick = currentTick + pendingDirtyTimeoutTicks;
        pendingDirtySections.put(composeSectionKey(dimOrdinals.getOrdinal(dimension), key), blockUntilTick);
    }

    public void markChunkPendingInitialLoad(ResourceLocation dimension, int chunkX, int sectionY, int chunkZ) {
        long key = WorldEngine.getWorldSectionId(0, chunkX >> 1, sectionY, chunkZ >> 1);
        long compositeKey = composeSectionKey(dimOrdinals.getOrdinal(dimension), key);
        long blockUntilTick = currentTick + pendingDirtyTimeoutTicks;
        pendingDirtySections.put(compositeKey, blockUntilTick);
        long graceUntilTick = currentTick + INITIAL_LOAD_GRACE_TICKS;
        initialLoadSections.compute(compositeKey, (ignored, currentDeadline) ->
                currentDeadline == null ? graceUntilTick : Math.max(currentDeadline, graceUntilTick));
    }

    public void clearChunkPendingDirty(ResourceLocation dimension, int chunkX, int sectionY, int chunkZ) {
        long key = WorldEngine.getWorldSectionId(0, chunkX >> 1, sectionY, chunkZ >> 1);
        long compositeKey = composeSectionKey(dimOrdinals.getOrdinal(dimension), key);
        pendingDirtySections.remove(compositeKey);
        initialLoadSections.remove(compositeKey);
    }

    public void onChunkLoadStateChanged(ResourceLocation dimension, int chunkX, int chunkZ, boolean loaded) {
        long chunkKey = composeChunkKey(dimOrdinals.getOrdinal(dimension), chunkX, chunkZ);
        if (loaded) {
            loadedChunks.add(chunkKey);
        } else {
            loadedChunks.remove(chunkKey);
        }
    }

    public void shutdown() {
        streamExecutor.shutdownNow();
        sectionLoaderPool.shutdownNow();
        try {
            streamExecutor.awaitTermination(5, TimeUnit.SECONDS);
            sectionLoaderPool.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private record PlayerSnapshot(UUID uuid, int chunkX, int chunkZ,
                                   WorldIdentifier worldId, ResourceLocation dimension,
                                   int minY, int maxY,
                                   Registry<Biome> biomeRegistry) {}

    private void onServerTick(MinecraftServer server) {
        this.server = server;
        currentTick++;
        flushReadyInitialLoadSections();
        expirePendingDirtySections();
        checkStreamWorkerHealth();

        if (++tickCounter < tickInterval) return;
        tickCounter = 0;

        List<PlayerSnapshot> snapshots = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            var tracker = trackers.get(player.getUUID());
            if (tracker == null || !tracker.isReady() || !tracker.isLodEnabled()) {
                Voxyserver.LOGGER.debug("streaming skip: tracker=null?{} ready={} enabled={}",
                    tracker == null, tracker == null ? "?" : tracker.isReady(),
                    tracker == null ? "?" : tracker.isLodEnabled());
                continue;
            }

            tracker.updatePosition(player);
            ServerLevel level = (ServerLevel) player.level();
            WorldIdentifier worldId = WorldIdentifier.of(level);
            if (worldId == null) {
                Voxyserver.LOGGER.warn("streaming: WorldIdentifier null for level {}", level.dimension().location());
                continue;
            }

            snapshots.add(new PlayerSnapshot(
                    player.getUUID(),
                    tracker.getLastChunkX(),
                    tracker.getLastChunkZ(),
                    worldId,
                    level.dimension().location(),
                    level.getMinSection() >> 1,
                    (level.getMaxSection() >> 1) + 1,
                    level.registryAccess().registryOrThrow(Registries.BIOME)
            ));
        }

        if (!snapshots.isEmpty()) {
            Voxyserver.LOGGER.info("[STREAM-TICK] snapshot batch: {} player(s), tick={}", snapshots.size(), currentTick);
            pendingSnapshotBatch.set(new SnapshotBatch(server, List.copyOf(snapshots)));
            scheduleStreamWorker();
        }
    }

    private void processSnapshots(MinecraftServer server, List<PlayerSnapshot> snapshots) {
        Voxyserver.LOGGER.info("[STREAM-WORKER] processing {} snapshot(s)", snapshots.size());
        for (PlayerSnapshot snap : snapshots) {
            lastStreamHeartbeat = System.nanoTime();
            drainQueuedDirtySections(server, MAX_DIRTY_SECTIONS_PER_DRAIN / 2);

            var tracker = trackers.get(snap.uuid);
            if (tracker == null || !tracker.isReady()) continue;

            try {
                if (com.dripps.voxyserver.util.ServerStatsTracker.INSTANCE != null) {
                    com.dripps.voxyserver.util.ServerStatsTracker.INSTANCE.markStreamed();
                }
                streamForSnapshot(server, snap, tracker);
            } catch (Exception e) {
                Voxyserver.LOGGER.error("error streaming LODs for player {}", snap.uuid, e);
            }
        }

        drainQueuedDirtySections(server, MAX_DIRTY_SECTIONS_PER_DRAIN / 2);
    }

    public void onDimensionChange(ServerPlayer player, ServerLevel newLevel) {
        var tracker = trackers.get(player.getUUID());
        if (tracker == null || !tracker.isReady()) return;

        tracker.reset();
        ResourceLocation dim = newLevel.dimension().location();
        VoxyServerNetworking.sendClearDimension(player, dim);
    }

    public void clearDimensionForReadyPlayers(ServerLevel level) {
        ResourceLocation dim = level.dimension().location();
        for (var entry : trackers.entrySet()) {
            PlayerLodTracker tracker = entry.getValue();
            if (tracker == null || !tracker.isReady()) continue;

            ServerPlayer player = level.getServer().getPlayerList().getPlayer(entry.getKey());
            if (player == null || (ServerLevel) player.level() != level) continue;

            tracker.reset();
            VoxyServerNetworking.sendClearDimension(player, dim);
        }
    }

    /** Force all players in the given level to rescan their LOD sections */
    public void forceRescanForDimension(ServerLevel level) {
        for (var entry : trackers.entrySet()) {
            PlayerLodTracker tracker = entry.getValue();
            if (tracker != null && tracker.isReady()) {
                tracker.resetScanGeometry();
            }
        }
    }

    /**
     * Start import streaming mode:
     * - Clear sent tracking so the scan can re-process sections
     * - Skip rescan timer so scan continues forward (doesn't restart from center)
     */
    public void startImportStreaming() {
        for (var entry : trackers.entrySet()) {
            PlayerLodTracker tracker = entry.getValue();
            if (tracker != null && tracker.isReady()) {
                tracker.clearSentTracking();
                tracker.skipRescanTimer();
            }
        }
    }

    /**
     * Stop import streaming mode: restore normal rescan timer
     */
    public void stopImportStreaming() {
        for (var entry : trackers.entrySet()) {
            PlayerLodTracker tracker = entry.getValue();
            if (tracker != null && tracker.isReady()) {
                tracker.restoreRescanTimer(currentTick, IDLE_SCAN_RESTART_TICKS);
            }
        }
    }

    /** Clear sent tracking for all players (allows re-processing sections) */
    public void clearSentTrackingForAll() {
        for (var entry : trackers.entrySet()) {
            PlayerLodTracker tracker = entry.getValue();
            if (tracker != null && tracker.isReady()) {
                tracker.clearSentTracking();
            }
        }
    }

    private void streamForSnapshot(MinecraftServer server, PlayerSnapshot snap, PlayerLodTracker tracker) {
        if (corruptedDimensions.contains(snap.dimension)) {
            Long corruptedAt = corruptionTimestamps.get(snap.dimension);
            if (corruptedAt != null && System.nanoTime() - corruptedAt < CORRUPTION_COOLDOWN_NANOS) {
                return;
            }
            // Cooldown expired — allow retry
            corruptedDimensions.remove(snap.dimension);
            corruptionTimestamps.remove(snap.dimension);
            Voxyserver.LOGGER.info("[STREAM] corruption cooldown expired for {}, retrying streaming", snap.dimension);
        }
        currentStreamDimension = snap.dimension;
        WorldEngine world = engine.getOrCreate(snap.worldId, snap.dimension);
        if (world == null) {
            Voxyserver.LOGGER.warn("[STREAM] WorldEngine null for {}", snap.dimension);
            return;
        }

        int playerWorldSecX = snap.chunkX >> 1;
        int playerWorldSecZ = snap.chunkZ >> 1;

        int effectiveRadius = tracker.getEffectiveRadius(lodStreamRadius);
        int effectiveMaxSections = tracker.getEffectiveMaxSections(maxSectionsPerTick);
        int radiusSections = effectiveRadius >> 1;
        Mapper mapper = world.getMapper();
        long scanTick = currentTick;
        int dimOrd = dimOrdinals.getOrdinal(snap.dimension);

        Voxyserver.LOGGER.info("[STREAM] player {}: pos=({},{}) radius={} maxSections={} radiusSections={} minY={} maxY={}",
            snap.uuid, playerWorldSecX, playerWorldSecZ, effectiveRadius, effectiveMaxSections,
            radiusSections, snap.minY, snap.maxY);

        if (!tracker.prepareScan(playerWorldSecX, playerWorldSecZ,
                radiusSections, snap.minY, snap.maxY, scanTick, IDLE_SCAN_RESTART_TICKS)) {
            Voxyserver.LOGGER.info("[STREAM] prepareScan returned false (scan exhausted or empty Y range)");
            return;
        }

        int sentThisTick = 0;
        List<VoxyServerNetworking.LodSectionData> batch = new ArrayList<>(sectionsPerPacket);
        int loopTotal = 0;
        int skipDirty = 0;
        int skipSent = 0;
        int skipNull = 0;

        for (int i = 0; i < effectiveMaxSections; i++) {
            long sectionKey = tracker.nextSectionKeyToScan(scanTick, IDLE_SCAN_RESTART_TICKS);
            if (sectionKey == PlayerLodTracker.NO_SECTION_KEY) break;
            loopTotal++;

            // During import, don't skip sections that aren't in pendingDirtySections —
            // the import bypass allows newly written sections to be picked up by the scan
            if (!importActive.get() && isSectionPendingDirty(dimOrd, sectionKey)) {
                skipDirty++;
                continue;
            }

            WorldSection section = acquireWithTimeout(world, sectionKey);
            if (section == null) {
                skipNull++;
                continue;
            }

            int version = getSectionVersion(dimOrd, sectionKey);
            if (tracker.hasSent(sectionKey, version)) {
                section.release();
                skipSent++;
                continue;
            }

            boolean sectionCorrupted = false;
            Voxyserver.LOGGER.debug("[STREAM] section key={} version={} found in storage, serializing...", sectionKey, version);
            try {
                var sectionData = serializeSectionData(section, snap.dimension, mapper, snap.biomeRegistry);
                if (sectionData != null) {
                    batch.add(sectionData);
                    sentThisTick++;
                }
            } finally {
                try {
                    section.release();
                } catch (IllegalStateException e) {
                    handleVoxyCorruption(snap.dimension, "streamForSnapshot section.release()", e);
                    sectionCorrupted = true;
                }
            }
            if (sectionCorrupted) break;

            if (batch.size() >= sectionsPerPacket) {
                byte[] preSerialized = VoxyServerNetworking.preSerializeBulk(snap.dimension, batch);
                pushPreSerializedToPlayer(server, snap.uuid, batch, preSerialized, snap.dimension, snap.biomeRegistry);
                batch.clear();
            }
        }

        Voxyserver.LOGGER.info("[STREAM] scanned {} sections: {} found, {} null, {} dirty, {} already-sent, {} serialized",
            loopTotal, sentThisTick, skipNull, skipDirty, skipSent, batch.size());

        Voxyserver.LOGGER.info("[STREAM] player {} streaming: scanned={} sent=null:{} dirty:{} sent:{} batch:{}",
                snap.uuid, loopTotal, skipNull, skipDirty, skipSent, batch.size());

        if (!batch.isEmpty()) {
            byte[] preSerialized = VoxyServerNetworking.preSerializeBulk(snap.dimension, batch);
            pushPreSerializedToPlayer(server, snap.uuid, batch, preSerialized, snap.dimension, snap.biomeRegistry);
        }
    }

    private void pushPreSerializedToPlayer(MinecraftServer server, UUID uuid,
                                            List<VoxyServerNetworking.LodSectionData> batch,
                                            byte[] preSerialized,
                                            ResourceLocation dimension,
                                            Registry<Biome> biomeRegistry) {
        var tracker = trackers.get(uuid);
        if (tracker == null) return;

        for (var sd : batch) {
            int dimOrd = dimOrdinals.getOrdinal(dimension);
            int version = getSectionVersion(dimOrd, sd.sectionKey);
            tracker.markSent(sd.sectionKey, version);
        }

        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player != null) {
                VoxyServerNetworking.sendPreSerialized(player, preSerialized);
            }
        });
    }

    private VoxyServerNetworking.LodSectionData serializeSectionData(WorldSection section,
                                                                       ResourceLocation dimension,
                                                                       Mapper mapper,
                                                                       Registry<Biome> biomeRegistry) {
        long[] data = section.copyData();
        if (data == null || data.length == 0) return null;

        Long2ShortOpenHashMap mappingToIndex = new Long2ShortOpenHashMap();
        mappingToIndex.defaultReturnValue((short) -1);

        int[] lutBlockStateIds = new int[data.length];
        int[] lutBiomeIds = new int[data.length];
        byte[] lutLight = new byte[data.length];
        short[] indexArray = new short[data.length];

        int nextLutIndex = 0;
        for (int i = 0; i < data.length; i++) {
            long mapping = data[i];
            short lutIdx = mappingToIndex.get(mapping);
            if (lutIdx < 0) {
                lutIdx = (short) nextLutIndex;
                mappingToIndex.put(mapping, lutIdx);
                lutBlockStateIds[nextLutIndex] = IdRemapper.toVanillaBlockStateId(mapper, mapping);
                lutBiomeIds[nextLutIndex] = resolveBiomeId(mapper, mapping, biomeRegistry);
                lutLight[nextLutIndex] = (byte) IdRemapper.getLightFromMapping(mapping);
                nextLutIndex++;
            }
            indexArray[i] = lutIdx;
        }

        int[] finalBlockStateIds = Arrays.copyOf(lutBlockStateIds, nextLutIndex);
        int[] finalBiomeIds = Arrays.copyOf(lutBiomeIds, nextLutIndex);
        byte[] finalLight = Arrays.copyOf(lutLight, nextLutIndex);

        return new VoxyServerNetworking.LodSectionData(section.key,
                finalBlockStateIds, finalBiomeIds, finalLight, indexArray);
    }

    private int resolveBiomeId(Mapper mapper, long mapping, Registry<Biome> biomeRegistry) {
        if (biomeRegistry == null) return IdRemapper.toVanillaBiomeIdFromMapper(mapper, mapping);
        int biomeId = Mapper.getBiomeId(mapping);
        int[] cache = biomeIdCaches.get(mapper);
        if (cache != null && biomeId < cache.length && cache[biomeId] >= 0) {
            return cache[biomeId];
        }
        int vanillaId = IdRemapper.toVanillaBiomeIdFromMapper(mapper, mapping, biomeRegistry);
        if (cache == null || biomeId >= cache.length) {
            int newLen = Math.max(biomeId + 1, cache == null ? 64 : cache.length * 2);
            int[] newCache = new int[newLen];
            Arrays.fill(newCache, -1);
            if (cache != null) System.arraycopy(cache, 0, newCache, 0, cache.length);
            cache = newCache;
            biomeIdCaches.put(mapper, cache);
        }
        cache[biomeId] = vanillaId;
        return vanillaId;
    }

    private final AtomicBoolean importActive = new AtomicBoolean(false);

    /** Mark that imports are active — dirty sections should be streamed regardless of pendingDirtySections */
    public void setImportActive(boolean active) {
        this.importActive.set(active);
    }

    public boolean isImportActive() {
        return this.importActive.get();
    }

    private void onWorldSectionDirty(ResourceLocation dimension, long sectionKey) {
        if (WorldEngine.getLevel(sectionKey) != 0) return;

        long compositeKey = composeSectionKey(dimOrdinals.getOrdinal(dimension), sectionKey);

        // During import, accept all dirty sections (not just those in pendingDirtySections)
        boolean isImportBypass = importActive.get();
        if (!isImportBypass && !pendingDirtySections.containsKey(compositeKey)) return;

        MinecraftServer currentServer = this.server;
        if (currentServer == null) return;

        Long initialLoadDeadline = initialLoadSections.get(compositeKey);
        if (initialLoadDeadline != null && !isInitialLoadReady(compositeKey, initialLoadDeadline)) return;

        // During import, register in pendingDirtySections so processDirtySection can pick it up
        if (isImportBypass) {
            pendingDirtySections.putIfAbsent(compositeKey, currentTick);
        }

        try {
            queuedDirtySections.add(compositeKey);
            scheduleStreamWorker();
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void processDirtySection(MinecraftServer server, long compositeKey) {
        if (shouldDeferInitialLoad(compositeKey)) return;

        boolean isImport = importActive.get();
        // During import, sections may be in pendingDirtySections with a short-lived entry;
        // outside import, the section MUST be in pendingDirtySections to proceed
        if (!isImport && pendingDirtySections.remove(compositeKey) == null) return;
        if (isImport) {
            pendingDirtySections.remove(compositeKey); // best-effort cleanup
        }
        initialLoadSections.remove(compositeKey);

        ResourceLocation dimension = dimOrdinals.getDimension(extractSectionDimOrdinal(compositeKey));
        long sectionKey = extractSectionKey(compositeKey);

        int version = sectionVersions.compute(compositeKey, (ignored, currentVersion) -> {
            if (currentVersion == null || currentVersion == Integer.MAX_VALUE) return 1;
            return currentVersion + 1;
        });

        ServerLevel level = findLevel(server, dimension);
        if (level == null) return;

        pushDirtySection(server, level, dimension, sectionKey, version);
    }

    private void pushDirtySection(MinecraftServer server, ServerLevel level,
                                   ResourceLocation dimension, long sectionKey, int version) {
        if (isCorrupted(dimension)) return;
        currentStreamDimension = dimension;
        WorldIdentifier worldId = WorldIdentifier.of(level);
        if (worldId == null) return;

        WorldEngine world = engine.getOrCreate(worldId, dimension);
        if (world == null) return;

        Mapper mapper = world.getMapper();
        WorldSection section = acquireWithTimeout(world, sectionKey);
        if (section == null) return;

        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        boolean sectionCorrupted = false;
        VoxyServerNetworking.LodSectionData payload;
        try {
            payload = serializeSectionData(section, dimension, mapper, biomeRegistry);
        } finally {
            try {
                section.release();
            } catch (IllegalStateException e) {
                handleVoxyCorruption(dimension, "pushDirtySection section.release()", e);
                sectionCorrupted = true;
            }
        }
        if (sectionCorrupted || payload == null) return;

        int worldSecX = WorldEngine.getX(sectionKey);
        int worldSecZ = WorldEngine.getZ(sectionKey);

        byte[] preSerialized = VoxyServerNetworking.preSerializeBulk(dimension, List.of(payload));

        for (var entry : trackers.entrySet()) {
            PlayerLodTracker tracker = entry.getValue();
            if (!tracker.isReady() || !tracker.isLodEnabled()) continue;

            int playerWorldSecX = tracker.getLastChunkX() >> 1;
            int playerWorldSecZ = tracker.getLastChunkZ() >> 1;
            int effectiveRadius = tracker.getEffectiveRadius(lodStreamRadius);
            int radiusSections = effectiveRadius >> 1;
            if (Math.abs(worldSecX - playerWorldSecX) > radiusSections
                    || Math.abs(worldSecZ - playerWorldSecZ) > radiusSections) {
                continue;
            }

            tracker.markSent(sectionKey, version);

            UUID playerId = entry.getKey();
            if (com.dripps.voxyserver.util.ServerStatsTracker.INSTANCE != null) {
                com.dripps.voxyserver.util.ServerStatsTracker.INSTANCE.markStreamed();
            }
            server.execute(() -> {
                ServerPlayer player = server.getPlayerList().getPlayer(playerId);
                if (player != null && (ServerLevel) player.level() == level) {
                    VoxyServerNetworking.sendPreSerialized(player, preSerialized);
                }
            });
        }
    }

    private boolean isSectionPendingDirty(int dimOrdinal, long sectionKey) {
        Long blockUntilTick = pendingDirtySections.get(composeSectionKey(dimOrdinal, sectionKey));
        return blockUntilTick != null && blockUntilTick > currentTick;
    }

    private int getSectionVersion(int dimOrdinal, long sectionKey) {
        return sectionVersions.getOrDefault(composeSectionKey(dimOrdinal, sectionKey), 0);
    }

    private void expirePendingDirtySections() {
        if (pendingDirtySections.isEmpty()) return;

        for (var entry : pendingDirtySections.entrySet()) {
            if (entry.getValue() > currentTick) continue;

            if (!pendingDirtySections.remove(entry.getKey(), entry.getValue())) continue;

            initialLoadSections.remove(entry.getKey());

            sectionVersions.compute(entry.getKey(), (ignored, currentVersion) -> {
                if (currentVersion == null || currentVersion == Integer.MAX_VALUE) return 1;
                return currentVersion + 1;
            });
        }
    }

    private static ServerLevel findLevel(MinecraftServer server, ResourceLocation dimension) {
        return Voxyserver.findLevel(server, dimension);
    }

    private void flushReadyInitialLoadSections() {
        if (initialLoadSections.isEmpty() || pendingDirtySections.isEmpty()) return;

        MinecraftServer currentServer = this.server;
        if (currentServer == null) return;

        for (var entry : initialLoadSections.entrySet()) {
            Long compositeKey = entry.getKey();
            long deadline = entry.getValue();
            int dimOrd = extractSectionDimOrdinal(compositeKey);
            long sectionKey = extractSectionKey(compositeKey);
            int loadedChunkCount = loadedChunkCountForSection(dimOrd, sectionKey);
            boolean readyByFootprint = loadedChunkCount == 4;
            boolean readyByDeadline = currentTick >= deadline && loadedChunkCount >= INITIAL_LOAD_MIN_CHUNKS_AT_DEADLINE;
            if (!readyByDeadline && !readyByFootprint) continue;

            if (!initialLoadSections.remove(compositeKey, deadline)) continue;

            if (pendingDirtySections.remove(compositeKey) == null) continue;

            sectionVersions.compute(compositeKey, (ignored, currentVersion) -> {
                if (currentVersion == null || currentVersion == Integer.MAX_VALUE) return 1;
                return currentVersion + 1;
            });
        }
    }

    private void scheduleStreamWorker() {
        if (!streamWorkerScheduled.compareAndSet(false, true)) return;

        try {
            streamExecutor.execute(this::runStreamWorker);
        } catch (RejectedExecutionException ignored) {
            streamWorkerScheduled.set(false);
        }
    }

    private void runStreamWorker() {
        try {
            while (true) {
                lastStreamHeartbeat = System.nanoTime();
                boolean didWork = drainQueuedDirtySections(server, MAX_DIRTY_SECTIONS_PER_DRAIN) > 0;

                SnapshotBatch snapshotBatch = pendingSnapshotBatch.getAndSet(null);
                if (snapshotBatch != null) {
                    didWork = true;
                    processSnapshots(snapshotBatch.server(), snapshotBatch.snapshots());
                }

                if (!didWork && queuedDirtySections.isEmpty() && pendingSnapshotBatch.get() == null) {
                    return;
                }
            }
        } finally {
            lastStreamHeartbeat = System.nanoTime();
            currentStreamDimension = null;
            streamWorkerScheduled.set(false);
            if (!queuedDirtySections.isEmpty() || pendingSnapshotBatch.get() != null) {
                scheduleStreamWorker();
            }
        }
    }

    private static ExecutorService createStreamExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "VoxyServer Streaming");
            t.setDaemon(true);
            return t;
        });
    }

    /** Acquire a section with a timeout to prevent blocking the streaming thread indefinitely */
    private WorldSection acquireWithTimeout(WorldEngine world, long sectionKey) {
        try {
            WorldSection section = sectionLoaderPool.submit(() -> world.acquire(sectionKey))
                    .get(1, TimeUnit.SECONDS);
            return section;
        } catch (TimeoutException e) {
            Voxyserver.LOGGER.warn("[STREAM] acquireWithTimeout TIMEOUT for section {}", sectionKey);
            return null;
        } catch (Exception e) {
            Voxyserver.LOGGER.warn("[STREAM] acquireWithTimeout EXCEPTION for section {}: {}", sectionKey, e.getMessage());
            return null;
        }
    }

    private void checkStreamWorkerHealth() {
        if (!streamWorkerScheduled.get()) {
            lastStreamHeartbeat = System.nanoTime();
            return;
        }
        long elapsed = System.nanoTime() - lastStreamHeartbeat;
        if (elapsed > STREAM_WORKER_STUCK_NANOS) {
            ResourceLocation dim = currentStreamDimension;
            if (dim != null) {
                handleVoxyCorruption(dim, "stuck stream worker (no heartbeat for "
                        + TimeUnit.NANOSECONDS.toSeconds(elapsed) + "s)", null);
            }
            Voxyserver.LOGGER.error(
                    "[VoxyServer] stream worker unresponsive for {}s, replacing executor",
                    TimeUnit.NANOSECONDS.toSeconds(elapsed));

            ExecutorService oldExecutor = streamExecutor;
            streamExecutor = createStreamExecutor();
            lastStreamHeartbeat = System.nanoTime();
            currentStreamDimension = null;
            streamWorkerScheduled.set(false);
            oldExecutor.shutdownNow();

            if (!queuedDirtySections.isEmpty() || pendingSnapshotBatch.get() != null) {
                scheduleStreamWorker();
            }
        }
    }

    private void handleVoxyCorruption(ResourceLocation dimension, String context, Exception e) {
        if (!corruptedDimensions.add(dimension)) return;
        corruptionTimestamps.put(dimension, System.nanoTime());
        if (e != null) {
            Voxyserver.LOGGER.error(
                    "[VoxyServer] Voxy state corruption ({}) for dimension '{}' — will retry in 60s",
                    context, dimension, e);
        } else {
            Voxyserver.LOGGER.error(
                    "[VoxyServer] Voxy state corruption ({}) for dimension '{}' — will retry in 60s",
                    context, dimension);
        }
    }

    private boolean isCorrupted(ResourceLocation dimension) {
        if (!corruptedDimensions.contains(dimension)) return false;
        Long corruptedAt = corruptionTimestamps.get(dimension);
        if (corruptedAt != null && System.nanoTime() - corruptedAt < CORRUPTION_COOLDOWN_NANOS) {
            return true;
        }
        corruptedDimensions.remove(dimension);
        corruptionTimestamps.remove(dimension);
        return false;
    }

    private int drainQueuedDirtySections(MinecraftServer server, int maxSections) {
        if (server == null || queuedDirtySections.isEmpty()) return 0;

        // Snapshot current entries to avoid missing concurrent additions
        // (ConcurrentHashMap iterator is weakly consistent and may skip new inserts)
        Long[] snapshot = queuedDirtySections.toArray(new Long[0]);
        int drained = 0;
        int idx = 0;
        while (idx < snapshot.length && drained < maxSections) {
            Long compositeKey = snapshot[idx++];
            if (compositeKey == null) continue;
            if (!queuedDirtySections.remove(compositeKey)) continue;
            processDirtySection(server, compositeKey);
            drained++;
        }
        return drained;
    }

    private boolean shouldDeferInitialLoad(long compositeKey) {
        Long deadline = initialLoadSections.get(compositeKey);
        if (deadline == null) return false;

        int dimOrd = extractSectionDimOrdinal(compositeKey);
        long sectionKey = extractSectionKey(compositeKey);
        int loadedChunkCount = loadedChunkCountForSection(dimOrd, sectionKey);
        return !isInitialLoadReady(deadline, loadedChunkCount);
    }

    private boolean isInitialLoadReady(long compositeKey, long deadline) {
        int dimOrd = extractSectionDimOrdinal(compositeKey);
        long sectionKey = extractSectionKey(compositeKey);
        return isInitialLoadReady(deadline, loadedChunkCountForSection(dimOrd, sectionKey));
    }

    private boolean isInitialLoadReady(long deadline, int loadedChunkCount) {
        return loadedChunkCount == 4
                || (currentTick >= deadline && loadedChunkCount >= INITIAL_LOAD_MIN_CHUNKS_AT_DEADLINE);
    }

    private int loadedChunkCountForSection(int dimOrdinal, long sectionKey) {
        int baseChunkX = WorldEngine.getX(sectionKey) << 1;
        int baseChunkZ = WorldEngine.getZ(sectionKey) << 1;
        int loaded = 0;
        if (loadedChunks.contains(composeChunkKey(dimOrdinal, baseChunkX, baseChunkZ))) loaded++;
        if (loadedChunks.contains(composeChunkKey(dimOrdinal, baseChunkX + 1, baseChunkZ))) loaded++;
        if (loadedChunks.contains(composeChunkKey(dimOrdinal, baseChunkX, baseChunkZ + 1))) loaded++;
        if (loadedChunks.contains(composeChunkKey(dimOrdinal, baseChunkX + 1, baseChunkZ + 1))) loaded++;
        return loaded;
    }
}
