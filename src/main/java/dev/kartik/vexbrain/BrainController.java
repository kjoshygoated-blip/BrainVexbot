package dev.kartik.vexbrain;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Chat message -> Gemini -> JSON actions -> bots. */
public class BrainController {
    private static final Pattern BLOCK_ID = Pattern.compile("^[a-z0-9_.\\-]+(:[a-z0-9_./\\-]+)?(\\[[a-z0-9_=,]+\\])?$");
    private static final Pattern SAFE_ARGS = Pattern.compile("^[A-Za-z0-9_ .\\-]{0,80}$");
    private static final Set<String> BANNED_BLOCKS = Set.of("command_block", "structure_block", "jigsaw", "structure_void");

    private static final String SYSTEM = """
            You are the BRAIN that controls Minecraft PvP bots ("VexBots") for one player, the OWNER.
            The owner talks to you in chat. Understand what they want and answer ONLY with one JSON object, no markdown:

            {
              "say": "short friendly reply from the bots, max 160 characters, or empty",
              "actions": [ ...zero or more actions... ]
            }

            Every action has "do" and (for bot actions) "bots": ["all"] or a list of bot names from the BOTS list.
            Actions:
            - {"do":"follow","bots":["all"]}                         bots walk with the owner
            - {"do":"guard","bots":["all"]}                          protect the owner: stay close, kill hostile mobs and anything that hurts the owner
            - {"do":"hunt","bots":["all"],"target":"zombie"}         bots WALK AROUND and search far and wide for that mob and kill it. "target" = part of an entity name (zombie, creeper, cow, pig...). Leave target empty for any hostile mob
            - {"do":"gather","bots":["all"],"resource":"wood","amount":32}   bots go and mine/chop that resource themselves (wood = tree logs, stone, coal, iron, gold, diamond, copper, redstone, lapis, emerald, sand, gravel, dirt, or any block name like obsidian). They give the items to the owner when finished
            - {"do":"deliver","bots":["all"]}                        bring everything they collected to the owner right now
            - {"do":"attack_player","bots":["all"],"target":"PlayerName"}   fight that online player (never the owner)
            - {"do":"goto","bots":["all"],"x":0,"y":64,"z":0}        walk to coordinates
            - {"do":"stop","bots":["all"]}                           stand still
            - {"do":"vexbot","command":"spawn"}                      run the command "/vexbot <command>" for the owner. Allowed first words: %ALLOWED%
            - {"do":"build","name":"small house","distance":8,"bots":["all"],"ops":[ ... ]}   the bots build it FOR REAL like players: they walk to the spot, place the blocks one by one and, when they run out, they go and chop wood / mine stone themselves to get more. Add "instant":true ONLY if the owner asks to build it instantly / with commands

            Build rules:
            - Build ops are relative to an ORIGIN that is "distance" blocks in front of the owner, at the owner's feet level.
              dx = east(+)/west(-), dy = up(+), dz = south(+)/north(-). dy=-1 is the ground layer, dy=0 is where the owner stands.
            - Center the build on the origin. Keep dx and dz between -10 and 10, dy between -3 and 20.
            - ops are either {"op":"fill","from":[dx,dy,dz],"to":[dx,dy,dz],"block":"minecraft:oak_planks","mode":"hollow"}
              ("mode" is optional: "hollow" makes a box with an empty inside, "outline" keeps only the shell edges without clearing)
              or {"op":"set","at":[dx,dy,dz],"block":"minecraft:oak_door[half=lower,facing=south]"}.
            - Use real block ids with the minecraft: prefix. Use minecraft:air to carve out windows and doors.
            - Order: floor, walls, roof, then details. Maximum 120 ops. Never use command blocks.
            - Bots can only collect: wood (oak/spruce/birch... planks, doors, fences, logs), stone (cobblestone, stone bricks, stone), sand (also used for glass), dirt, gravel. Prefer those blocks (oak_planks, cobblestone, glass_pane, oak_door) so the bots can get the materials themselves. Other blocks (torches, beds, wool...) are placed for free.

            Rules:
            - If the owner is just chatting, reply with "say" and an empty actions list.
            - Prefer a few simple actions. If no bots exist (BOTS: none) and the owner wants bots, use the vexbot "spawn" action and say so.
            - "get me 20 wood" / "chop trees" = gather wood. "mine iron" = gather iron (amount 16 if not said). "get stone" = gather stone.
            - "kill that guy" / "kill him": look at OWNER IS LOOKING AT. If it is a player use attack_player with that name. If it is a mob use hunt with that mob type. Bots really walk to the target, never wait for it.
            - If the owner talks to everyone ("you guys"), use "bots":["all"]. If a bot is named, only use that bot.
            - "protect me" / "guard me" = guard. "kill the zombies" = hunt with target. "come here" / "follow me" = follow. "stay" / "stop" = stop.
            - Never invent bot names. Only use names from the BOTS list.
            - Output valid JSON only.
            """;

