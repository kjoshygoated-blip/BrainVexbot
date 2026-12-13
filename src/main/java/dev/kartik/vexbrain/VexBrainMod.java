package dev.kartik.vexbrain;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class VexBrainMod implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("VexBrain");
    public static volatile MinecraftServer server;
    public static final BotManager BOTS = new BotManager();
    public static final BrainController BRAIN = new BrainController();

    @Override
    public void onInitialize() {
        BrainConfig.load();

        ServerLifecycleEvents.SERVER_STARTED.register(s -> server = s);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
            server = null;
            BOTS.clear();
        });
        ServerTickEvents.END_SERVER_TICK.register(BOTS::tick);

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            String text = message.signedContent();
            if (BRAIN.shouldHandle(sender, text)) BRAIN.handle(sender, text);
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> registerCommands(dispatcher));
        LOG.info("VexBot Brain loaded. Say \"bots ...\" in chat once your API key is set.");
    }

    // ------------------------------------------------------------------ /brain commands

    private static boolean authorized(CommandSourceStack src) {
        ServerPlayer p = src.getPlayer();
        if (p == null) return true; // console
        if (BrainConfig.get().isOwnerOrClaim(p.getName().getString())) return true;
        src.sendFailure(Component.literal("Only the brain owner can use this."));
        return false;
    }

    private static void reply(CommandSourceStack src, String msg) {
        src.sendSuccess(() -> Component.literal("[Brain] " + msg), false);
    }

    private static void registerCommands(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("brain")
                .then(Commands.literal("key")
                        .then(Commands.argument("apikey", StringArgumentType.greedyString()).executes(c -> {
                            if (!authorized(c.getSource())) return 0;
                            BrainConfig cfg = BrainConfig.get();
                            cfg.apiKey = StringArgumentType.getString(c, "apikey").trim();
                            cfg.save();
                            reply(c.getSource(), "API key saved.");
                            return 1;
                        })))
                .then(Commands.literal("model")
                        .then(Commands.argument("name", StringArgumentType.word()).executes(c -> {
                            if (!authorized(c.getSource())) return 0;
                            BrainConfig cfg = BrainConfig.get();
                            cfg.model = StringArgumentType.getString(c, "name");
                            cfg.save();
                            reply(c.getSource(), "Model set to " + cfg.model);
                            return 1;
                        })))
                .then(Commands.literal("owner")
                        .then(Commands.argument("name", StringArgumentType.word()).executes(c -> {
                            if (!authorized(c.getSource())) return 0;
                            BrainConfig cfg = BrainConfig.get();
                            String n = StringArgumentType.getString(c, "name");
                            if (!cfg.isOwner(n)) cfg.owners.add(n);
                            cfg.save();
                            reply(c.getSource(), n + " is now a brain owner.");
                            return 1;
                        })))
                .then(Commands.literal("listenall")
                        .then(Commands.argument("on", BoolArgumentType.bool()).executes(c -> {
                            if (!authorized(c.getSource())) return 0;
                            BrainConfig cfg = BrainConfig.get();
                            cfg.listenToAll = BoolArgumentType.getBool(c, "on");
                            cfg.save();
                            reply(c.getSource(), cfg.listenToAll
                                    ? "Listening to every chat message you send."
                                    : "Only listening when you start with: " + String.join(", ", cfg.triggerWords));
                            return 1;
                        })))
                .then(Commands.literal("bots").executes(c -> {
                    if (!authorized(c.getSource())) return 0;
                    MinecraftServer s = c.getSource().getServer();
                    BrainConfig cfg = BrainConfig.get();
                    var bots = BOTS.findBots(s);
                    reply(c.getSource(), "Bots: " + (bots.isEmpty() ? "none found" :
                            bots.stream().map(b -> b.getName().getString() + " [" + BOTS.describe(b.getName().getString()) + "]")
                                    .collect(java.util.stream.Collectors.joining(", "))));
                    StringBuilder all = new StringBuilder();
                    for (ServerPlayer p : s.getPlayerList().getPlayers()) {
                        if (all.length() > 0) all.append(", ");
                        all.append(p.getName().getString()).append(" (").append(p.getClass().getSimpleName()).append(")");
                    }
                    reply(c.getSource(), "All online players: " + all);
                    reply(c.getSource(), "If your VexBot bot is not in the first list, run /brain bot add <name>.");
                    return 1;
                }))
                .then(Commands.literal("bot")
                        .then(Commands.literal("add")
                                .then(Commands.argument("name", StringArgumentType.word()).executes(c -> {
                                    if (!authorized(c.getSource())) return 0;
                                    BrainConfig cfg = BrainConfig.get();
                                    String n = StringArgumentType.getString(c, "name");
                                    if (cfg.botNames.stream().noneMatch(n::equalsIgnoreCase)) cfg.botNames.add(n);
                                    cfg.save();
                                    reply(c.getSource(), n + " is now controlled by the brain.");
                                    return 1;
                                })))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("name", StringArgumentType.word()).executes(c -> {
                                    if (!authorized(c.getSource())) return 0;
                                    BrainConfig cfg = BrainConfig.get();
                                    String n = StringArgumentType.getString(c, "name");
                                    cfg.botNames.removeIf(n::equalsIgnoreCase);
                                    cfg.save();
                                    reply(c.getSource(), n + " removed.");
                                    return 1;
                                }))))
                .then(Commands.literal("stop").executes(c -> {
                    if (!authorized(c.getSource())) return 0;
                    BOTS.stopAll();
                    reply(c.getSource(), "All bots stopped.");
                    return 1;
                }))
                .then(Commands.literal("reload").executes(c -> {
                    if (!authorized(c.getSource())) return 0;
                    BrainConfig.load();
                    reply(c.getSource(), "Config reloaded.");
                    return 1;
                }))
                .then(Commands.literal("ask")
                        .then(Commands.argument("message", StringArgumentType.greedyString()).executes(c -> {
                            if (!authorized(c.getSource())) return 0;
                            ServerPlayer p = c.getSource().getPlayer();
                            if (p == null) {
                                c.getSource().sendFailure(Component.literal("Run this as a player."));
                                return 0;
                            }
                            BRAIN.handle(p, StringArgumentType.getString(c, "message"));
                            return 1;
                        })))
        );
    }
}
