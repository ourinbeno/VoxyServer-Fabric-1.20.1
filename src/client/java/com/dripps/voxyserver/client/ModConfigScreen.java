package com.dripps.voxyserver.client;

import com.dripps.voxyserver.Voxyserver;
import com.dripps.voxyserver.config.VoxyServerConfig;
import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class ModConfigScreen {

    public static Screen create(Screen parent) {
        VoxyServerConfig config = Voxyserver.getConfig();

        // Snapshot current values
        final int[] lodStreamRadius = {config.lodStreamRadius};
        final int[] maxSectionsPerTick = {config.maxSectionsPerTickPerPlayer};
        final int[] sectionsPerPacket = {config.sectionsPerPacket};
        final boolean[] generateOnChunkLoad = {config.generateOnChunkLoad};
        final int[] tickInterval = {config.tickInterval};
        final int[] workerThreads = {config.workerThreads};
        final boolean[] dirtyTrackingEnabled = {config.dirtyTrackingEnabled};
        final int[] dirtyTrackingInterval = {config.dirtyTrackingInterval};
        final boolean[] debugTrackingEnabled = {config.debugTrackingEnabled};
        final int[] debugTrackingInterval = {config.debugTrackingInterval};
        final boolean[] importProgressToChat = {config.importProgressToChat};

        ConfigBuilder builder = ConfigBuilder.create()
                .setParentScreen(parent)
                .setTitle(Component.translatable("text.voxyserver.config.title"))
                .setSavingRunnable(() -> {
                    config.lodStreamRadius = lodStreamRadius[0];
                    config.maxSectionsPerTickPerPlayer = maxSectionsPerTick[0];
                    config.sectionsPerPacket = sectionsPerPacket[0];
                    config.generateOnChunkLoad = generateOnChunkLoad[0];
                    config.tickInterval = tickInterval[0];
                    config.workerThreads = workerThreads[0];
                    config.dirtyTrackingEnabled = dirtyTrackingEnabled[0];
                    config.dirtyTrackingInterval = dirtyTrackingInterval[0];
                    config.debugTrackingEnabled = debugTrackingEnabled[0];
                    config.debugTrackingInterval = debugTrackingInterval[0];
                    config.importProgressToChat = importProgressToChat[0];
                    config.save();
                });

        ConfigEntryBuilder entry = builder.entryBuilder();

        // --- Streaming category ---
        ConfigCategory streaming = builder.getOrCreateCategory(
                Component.translatable("text.voxyserver.config.category.streaming"));

        streaming.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.lodStreamRadius"), lodStreamRadius[0])
                .setDefaultValue(256)
                .setMin(32).setMax(1024)
                .setTooltip(Component.translatable("text.voxyserver.config.lodStreamRadius.tooltip"))
                .setSaveConsumer(v -> lodStreamRadius[0] = v)
                .build());

        streaming.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.maxSectionsPerTick"), maxSectionsPerTick[0])
                .setDefaultValue(100)
                .setMin(10).setMax(500)
                .setTooltip(Component.translatable("text.voxyserver.config.maxSectionsPerTick.tooltip"))
                .setSaveConsumer(v -> maxSectionsPerTick[0] = v)
                .build());

        streaming.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.sectionsPerPacket"), sectionsPerPacket[0])
                .setDefaultValue(50)
                .setMin(5).setMax(200)
                .setTooltip(Component.translatable("text.voxyserver.config.sectionsPerPacket.tooltip"))
                .setSaveConsumer(v -> sectionsPerPacket[0] = v)
                .build());

        streaming.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.tickInterval"), tickInterval[0])
                .setDefaultValue(5)
                .setMin(1).setMax(20)
                .setTooltip(Component.translatable("text.voxyserver.config.tickInterval.tooltip"))
                .setSaveConsumer(v -> tickInterval[0] = v)
                .build());

        // --- Engine category ---
        ConfigCategory engine = builder.getOrCreateCategory(
                Component.translatable("text.voxyserver.config.category.engine"));

        engine.addEntry(entry.startBooleanToggle(
                        Component.translatable("text.voxyserver.config.generateOnChunkLoad"), generateOnChunkLoad[0])
                .setDefaultValue(true)
                .setTooltip(Component.translatable("text.voxyserver.config.generateOnChunkLoad.tooltip"))
                .setSaveConsumer(v -> generateOnChunkLoad[0] = v)
                .build());

        engine.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.workerThreads"), workerThreads[0])
                .setDefaultValue(3)
                .setMin(1).setMax(8)
                .setTooltip(Component.translatable("text.voxyserver.config.workerThreads.tooltip"))
                .setSaveConsumer(v -> workerThreads[0] = v)
                .build());

        engine.addEntry(entry.startBooleanToggle(
                        Component.translatable("text.voxyserver.config.dirtyTrackingEnabled"), dirtyTrackingEnabled[0])
                .setDefaultValue(true)
                .setTooltip(Component.translatable("text.voxyserver.config.dirtyTrackingEnabled.tooltip"))
                .setSaveConsumer(v -> dirtyTrackingEnabled[0] = v)
                .build());

        engine.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.dirtyTrackingInterval"), dirtyTrackingInterval[0])
                .setDefaultValue(40)
                .setMin(5).setMax(200)
                .setTooltip(Component.translatable("text.voxyserver.config.dirtyTrackingInterval.tooltip"))
                .setSaveConsumer(v -> dirtyTrackingInterval[0] = v)
                .build());

        // --- Import category ---
        ConfigCategory importCat = builder.getOrCreateCategory(
                Component.translatable("text.voxyserver.config.category.import_"));

        importCat.addEntry(entry.startBooleanToggle(
                        Component.translatable("text.voxyserver.config.importProgressToChat"), importProgressToChat[0])
                .setDefaultValue(true)
                .setTooltip(Component.translatable("text.voxyserver.config.importProgressToChat.tooltip"))
                .setSaveConsumer(v -> importProgressToChat[0] = v)
                .build());

        // --- Debug category ---
        ConfigCategory debug = builder.getOrCreateCategory(
                Component.translatable("text.voxyserver.config.category.debug"));

        debug.addEntry(entry.startBooleanToggle(
                        Component.translatable("text.voxyserver.config.debugTrackingEnabled"), debugTrackingEnabled[0])
                .setDefaultValue(false)
                .setTooltip(Component.translatable("text.voxyserver.config.debugTrackingEnabled.tooltip"))
                .setSaveConsumer(v -> debugTrackingEnabled[0] = v)
                .build());

        debug.addEntry(entry.startIntField(
                        Component.translatable("text.voxyserver.config.debugTrackingInterval"), debugTrackingInterval[0])
                .setDefaultValue(200)
                .setMin(20).setMax(1000)
                .setTooltip(Component.translatable("text.voxyserver.config.debugTrackingInterval.tooltip"))
                .setSaveConsumer(v -> debugTrackingInterval[0] = v)
                .build());

        return builder.build();
    }
}