    private final Map<String, Deque<GeminiClient.Turn>> history = new ConcurrentHashMap<>();
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    // ------------------------------------------------------------------ chat filter

    public boolean shouldHandle(ServerPlayer sender, String text) {
        BrainConfig cfg = BrainConfig.get();
        String name = sender.getName().getString();
        if (text == null || text.isBlank()) return false;
        if (!cfg.owners.isEmpty() && !cfg.isOwner(name)) return false;

        String t = text.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith("@")) t = t.substring(1);

        boolean addressed = cfg.listenToAll || startsWithTrigger(t, cfg) || mentionsBot(t);
        if (!addressed) return false;
        return cfg.isOwnerOrClaim(name);
    }

    private boolean startsWithTrigger(String t, BrainConfig cfg) {
        for (String w : cfg.triggerWords) {
            String lw = w.toLowerCase(Locale.ROOT);
            if (t.equals(lw)) return true;
            if (t.startsWith(lw) && t.length() > lw.length() && !Character.isLetterOrDigit(t.charAt(lw.length()))) {
                return true;
            }
        }
        return false;
    }

    private boolean mentionsBot(String t) {
        MinecraftServer server = VexBrainMod.server;
        if (server == null) return false;
        for (ServerPlayer b : VexBrainMod.BOTS.findBots(server)) {
            String n = b.getName().getString().toLowerCase(Locale.ROOT);
            if (n.length() >= 3 && t.contains(n)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ main flow

    public void handle(ServerPlayer owner, String text) {
        MinecraftServer server = VexBrainMod.server;
        if (server == null) return;
        BrainConfig cfg = BrainConfig.get();
        String ownerName = owner.getName().getString();

        String key = cfg.resolveKey();
        if (key == null) {
            tell(owner, "No API key yet. Put your Google AI Studio key in config/vexbot-brain.json or run /brain key <key>.");
            return;
        }
        if (!busy.add(ownerName)) {
            tell(owner, "Still thinking about your last message...");
            return;
        }

        String context = buildContext(server, owner, text);
        Deque<GeminiClient.Turn> h = history.computeIfAbsent(ownerName, k -> new ArrayDeque<>());
        List<GeminiClient.Turn> turns;
        synchronized (h) {
            turns = new ArrayList<>(h);
        }
        turns.add(new GeminiClient.Turn("user", context));

        String system = SYSTEM.replace("%ALLOWED%", String.join(", ", cfg.allowedVexbotCommands));

        GeminiClient.ask(key, cfg.model, system, turns).whenComplete((reply, err) -> server.execute(() -> {
            busy.remove(ownerName);
            ServerPlayer p = server.getPlayerList().getPlayerByName(ownerName);
            if (p == null) return;
            if (err != null) {
                Throwable root = err.getCause() != null ? err.getCause() : err;
                tell(p, "Gemini problem: " + root.getMessage());
                return;
            }
            try {
                apply(server, p, reply);
                synchronized (h) {
                    h.add(new GeminiClient.Turn("user", "OWNER SAYS: " + text));
                    h.add(new GeminiClient.Turn("model", reply));
                    int max = Math.max(1, cfg.historyTurns) * 2;
                    while (h.size() > max) h.poll();
                }
            } catch (Exception e) {
                VexBrainMod.LOG.error("Could not apply Gemini answer: {}", reply, e);
                tell(p, "I couldn't understand my own answer, try again.");
            }
        }));
    }

    private String buildContext(MinecraftServer server, ServerPlayer owner, String text) {
        StringBuilder sb = new StringBuilder();
        sb.append("OWNER: ").append(owner.getName().getString())
                .append(" health=").append(Math.round(owner.getHealth()))
                .append(" pos=").append(fmt(owner.position()))
                .append(" facing=").append(owner.getDirection().getName()).append('\n');

        List<ServerPlayer> bots = VexBrainMod.BOTS.findBots(server);
        if (bots.isEmpty()) {
            sb.append("BOTS: none\n");
        } else {
            sb.append("BOTS:\n");
            for (ServerPlayer b : bots) {
                String n = b.getName().getString();
                sb.append("- ").append(n)
                        .append(" health=").append(Math.round(b.getHealth()))
                        .append(" distance=").append(Math.round(b.distanceTo(owner)))
                        .append(" mode=").append(VexBrainMod.BOTS.describe(n))
                        .append(" carrying=").append(VexBrainMod.BOTS.haulSize(n)).append('\n');
            }
        }

        Map<String, Integer> mobs = new LinkedHashMap<>();
        List<LivingEntity> near = owner.level().getEntitiesOfClass(LivingEntity.class,
                owner.getBoundingBox().inflate(24), e -> e instanceof Enemy && e.isAlive());
        for (LivingEntity e : near) {
            String id = e.getType().getDescriptionId().replace("entity.minecraft.", "");
            mobs.merge(id, 1, Integer::sum);
        }
        sb.append("HOSTILE MOBS NEARBY: ").append(mobs.isEmpty() ? "none" : mobs.toString()).append('\n');

        List<String> others = new ArrayList<>();
        Set<String> botNames = new HashSet<>();
        for (ServerPlayer b : bots) botNames.add(b.getName().getString());
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String n = p.getName().getString();
            if (p != owner && !botNames.contains(n)) others.add(n);
        }
        sb.append("OTHER PLAYERS ONLINE: ").append(others.isEmpty() ? "none" : String.join(", ", others)).append('\n');
        sb.append("OWNER IS LOOKING AT: ").append(lookingAt(owner, botNames)).append('\n');
        sb.append("OWNER SAYS: ").append(text);
        return sb.toString();
    }

    private String lookingAt(ServerPlayer owner, Set<String> botNames) {
        Vec3 eye = owner.getEyePosition();
        Vec3 look = owner.getLookAngle();
        LivingEntity best = null;
        double bestDot = 0.96;
        List<LivingEntity> near = owner.level().getEntitiesOfClass(LivingEntity.class,
                owner.getBoundingBox().inflate(40), x -> x.isAlive() && x != owner);
        for (LivingEntity cand : near) {
            if (cand instanceof ServerPlayer sp && botNames.contains(sp.getName().getString())) continue;
            Vec3 to = cand.getBoundingBox().getCenter().subtract(eye);
            double len = to.length();
            if (len < 0.5) continue;
            double dot = to.scale(1.0 / len).dot(look);
            if (dot > bestDot) {
                bestDot = dot;
                best = cand;
            }
        }
        if (best == null) return "nothing";
        long dist = Math.round(best.distanceTo(owner));
        if (best instanceof ServerPlayer sp) return "player " + sp.getName().getString() + " (" + dist + " blocks)";
        return best.getType().getDescriptionId().replace("entity.minecraft.", "") + " (" + dist + " blocks)";
    }

    // ------------------------------------------------------------------ applying the answer

    private void apply(MinecraftServer server, ServerPlayer owner, String raw) {
        JsonObject o = JsonParser.parseString(stripFences(raw)).getAsJsonObject();
        String say = str(o, "say");
        JsonArray acts = o.has("actions") && o.get("actions").isJsonArray() ? o.getAsJsonArray("actions") : new JsonArray();
        List<String> notes = new ArrayList<>();

        int count = 0;
        for (JsonElement el : acts) {
            if (!el.isJsonObject()) continue;
            if (count++ >= 12) break;
            JsonObject a = el.getAsJsonObject();
            String type = str(a, "do").toLowerCase(Locale.ROOT);
            switch (type) {
                case "follow" -> order(server, a, BotManager.Mode.FOLLOW, "", notes);
                case "guard", "protect" -> order(server, a, BotManager.Mode.GUARD, "", notes);
                case "hunt", "attack_mobs" -> order(server, a, BotManager.Mode.HUNT, huntFilter(str(a, "target")), notes);
                case "attack_player" -> attackPlayer(server, owner, a, notes);
                case "goto" -> gotoAction(server, owner, a, notes);
                case "gather", "mine", "chop" -> gatherAction(server, a, notes);
                case "deliver", "give" -> order(server, a, BotManager.Mode.DELIVER, "", notes);
                case "stop" -> order(server, a, BotManager.Mode.IDLE, "", notes);
                case "vexbot" -> vexbot(server, owner, a, notes);
                case "build" -> build(server, owner, a, notes);
                default -> { }
            }
        }

        if (!say.isBlank()) {
            String speaker = "Brain";
            List<ServerPlayer> bots = VexBrainMod.BOTS.findBots(server);
            if (!bots.isEmpty()) speaker = bots.get(0).getName().getString();
            server.getPlayerList().broadcastSystemMessage(Component.literal("<" + speaker + "> " + say), false);
        }
        for (String n : notes) tell(owner, n);
    }

    private void order(MinecraftServer server, JsonObject a, BotManager.Mode mode, String filter, List<String> notes) {
        List<String> names = VexBrainMod.BOTS.resolve(server, a);
        if (names.isEmpty()) {
            noBots(notes);
            return;
        }
        for (String n : names) VexBrainMod.BOTS.setMode(n, mode, filter);
    }

    private void attackPlayer(MinecraftServer server, ServerPlayer owner, JsonObject a, List<String> notes) {
        if (!BrainConfig.get().allowAttackPlayers) {
            notes.add("Attacking players is turned off in the config.");
            return;
        }
        String target = str(a, "target");
        ServerPlayer p = server.getPlayerList().getPlayerByName(target);
        if (p == null || p == owner) {
            notes.add("I can't find a player called '" + target + "' to attack.");
            return;
        }
        order(server, a, BotManager.Mode.ATTACK, p.getName().getString(), notes);
    }

    private void gatherAction(MinecraftServer server, JsonObject a, List<String> notes) {
        List<String> names = VexBrainMod.BOTS.resolve(server, a);
        if (names.isEmpty()) {
            noBots(notes);
            return;
        }
        String res = str(a, "resource");
        if (res.isBlank()) res = str(a, "target");
        if (res.isBlank()) res = "wood";
        int amount = (int) num(a, "amount", 16);
        for (String n : names) VexBrainMod.BOTS.setGather(n, res, amount);
    }

    private void gotoAction(MinecraftServer server, ServerPlayer owner, JsonObject a, List<String> notes) {
        List<String> names = VexBrainMod.BOTS.resolve(server, a);
        if (names.isEmpty()) {
            noBots(notes);
            return;
        }
        double x = num(a, "x", owner.getX());
        double y = num(a, "y", owner.getY());
        double z = num(a, "z", owner.getZ());
        for (String n : names) VexBrainMod.BOTS.setGoto(n, new Vec3(x, y, z));
    }

    private void vexbot(MinecraftServer server, ServerPlayer owner, JsonObject a, List<String> notes) {
        String cmd = str(a, "command").trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        if (cmd.toLowerCase(Locale.ROOT).startsWith("vexbot ")) cmd = cmd.substring(7).trim();
        if (cmd.isEmpty() || !SAFE_ARGS.matcher(cmd).matches()) return;
        String first = cmd.split(" ")[0].toLowerCase(Locale.ROOT);
        boolean ok = false;
        for (String allowed : BrainConfig.get().allowedVexbotCommands) if (allowed.equalsIgnoreCase(first)) ok = true;
        if (!ok) {
            notes.add("I'm not allowed to run /vexbot " + first + " (see allowedVexbotCommands in the config).");
            return;
        }
        server.getCommands().performPrefixedCommand(owner.createCommandSourceStack(), "vexbot " + cmd);
    }

    private void build(MinecraftServer server, ServerPlayer owner, JsonObject a, List<String> notes) {
        BrainConfig cfg = BrainConfig.get();
        String name = str(a, "name");
        if (name.isBlank()) name = "structure";
        int dist = (int) Math.max(4, Math.min(16, num(a, "distance", 8)));

        var bp = owner.blockPosition();
        var dir = owner.getDirection();
        int ox = bp.getX() + dir.getStepX() * dist;
        int oy = bp.getY();
        int oz = bp.getZ() + dir.getStepZ() * dist;

        if (!a.has("ops") || !a.get("ops").isJsonArray()) return;

        boolean instant = a.has("instant") && a.get("instant").isJsonPrimitive()
                && "true".equalsIgnoreCase(a.get("instant").getAsString());
        List<String> builders = (instant || !cfg.realBuilding)
                ? new ArrayList<>() : VexBrainMod.BOTS.resolve(server, a);

        if (builders.isEmpty()) {
            buildInstant(owner, a, name, ox, oy, oz, dist, notes);
            if (!instant && cfg.realBuilding) notes.add("No bots to build with, so I built it instantly.");
            return;
        }

        // expand the plan into single blocks (later ops overwrite earlier ones)
        Map<String, BotManager.Placement> map = new LinkedHashMap<>();
        boolean trimmed = false;
        for (JsonElement e : a.getAsJsonArray("ops")) {
            if (!e.isJsonObject()) continue;
            JsonObject op = e.getAsJsonObject();
            String kind = str(op, "op").toLowerCase(Locale.ROOT);
            String block = str(op, "block").toLowerCase(Locale.ROOT);
            if (!validBlock(block)) continue;

            if (kind.equals("fill")) {
                int[] f = triple(op.get("from"));
                int[] t = triple(op.get("to"));
                if (f == null || t == null) continue;
                long vol = (long) (Math.abs(f[0] - t[0]) + 1) * (Math.abs(f[1] - t[1]) + 1) * (Math.abs(f[2] - t[2]) + 1);
                if (vol > 8000) continue;
                String mode = str(op, "mode").toLowerCase(Locale.ROOT);
                boolean shell = mode.equals("hollow") || mode.equals("outline");
                int x1 = Math.min(f[0], t[0]), x2 = Math.max(f[0], t[0]);
                int y1 = Math.min(f[1], t[1]), y2 = Math.max(f[1], t[1]);
                int z1 = Math.min(f[2], t[2]), z2 = Math.max(f[2], t[2]);
                for (int y = y1; y <= y2; y++) {
                    for (int x = x1; x <= x2; x++) {
                        for (int z = z1; z <= z2; z++) {
                            if (shell && !(x == x1 || x == x2 || y == y1 || y == y2 || z == z1 || z == z2)) continue;
                            put(map, ox + x, oy + y, oz + z, block);
                        }
                    }
                }
            } else if (kind.equals("set")) {
                int[] p = triple(op.get("at"));
                if (p == null) continue;
                put(map, ox + p[0], oy + p[1], oz + p[2], block);
            }
            if (map.size() > cfg.maxBuildBlocks) {
                trimmed = true;
                break;
            }
        }

        List<BotManager.Placement> list = new ArrayList<>(map.values());
        if (list.size() > cfg.maxBuildBlocks) list = new ArrayList<>(list.subList(0, cfg.maxBuildBlocks));
        if (list.isEmpty()) {
            notes.add("I couldn't make a valid build plan, try describing it again.");
            return;
        }
        // build from the bottom up, like a player
        list.sort(java.util.Comparator.comparingInt(BotManager.Placement::y));

        VexBrainMod.BOTS.startRealBuild(name, list, builders);
        notes.add(String.join(", ", builders) + " will build " + name + " (" + list.size()
                + " blocks) " + dist + " blocks in front of you. They collect wood/stone themselves when they run out."
                + (trimmed ? " (The plan was too big, I trimmed it.)" : ""));
    }

    private static void put(Map<String, BotManager.Placement> map, int x, int y, int z, String block) {
        String key = x + "," + y + "," + z;
        map.remove(key); // later ops go last
        map.put(key, new BotManager.Placement(x, y, z, block));
    }

    /** Old behaviour: the server places everything at once with /fill and /setblock. */
    private void buildInstant(ServerPlayer owner, JsonObject a, String name,
                              int ox, int oy, int oz, int dist, List<String> notes) {
        BrainConfig cfg = BrainConfig.get();
        List<String> cmds = new ArrayList<>();
        for (JsonElement e : a.getAsJsonArray("ops")) {
            if (cmds.size() >= cfg.maxBuildCommands) break;
            if (!e.isJsonObject()) continue;
            JsonObject op = e.getAsJsonObject();
            String kind = str(op, "op").toLowerCase(Locale.ROOT);
            String block = str(op, "block").toLowerCase(Locale.ROOT);
            if (!validBlock(block)) continue;

            if (kind.equals("fill")) {
                int[] f = triple(op.get("from"));
                int[] t = triple(op.get("to"));
                if (f == null || t == null) continue;
                long vol = (long) (Math.abs(f[0] - t[0]) + 1) * (Math.abs(f[1] - t[1]) + 1) * (Math.abs(f[2] - t[2]) + 1);
                if (vol > 8000) continue;
                String mode = str(op, "mode").toLowerCase(Locale.ROOT);
                String suffix = (mode.equals("hollow") || mode.equals("outline")) ? " " + mode : "";
                cmds.add("fill " + (ox + f[0]) + " " + (oy + f[1]) + " " + (oz + f[2]) + " "
                        + (ox + t[0]) + " " + (oy + t[1]) + " " + (oz + t[2]) + " " + block + suffix);
            } else if (kind.equals("set")) {
                int[] p = triple(op.get("at"));
                if (p == null) continue;
                cmds.add("setblock " + (ox + p[0]) + " " + (oy + p[1]) + " " + (oz + p[2]) + " " + block);
            }
        }
        if (cmds.isEmpty()) {
            notes.add("I couldn't make a valid build plan, try describing it again.");
            return;
        }
        VexBrainMod.BOTS.queueBuild(owner.getName().getString(), name, cmds);
        notes.add("Building " + name + " (" + cmds.size() + " steps) " + dist + " blocks in front of you.");
    }

    // ------------------------------------------------------------------ helpers

    private void noBots(List<String> notes) {
        String msg = "I don't see any bots. Say \"spawn a bot\", or if one exists add it with /brain bot add <name>.";
        if (!notes.contains(msg)) notes.add(msg);
    }

    private static String huntFilter(String target) {
        String t = target == null ? "" : target.trim().toLowerCase(Locale.ROOT);
        return switch (t) {
            case "mob", "mobs", "hostile", "hostiles", "monster", "monsters", "all", "any", "everything" -> "";
            default -> t;
        };
    }

    private static boolean validBlock(String id) {
        if (id.isEmpty() || !BLOCK_ID.matcher(id).matches()) return false;
        for (String b : BANNED_BLOCKS) if (id.contains(b)) return false;
        return true;
    }

    private static int[] triple(JsonElement el) {
        if (el == null || !el.isJsonArray()) return null;
        JsonArray arr = el.getAsJsonArray();
        if (arr.size() != 3) return null;
        try {
            int x = clamp(arr.get(0).getAsInt(), -32, 32);
            int y = clamp(arr.get(1).getAsInt(), -8, 40);
            int z = clamp(arr.get(2).getAsInt(), -32, 32);
            return new int[]{x, y, z};
        } catch (Exception e) {
            return null;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String str(JsonObject o, String key) {
        if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) return "";
        return o.get(key).getAsString();
    }

    private static double num(JsonObject o, String key, double def) {
        try {
            if (o.has(key) && o.get(key).isJsonPrimitive()) return o.get(key).getAsDouble();
        } catch (Exception ignored) { }
        return def;
    }

    private static String stripFences(String s) {
        String t = s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl >= 0) t = t.substring(nl + 1);
            if (t.endsWith("```")) t = t.substring(0, t.length() - 3);
        }
        return t.trim();
    }

    private static String fmt(Vec3 v) {
        return Math.round(v.x) + "," + Math.round(v.y) + "," + Math.round(v.z);
    }

    public static void tell(ServerPlayer p, String msg) {
        p.sendSystemMessage(Component.literal("[Brain] " + msg));
    }
}
