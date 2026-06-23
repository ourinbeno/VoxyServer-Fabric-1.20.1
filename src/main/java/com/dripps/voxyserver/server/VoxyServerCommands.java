package com.dripps.voxyserver.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

public final class VoxyServerCommands {
    private static final Logger LOGGER = LoggerFactory.getLogger("VoxyServer-Commands");
    private VoxyServerCommands() {}

    /**
     * Register /voxyserver commands.
     * @param coordinatorSupplier supplies the WorldImportCoordinator (lazy to avoid
     *        compile-time dependency on Voxy classes that may not be loaded yet)
     */
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher,
                                 Supplier<?> coordinatorSupplier) {
        LOGGER.info("Registering /voxyserver commands...");
        dispatcher.register(
                Commands.literal("voxyserver")
                        .requires(source -> source.hasPermission(2))
                        .then(Commands.literal("import")
                                .then(Commands.literal("existing")
                                        .then(Commands.literal("all")
                                                .executes(ctx -> executeAll(ctx.getSource(), coordinatorSupplier)))
                                        .then(Commands.literal("current")
                                                .executes(ctx -> executeCurrent(ctx.getSource(), coordinatorSupplier)))
                                        .then(Commands.literal("dimension")
                                                .then(Commands.argument("dimension", StringArgumentType.greedyString())
                                                        .suggests((context, builder) -> {
                                                            List<String> dimensions = new ArrayList<>();
                                                            for (ServerLevel level : context.getSource().getServer().getAllLevels()) {
                                                                dimensions.add(level.dimension().location().toString());
                                                            }
                                                            return SharedSuggestionProvider.suggest(dimensions, builder);
                                                        })
                                                        .executes(ctx -> executeDimension(
                                                                ctx.getSource(), coordinatorSupplier,
                                                                StringArgumentType.getString(ctx, "dimension")))))
                                        .then(Commands.literal("status")
                                                .executes(ctx -> executeStatus(ctx.getSource(), coordinatorSupplier)))
                                        .then(Commands.literal("cancel")
                                                .executes(ctx -> executeCancel(ctx.getSource(), coordinatorSupplier)))))
        );
        LOGGER.info("/voxyserver commands registered successfully");
    }

    private static WorldImportCoordinator getCoordinator(Supplier<?> c) {
        Object obj = c.get();
        if (obj instanceof WorldImportCoordinator coord) return coord;
        return null;
    }

    private static int executeAll(CommandSourceStack source, Supplier<?> c) {
        WorldImportCoordinator coordinator = getCoordinator(c);
        if (coordinator == null) { source.sendFailure(Component.literal("import coordinator is not ready")); return 0; }
        return coordinator.startAll(source) ? 1 : 0;
    }

    private static int executeCurrent(CommandSourceStack source, Supplier<?> c) {
        WorldImportCoordinator coordinator = getCoordinator(c);
        if (coordinator == null) { source.sendFailure(Component.literal("import coordinator is not ready")); return 0; }
        return coordinator.startCurrent(source) ? 1 : 0;
    }

    private static int executeDimension(CommandSourceStack source, Supplier<?> c, String dimensionId) {
        WorldImportCoordinator coordinator = getCoordinator(c);
        if (coordinator == null) { source.sendFailure(Component.literal("import coordinator is not ready")); return 0; }
        ServerLevel level = findLevel(source, dimensionId);
        if (level == null) {
            source.sendFailure(Component.literal("unknown dimension: " + dimensionId));
            return 0;
        }
        return coordinator.startDimension(source, level) ? 1 : 0;
    }

    private static int executeStatus(CommandSourceStack source, Supplier<?> c) {
        WorldImportCoordinator coordinator = getCoordinator(c);
        if (coordinator == null) { source.sendFailure(Component.literal("import coordinator is not ready")); return 0; }
        source.sendSuccess(() -> Component.literal(coordinator.getStatusSummary()), false);
        return 1;
    }

    private static int executeCancel(CommandSourceStack source, Supplier<?> c) {
        WorldImportCoordinator coordinator = getCoordinator(c);
        if (coordinator == null) { source.sendFailure(Component.literal("import coordinator is not ready")); return 0; }
        return coordinator.cancel(source) ? 1 : 0;
    }

    private static ServerLevel findLevel(CommandSourceStack source, String dimensionId) {
        for (ServerLevel level : source.getServer().getAllLevels()) {
            if (level.dimension().location().toString().equals(dimensionId)) {
                return level;
            }
        }
        return null;
    }
}
