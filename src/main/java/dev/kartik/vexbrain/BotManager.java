package dev.kartik.vexbrain;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds the bots and gives them behaviours (follow / guard / hunt / attack / goto),
 * and runs queued build jobs a few commands per tick.
 */
public class BotManager {
    public enum Mode { IDLE, FOLLOW, GUARD, HUNT, ATTACK, GOTO }

    private static class State {
        Mode mode = Mode.IDLE;
        String filter = "";
        Vec3 goal;
        double vy;
        long nextAttack;
    }

    private record Job(String owner, String name, ArrayDeque<String> cmds) {}

    private final Map<String, State> states = new HashMap<>();
    private final ArrayDeque<Job> jobs = new ArrayDeque<>();
    private long tickCount;

    public void clear() {
        states.clear();
        jobs.clear();
    }

    // ------------------------------------------------------------------ discovery

    public List<ServerPlayer> findBots(MinecraftServer server) {
        BrainConfig cfg = BrainConfig.get();
        List<ServerPlayer> out = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String n = p.getName().getString();
            if (cfg.isOwner(n)) continue;
            boolean listed = false;
            for (String b : cfg.botNames) if (b.equalsIgnoreCase(n)) listed = true;
            boolean auto = cfg.autoDetectBots && p.getClass() != ServerPlayer.class;
            if (listed || auto) out.add(p);
        }
        return out;
    }

    public boolean isBot(MinecraftServer server, ServerPlayer p) {
        for (ServerPlayer b : findBots(server)) if (b == p) return true;
        return false;
    }

    /** Which bots does an action mean? "bots": ["all"] or names. */
    public List<String> resolve(MinecraftServer server, JsonObject action) {
        List<String> want = new ArrayList<>();
        if (action.has("bots") && action.get("bots").isJsonArray()) {
            for (JsonElement e : action.getAsJsonArray("bots")) {
                if (e.isJsonPrimitive()) want.add(e.getAsString().toLowerCase(Locale.ROOT));
            }
        }
        boolean all = want.isEmpty() || want.contains("all");
        List<String> out = new ArrayList<>();
        for (ServerPlayer b : findBots(server)) {
            String n = b.getName().getString();
            String nl = n.toLowerCase(Locale.ROOT);
            boolean match = all;
            for (String w : want) if (nl.contains(w) || w.contains(nl)) match = true;
            if (match) out.add(n);
        }
        return out;
    }

    // ------------------------------------------------------------------ orders

    public void setMode(String botName, Mode mode, String filter) {
        State st = states.computeIfAbsent(botName.toLowerCase(Locale.ROOT), k -> new State());
        st.mode = mode;
        st.filter = filter == null ? "" : filter;
        st.vy = 0;
    }

    public void setGoto(String botName, Vec3 goal) {
        State st = states.computeIfAbsent(botName.toLowerCase(Locale.ROOT), k -> new State());
        st.mode = Mode.GOTO;
        st.goal = goal;
        st.vy = 0;
    }

    public void stopAll() {
        for (State s : states.values()) s.mode = Mode.IDLE;
    }

    public String describe(String botName) {
        State st = states.get(botName.toLowerCase(Locale.ROOT));
        if (st == null) return "IDLE";
        return st.mode + (st.filter.isEmpty() ? "" : "(" + st.filter + ")");
    }

    public void queueBuild(String owner, String name, List<String> commands) {
        jobs.add(new Job(owner, name, new ArrayDeque<>(commands)));
    }

    // ------------------------------------------------------------------ tick

    public void tick(MinecraftServer server) {
        tickCount++;
        runBuild(server);
        if (states.isEmpty()) return;

        String ownerName = BrainConfig.get().primaryOwner();
        if (ownerName == null) return;
        ServerPlayer owner = server.getPlayerList().getPlayerByName(ownerName);
        if (owner == null) return;

        Set<String> botSet = new HashSet<>();
        for (ServerPlayer b : findBots(server)) botSet.add(b.getName().getString().toLowerCase(Locale.ROOT));

        for (Map.Entry<String, State> e : states.entrySet()) {
            State st = e.getValue();
            if (st.mode == Mode.IDLE) continue;
            ServerPlayer bot = server.getPlayerList().getPlayerByName(e.getKey());
            if (bot == null || !bot.isAlive() || bot.isSpectator()) continue;
            try {
                tickBot(server, bot, st, owner, botSet);
            } catch (Exception ex) {
                VexBrainMod.LOG.error("Bot {} failed, setting to IDLE", e.getKey(), ex);
                st.mode = Mode.IDLE;
            }
        }
    }

    private void tickBot(MinecraftServer server, ServerPlayer bot, State st, ServerPlayer owner, Set<String> botSet) {
        if (st.mode != Mode.GOTO && bot.level() != owner.level()) return; // different dimension

        switch (st.mode) {
            case FOLLOW -> follow(bot, owner, st, 3.0);
            case GUARD -> {
                LivingEntity t = guardTarget(bot, owner, botSet);
                if (t != null) engage(bot, t, st);
                else follow(bot, owner, st, 3.5);
            }
            case HUNT -> {
                LivingEntity t = huntTarget(bot, owner, st.filter);
                if (t != null) engage(bot, t, st);
                else follow(bot, owner, st, 6.0);
            }
            case ATTACK -> {
                LivingEntity t = playerTarget(server, bot, owner, st.filter, botSet);
                if (t != null) engage(bot, t, st);
                else st.mode = Mode.FOLLOW;
            }
            case GOTO -> {
                if (st.goal == null) {
                    st.mode = Mode.IDLE;
                } else if (moveToward(bot, st, st.goal, 0.28, 1.5)) {
                    st.mode = Mode.IDLE;
                }
            }
            default -> { }
        }
    }

    // ------------------------------------------------------------------ targeting

    private LivingEntity guardTarget(ServerPlayer bot, ServerPlayer owner, Set<String> botSet) {
        BrainConfig cfg = BrainConfig.get();
        LivingEntity attacker = owner.getLastHurtByMob();
        if (attacker != null && attacker.isAlive() && attacker != bot && attacker != owner
                && !(attacker instanceof ServerPlayer sp && botSet.contains(sp.getName().getString().toLowerCase(Locale.ROOT)))
                && attacker.distanceTo(owner) < 24) {
            return attacker;
        }
        AABB box = owner.getBoundingBox().inflate(cfg.guardRadius);
        List<LivingEntity> list = bot.level().getEntitiesOfClass(LivingEntity.class, box,
                e -> e instanceof Enemy && e.isAlive());
        return nearest(bot, list);
    }

    private LivingEntity huntTarget(ServerPlayer bot, ServerPlayer owner, String filter) {
        BrainConfig cfg = BrainConfig.get();
        String f = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        AABB box = bot.getBoundingBox().inflate(cfg.huntRadius);
        List<LivingEntity> list = bot.level().getEntitiesOfClass(LivingEntity.class, box, e -> {
            if (!e.isAlive() || e == bot || e instanceof Player) return false;
            if (f.isEmpty()) return e instanceof Enemy;
            return e.getType().getDescriptionId().toLowerCase(Locale.ROOT).contains(f);
        });
        return nearest(bot, list);
    }

    private LivingEntity playerTarget(MinecraftServer server, ServerPlayer bot, ServerPlayer owner,
                                      String name, Set<String> botSet) {
        if (!BrainConfig.get().allowAttackPlayers) return null;
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        if (p == null || p == owner || p == bot || !p.isAlive()) return null;
        if (botSet.contains(p.getName().getString().toLowerCase(Locale.ROOT))) return null;
        if (p.level() != bot.level()) return null;
        return p;
    }

    private LivingEntity nearest(ServerPlayer bot, List<LivingEntity> list) {
        LivingEntity best = null;
        float bestD = Float.MAX_VALUE;
        for (LivingEntity e : list) {
            float d = bot.distanceTo(e);
            if (d < bestD) {
                bestD = d;
                best = e;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ movement and combat

    private void follow(ServerPlayer bot, ServerPlayer owner, State st, double stopDist) {
        double dx = owner.getX() - bot.getX();
        double dz = owner.getZ() - bot.getZ();
        double h = Math.sqrt(dx * dx + dz * dz);
        if (h > 45) {
            bot.setPos(owner.getX() + 1.5, owner.getY(), owner.getZ() + 1.5);
            st.vy = 0;
            return;
        }
        moveToward(bot, st, owner.position(), 0.28, stopDist);
    }

    private void engage(ServerPlayer bot, LivingEntity target, State st) {
        moveToward(bot, st, target.position(), 0.3, 2.0);
        if (bot.distanceTo(target) <= 3.2f && tickCount >= st.nextAttack) {
            bot.attack(target);
            bot.swing(InteractionHand.MAIN_HAND);
            st.nextAttack = tickCount + 12;
        }
    }

    /**
     * Walks the bot a small step toward the goal (with simple gravity and auto-jump).
     * Returns true when the bot is within stopDist (horizontally).
     */
    private boolean moveToward(ServerPlayer bot, State st, Vec3 goal, double speed, double stopDist) {
        Vec3 pos = bot.position();
        double dx = goal.x - pos.x;
        double dz = goal.z - pos.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        boolean arrived = h <= stopDist;

        double sx = 0;
        double sz = 0;
        if (h > 1.0E-6) {
            float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
            bot.setYRot(yaw);
            bot.setYHeadRot(yaw);
            if (!arrived) {
                sx = dx / h * speed;
                sz = dz / h * speed;
            }
        }

        if (bot.isInWater()) {
            st.vy = 0.12;
        } else if (bot.onGround()) {
            st.vy = -0.08;
            if (!arrived && bot.horizontalCollision) st.vy = 0.42;
        } else {
            st.vy = Math.max(st.vy - 0.08, -2.0);
        }

        bot.move(MoverType.SELF, new Vec3(sx, st.vy, sz));
        if (bot.verticalCollision && st.vy > 0) st.vy = 0;
        return arrived;
    }

    // ------------------------------------------------------------------ building

    private void runBuild(MinecraftServer server) {
        Job job = jobs.peek();
        if (job == null) return;
        ServerPlayer owner = server.getPlayerList().getPlayerByName(job.owner());
        if (owner == null) {
            jobs.poll();
            return;
        }
        var src = server.createCommandSourceStack()
                .withLevel((ServerLevel) owner.level())
                .withSuppressedOutput();
        int n = Math.max(1, BrainConfig.get().buildCommandsPerTick);
        for (int i = 0; i < n && !job.cmds().isEmpty(); i++) {
            String cmd = job.cmds().poll();
            try {
                server.getCommands().performPrefixedCommand(src, cmd);
            } catch (Exception ex) {
                VexBrainMod.LOG.warn("Build command failed: {}", cmd, ex);
            }
        }
        if (job.cmds().isEmpty()) {
            jobs.poll();
            owner.sendSystemMessage(Component.literal("[Brain] Finished building: " + job.name()));
        }
    }
}
