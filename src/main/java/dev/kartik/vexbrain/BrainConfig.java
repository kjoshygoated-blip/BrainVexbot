package dev.kartik.vexbrain;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Settings stored in config/vexbot-brain.json */
public class BrainConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static BrainConfig INSTANCE = new BrainConfig();

    /** Google AI Studio key. You can also use the GEMINI_API_KEY environment variable. */
    public String apiKey = "PASTE_YOUR_GOOGLE_AI_STUDIO_KEY_HERE";
    public String model = "gemini-3.5-flash-lite";

    /** Players the brain obeys. Empty = the first player who talks to the brain becomes the owner. */
    public List<String> owners = new ArrayList<>();

    /** If a chat message starts with one of these words, the brain listens. */
    public List<String> triggerWords = new ArrayList<>(List.of("bots", "bot", "vex", "vexbot", "brain"));
    /** true = send EVERY chat message of the owner to Gemini (uses a lot of API quota). */
    public boolean listenToAll = true;

    /** Names of bot players (add with /brain bot add <name>). */
    public List<String> botNames = new ArrayList<>();
    /** Treat any online player whose Java class is not the normal ServerPlayer as a bot. */
    public boolean autoDetectBots = true;

    public boolean allowAttackPlayers = true;
    public int guardRadius = 16;
    public int huntRadius = 64;

    /** Bots dig through walls that block them while hunting or gathering. */
    public boolean botsCanDig = true;
    /** After gathering, bots walk to you and hand over what they collected. */
    public boolean autoDeliver = true;
    /** How far (blocks) bots look for blocks to mine around themselves. */
    public int gatherRadius = 20;
    /** How far from you bots may wander while searching. */
    public int roamRadius = 150;
    /** Give up searching after this many ticks (2400 = 2 minutes). */
    public int searchGiveUpTicks = 2400;

    public int maxBuildCommands = 300;
    public int buildCommandsPerTick = 2;

    /** true = bots build for real (walk, place blocks, fetch materials). false = instant commands. */
    public boolean realBuilding = true;
    /** Ticks between two blocks a bot places (20 ticks = 1 second). */
    public int placeDelayTicks = 5;
    /** Biggest build (in blocks) bots will do for real. */
    public int maxBuildBlocks = 1500;
    /** How much material a bot fetches per trip when it runs out. */
    public int restockUnits = 64;
    public int historyTurns = 6;

    /** First word after /vexbot that Gemini is allowed to run. */
    public List<String> allowedVexbotCommands = new ArrayList<>(List.of(
            "spawn", "follow", "givekit", "createkit", "teamjoin", "teamleave"));

    public static BrainConfig get() {
        return INSTANCE;
    }

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("vexbot-brain.json");
    }

    public static void load() {
        Path p = path();
        try {
            if (Files.exists(p)) {
                BrainConfig c = GSON.fromJson(Files.readString(p, StandardCharsets.UTF_8), BrainConfig.class);
                if (c != null) INSTANCE = c;
            }
        } catch (Exception e) {
            VexBrainMod.LOG.error("Could not read config, using defaults", e);
        }
        INSTANCE.save();
    }

    public void save() {
        try {
            Files.createDirectories(path().getParent());
            Files.writeString(path(), GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            VexBrainMod.LOG.error("Could not save config", e);
        }
    }

    public String resolveKey() {
        if (apiKey != null && !apiKey.isBlank() && !apiKey.startsWith("PASTE")) return apiKey.trim();
        String e = System.getenv("GEMINI_API_KEY");
        if (e != null && !e.isBlank()) return e.trim();
        e = System.getenv("GOOGLE_API_KEY");
        if (e != null && !e.isBlank()) return e.trim();
        return null;
    }

    public boolean isOwner(String name) {
        for (String o : owners) if (o.equalsIgnoreCase(name)) return true;
        return false;
    }

    /** True if name is an owner. If there is no owner yet, this player becomes the owner. */
    public boolean isOwnerOrClaim(String name) {
        if (owners.isEmpty()) {
            owners.add(name);
            save();
            return true;
        }
        return isOwner(name);
    }

    public String primaryOwner() {
        return owners.isEmpty() ? null : owners.get(0);
    }
}
