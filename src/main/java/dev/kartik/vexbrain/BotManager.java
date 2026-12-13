package dev.kartik.vexbrain;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.【entity-minecraft¦canonical_name=Minecraft】.core.BlockPos;
import net.【entity-minecraft¦canonical_name=Minecraft】.network.chat.Component;
import net.【entity-minecraft¦canonical_name=Minecraft】.server.MinecraftServer;
import net.【entity-minecraft¦canonical_name=Minecraft】.server.level.ServerLevel;
import net.【entity-minecraft¦canonical_name=Minecraft】.server.level.ServerPlayer;
import net.【entity-minecraft¦canonical_name=Minecraft】.tags.BlockTags;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.InteractionHand;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.entity.LivingEntity;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.entity.MoverType;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.entity.monster.Enemy;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.entity.player.Player;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.item.ItemStack;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.item.Items;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.level.block.Block;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.level.block.state.BlockState;
import net.【entity-minecraft¦canonical_name=Minecraft】.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Finds the bots and gives them behaviours (follow / guard / hunt / attack / goto / gather / deliver / build),
 * and runs queued instant build jobs a few commands per tick.
 */
public class BotManager {
    public enum Mode { IDLE, FOLLOW, GUARD, HUNT, ATTACK, GOTO, GATHER, DELIVER, BUILD }

    /** One block a bot has to place (absolute world coordinates, block id with optional [states]). */
    public record Placement(int x, int y, int z, String block) {}

    private record Mat(String key, String gather, int perBlock) {}

    private static class BuildJob {
        final String name;
        final ArrayDeque<Placement> queue;
        final int total;
        int placed;
        int active;
        boolean announced;

        BuildJob(String name, ArrayDeque<Placement> queue) {
            this.name = name;
            this.queue = queue;
            this.total = queue.size();
        }
    }

    private static class State {
        String name = "";
        Mode mode = Mode.IDLE;
        String filter = "";
        Vec3 goal;
        double vy;
        long nextAttack;

        // movement / stuck detection
        double lastX, lastZ, dirX, dirZ;
        int stuck;
        int jumpCooldown;

        // wandering (searching)
        int wanderTicks;
        double wanderDx, wanderDz;
        int searchTicks;

        // gathering
        int goalAmount, gathered;
        BlockPos target;
        int mineProgress, targetTicks;
        final Set<Long> blacklist = new HashSet<>();
        final List<ItemStack> haul = new ArrayList<>();

        // building
        boolean restocking;
        Placement current;
        int giveUps;
        long nextPlace;
        final Map<String, Integer> stock = new HashMap<>();

        void resetWork() {
            stuck = 0;
            wanderTicks = 0;
            searchTicks = 0;
            target = null;
            mineProgress = 0;
            targetTicks = 0;
            vy = 0;
            jumpCooldown = 0;
        }
    }

    private record Job(String owner, String name, ArrayDeque<String> cmds) {}

    private final Map<String, State> states = new HashMap<>();
    private final ArrayDeque<Job> jobs = new ArrayDeque<>();
    private long tickCount;
    private BuildJob realJob;

    public void clear() {
        states.clear();
        jobs.clear();
        realJob = null;
    }

    private State state(String botName) {
        State st = states.computeIfAbsent(botName.toLowerCase(Locale.ROOT), k -> new State());
        st.name = botName;
        return st;
    }

    // [STRIPPED 66 bytes] discovery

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

    // [STRIPPED 66 bytes] orders

    public void setMode(String botName, Mode mode, String filter) {
        State st = state(botName);
        leaveBuild(st);
        st.mode = mode;
        st.filter = filter == null ? "" : filter;
        st.resetWork();
    }

    public void setGoto(String botName, Vec3 goal) {
        State st = state(botName);
        leaveBuild(st);
        st.mode = Mode.GOTO;
        st.goal = goal;
        st.resetWork();
    }

    public void setGather(String botName, String resource, int amount) {
        State st = state(botName);
        leaveBuild(st);
        st.mode = Mode.GATHER;
        st.filter = normalize(resource);
        st.goalAmount = Math.max(1, Math.min(512, amount));
        st.gathered = 0;
        st.blacklist.clear();
        st.resetWork();
    }

    public void stopAll() {
        for (State s : states.values()) {
            leaveBuild(s);
            s.mode = Mode.IDLE;
            s.target = null;
        }
    }

    public String describe(String botName) {
        State st = states.get(botName.toLowerCase(Locale.ROOT));
        if (st == null) return "IDLE";
        String extra = "";
        if (st.mode == Mode.GATHER) extra = "(" + st.filter + " " + st.gathered + "/" + st.goalAmount + ")";
        else if (st.mode == Mode.BUILD && realJob != null) {
            extra = "(" + realJob.name + " " + realJob.placed + "/" + realJob.total
                    + (st.restocking ? ", fetching " + st.filter : "") + ")";
        }
        else if (!st.filter.isEmpty()) extra = "(" + st.filter + ")";
        return st.mode + extra;
    }

    public int haulSize(String botName) {
        State st = states.get(botName.toLowerCase(Locale.ROOT));
        if (st == null) return 0;
        int n = 0;
        for (ItemStack s : st.haul) n += s.getCount();
        return n;
    }

    public void queueBuild(String owner, String name, List<String> commands) {
        jobs.add(new Job(owner, name, new ArrayDeque<>(commands)));
    }

    // [STRIPPED 66 bytes] tick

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
        BrainConfig cfg = BrainConfig.get();
        if (st.mode != Mode.GOTO && bot.level() != owner.level()) return; // different dimension

        switch (st.mode) {
            case FOLLOW -> follow(bot, owner, st, 3.0);
            case GUARD -> {
                LivingEntity t = guardTarget(bot, owner, botSet);
                if (t != null) engage(bot, t, st);
                else follow(bot, owner, st, 3.5);
            }
            case HUNT -> {
                LivingEntity t = huntTarget(bot, st.filter);
                if (t != null) {
                    st.searchTicks = 0;
                    engage(bot, t, st);
                } else {
                    // nothing in sight: go and look for it
                    wander(bot, owner, st);
                    if (++st.searchTicks > cfg.searchGiveUpTicks) {
                        BrainController.tell(owner, st.name + " couldn't find any "
                                + (st.filter.isEmpty() ? "hostile mobs" : st.filter) + " nearby.");
                        st.mode = Mode.FOLLOW;
                    }
                }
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
            case GATHER -> gather(bot, owner, st);
            case DELIVER -> deliverTick(bot, owner, st);
            case BUILD -> buildTick(server, bot, owner, st);
            default -> { }
        }

        // Walked into a wall while searching/gathering: dig through it.
        // FIX: don't dig 1-block steps - those are for jumping, not digging.
        // Only dig if it's 2+ blocks tall.
        if (st.stuck > 20 && cfg.botsCanDig && (st.mode == Mode.GATHER || st.mode == Mode.HUNT
                || (st.mode == Mode.BUILD && st.restocking))) {
            if (isTallWallInFront(bot, st)) {
                digForward(bot, st);
                st.stuck = 0;
                st.wanderTicks = 0;
            } else {
                // it's just a step, keep trying to jump instead of digging
                st.stuck = 0;
            }
        }
    }

    // [STRIPPED 66 bytes] targeting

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

    private LivingEntity huntTarget(ServerPlayer bot, String filter) {
        int radius = Math.max(BrainConfig.get().huntRadius, 64);
        String f = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        AABB box = bot.getBoundingBox().inflate(radius);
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

    // [STRIPPED 66 bytes] movement and combat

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

    /** Walk in a random direction for a while (used to search for mobs and resources). */
    private void wander(ServerPlayer bot, ServerPlayer owner, State st) {
        BrainConfig cfg = BrainConfig.get();
        if (--st.wanderTicks <= 0) {
            double yaw = ThreadLocalRandom.current().nextDouble() * Math.PI * 2;
            double odx = owner.getX() - bot.getX();
            double odz = owner.getZ() - bot.getZ();
            if (Math.sqrt(odx * odx + odz * odz) > cfg.roamRadius) {
                yaw = Math.atan2(odz, odx); // too far from the owner, head back
            }
            st.wanderDx = Math.cos(yaw);
            st.wanderDz = Math.sin(yaw);
            st.wanderTicks = 80 + ThreadLocalRandom.current().nextInt(80);
        }
        Vec3 goal = bot.position().add(st.wanderDx * 10, 0, st.wanderDz * 10);
        moveToward(bot, st, goal, 0.3, 0.2);
    }

    /** True if there's a 2+ block tall wall in front - that's when we should dig, not jump. */
    private boolean isTallWallInFront(ServerPlayer bot, State st) {
        if (Math.abs(st.dirX) < 0.01 && Math.abs(st.dirZ) < 0.01) return false;
        BlockPos feet = bot.blockPosition();
        int ax = (int) Math.round(st.dirX);
        int az = (int) Math.round(st.dirZ);
        // if block at feet AND head height are both solid, it's a real wall
        boolean feetSolid = !bot.level().getBlockState(feet.offset(ax, 0, az)).isAir();
        boolean headSolid = !bot.level().getBlockState(feet.offset(ax, 1, az)).isAir();
        return feetSolid && headSolid;
    }

    /**
     * Walks the bot a small step toward the goal (with simple gravity and auto-jump).
     * Returns true when the bot is within stopDist (horizontally).
     * FIXED: jumps BEFORE hitting 1-block steps / slabs / stairs / hills, and auto-steps up.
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
            st.dirX = dx / h;
            st.dirZ = dz / h;
            if (!arrived) {
                sx = dx / h * speed;
                sz = dz / h * speed;
            }
        }

        if (st.jumpCooldown > 0) st.jumpCooldown--;

        // --- AUTO-JUMP + AUTO-STEP: look ahead BEFORE we hit the block ---
        boolean needJump = false;
        boolean canStepUp = false;
        if (!arrived && (sx != 0 || sz != 0) && bot.onGround() && st.jumpCooldown <= 0) {
            BlockPos feet = bot.blockPosition();
            int ax = (int) Math.round(st.dirX);
            int az = (int) Math.round(st.dirZ);
            if (ax != 0 || az != 0) {
                BlockState aheadFeet = bot.level().getBlockState(feet.offset(ax, 0, az));
                BlockState aheadHead = bot.level().getBlockState(feet.offset(ax, 1, az));
                BlockState aheadAbove = bot.level().getBlockState(feet.offset(ax, 2, az));
                BlockState onTop = bot.level().getBlockState(feet.offset(ax, 1, az)); // block we would stand on

                boolean feetBlocked = !aheadFeet.isAir() && !aheadFeet.getCollisionShape(bot.level(), feet.offset(ax, 0, az)).isEmpty();
                boolean headBlocked = !aheadHead.isAir() && !aheadHead.getCollisionShape(bot.level(), feet.offset(ax, 1, az)).isEmpty();
                boolean aboveFree = aheadAbove.isAir() || aheadAbove.getCollisionShape(bot.level(), feet.offset(ax, 2, az)).isEmpty();

                // 1-block step / slab / stair: feet blocked, head free = jump/step up
                if (feetBlocked && !headBlocked && aboveFree) {
                    needJump = true;
                    canStepUp = true;
                }
                // also jump if we already slammed into a wall last tick
                if (bot.horizontalCollision && !headBlocked) needJump = true;
            }
        }

        // AUTO-STEP: if it's a 1-block step, just lift the bot up - 100% reliable, never fails like vy does
        if (canStepUp && bot.onGround()) {
            BlockPos feet = bot.blockPosition();
            int ax = (int) Math.round(st.dirX);
            int az = (int) Math.round(st.dirZ);
            // move up 1.01 and forward a little, like vanilla auto-jump / step assist
            bot.setPos(bot.getX() + sx, Math.floor(bot.getY()) + 1.01, bot.getZ() + sz);
            st.vy = 0;
            st.jumpCooldown = 4;
            st.stuck = 0;
            // still do the horizontal move below so they keep walking
        }

        if (bot.isInWater()) {
            st.vy = 0.12;
        } else if (bot.onGround()) {
            if (needJump && !canStepUp) {
                st.vy = 0.5; // real jump, like pressing space
                st.jumpCooldown = 8;
            } else if (!canStepUp) {
                st.vy = -0.08;
            }
        } else {
            st.vy = Math.max(st.vy - 0.08, -2.0);
        }

        bot.move(MoverType.SELF, new Vec3(sx, st.vy, sz));
        if (bot.verticalCollision && st.vy > 0) st.vy = 0;

        // stuck detection
        double mx = bot.getX() - st.lastX;
        double mz = bot.getZ() - st.lastZ;
        st.lastX = bot.getX();
        st.lastZ = bot.getZ();
        if (!arrived && (sx != 0 || sz != 0) && (mx * mx + mz * mz) < 0.0009) st.stuck++;
        else st.stuck = 0;
        return arrived;
    }

    // [STRIPPED 66 bytes] gathering

    private void gather(ServerPlayer bot, ServerPlayer owner, State st) {
        BrainConfig cfg = BrainConfig.get();
        ServerLevel level = (ServerLevel) bot.level();

        if (st.gathered >= st.goalAmount) {
            finishGather(bot, owner, st, "done, collected " + st.gathered + " " + st.filter + ".", false);
            return;
        }

        if (st.target != null && !matches(level.getBlockState(st.target), st.filter)) {
            clearTarget(level, bot, st);
        }

        if (st.target == null) {
            if (tickCount % 10 == 0) st.target = findBlock(level, bot, st);
            if (st.target == null) {
                // nothing close: walk around and look
                wander(bot, owner, st);
                if (++st.searchTicks > cfg.searchGiveUpTicks) {
                    finishGather(bot, owner, st, "I couldn't find more " + st.filter + " (got " + st.gathered + ").", true);
                }
                return;
            }
            st.searchTicks = 0;
            st.targetTicks = 0;
            st.mineProgress = 0;
        }

        BlockPos tp = st.target;
        Vec3 c = Vec3.atCenterOf(tp);
        if (++st.targetTicks > 700) {
            st.blacklist.add(tp.asLong());
            clearTarget(level, bot, st);
            return;
        }

        double d = bot.getEyePosition().distanceTo(c);
        if (d > 4.2) {
            double hdx = c.x - bot.getX();
            double hdz = c.z - bot.getZ();
            double h = Math.sqrt(hdx * hdx + hdz * hdz);
            if (h < 2.5 && c.y < bot.getY() - 3) {
                // ore is deep below: dig straight down
                if (tickCount % 8 == 0) {
                    BlockPos under = bot.blockPosition().below();
                    if (breakable(level, under)) level.destroyBlock(under, false, bot);
                }
                moveToward(bot, st, bot.position(), 0.2, 0.5);
            } else if (h < 2.5 && c.y > bot.getY() + 3.5) {
                // too high to reach, skip it
                st.blacklist.add(tp.asLong());
                clearTarget(level, bot, st);
            } else {
                moveToward(bot, st, c, 0.28, 1.2);
            }
            return;
        }

        // in reach: face it and mine
        moveToward(bot, st, bot.position(), 0.2, 0.5);
        double fx = c.x - bot.getX();
        double fz = c.z - bot.getZ();
        float yaw = (float) (Math.toDegrees(Math.atan2(fz, fx)) - 90.0);
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);

        BlockState s = level.getBlockState(tp);
        float hardness = s.getDestroySpeed(level, tp);
        int need = (int) Math.max(5, Math.min(50, hardness * 8));
        st.mineProgress++;
        if (st.mineProgress % 4 == 0) bot.swing(InteractionHand.MAIN_HAND);
        level.destroyBlockProgress(bot.getId(), tp, Math.min(9, st.mineProgress * 10 / need));

        if (st.mineProgress >= need) {
            List<ItemStack> drops = Block.getDrops(s, level, tp, level.getBlockEntity(tp), bot, toolFor(s));
            level.destroyBlockProgress(bot.getId(), tp, -1);
            level.destroyBlock(tp, false, bot);
            for (ItemStack dr : drops) st.haul.add(dr.copy());
            st.gathered++;
            st.target = null;
            st.mineProgress = 0;
        }
    }

    private void clearTarget(ServerLevel level, ServerPlayer bot, State st) {
        if (st.target != null) level.destroyBlockProgress(bot.getId(), st.target, -1);
        st.target = null;
        st.mineProgress = 0;
    }

    private void finishGather(ServerPlayer bot, ServerPlayer owner, State st, String msg, boolean gaveUp) {
        st.target = null;
        if (st.mode == Mode.BUILD) {
            // gathering for a build: keep the materials and go back to building
            absorbHaul(st);
            st.restocking = false;
            if (gaveUp) {
                st.giveUps++;
                BrainController.tell(owner, st.name + ": " + msg);
                if (st.giveUps >= 2) {
                    abandonBuild(st);
                    st.mode = Mode.FOLLOW;
                    BrainController.tell(owner, st.name + " stopped building (no more material nearby).");
                }
            }
            return;
        }
        BrainController.tell(owner, st.name + ": " + msg);
        st.mode = (BrainConfig.get().autoDeliver && !st.haul.isEmpty()) ? Mode.DELIVER : Mode.FOLLOW;
    }

    private BlockPos findBlock(ServerLevel level, ServerPlayer bot, State st) {
        int r = Math.max(8, BrainConfig.get().gatherRadius);
        BlockPos origin = bot.blockPosition();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int x = origin.getX() + dx;
                int z = origin.getZ() + dz;
                m.set(x, origin.getY(), z);
                if (!level.hasChunkAt(m)) continue;
                for (int dy = -12; dy <= 12; dy++) {
                    m.set(x, origin.getY() + dy, z);
                    BlockState s = level.getBlockState(m);
                    if (s.isAir() || !matches(s, st.filter)) continue;
                    if (st.blacklist.contains(m.asLong())) continue;
                    if (s.getDestroySpeed(level, m) < 0) continue;
                    double dist = dx * dx + dz * dz + dy * dy * 2.0;
                    if (dist < bestD) {
                        bestD = dist;
                        best = m.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static ItemStack toolFor(BlockState s) {
        if (s.is(BlockTags.MINEABLE_WITH_PICKAXE)) return new ItemStack(Items.DIAMOND_PICKAXE);
        if (s.is(BlockTags.MINEABLE_WITH_AXE)) return new ItemStack(Items.DIAMOND_AXE);
        if (s.is(BlockTags.MINEABLE_WITH_SHOVEL)) return new ItemStack(Items.DIAMOND_SHOVEL);
        return ItemStack.EMPTY;
    }

    private static String normalize(String resource) {
        if (resource == null) return "wood";
        String r = resource.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        if (r.startsWith("minecraft:")) r = r.substring(10);
        return r.isEmpty() ? "wood" : r;
    }

    private static final Set<String> ORES = Set.of("coal", "iron", "gold", "diamond", "copper",
            "redstone", "lapis", "emerald", "quartz");

    private static boolean matches(BlockState s, String res) {
        if (s.isAir()) return false;
        String d = s.getBlock().getDescriptionId().toLowerCase(Locale.ROOT);
        String name = d.substring(d.lastIndexOf('.') + 1);
        String r = (res.endsWith("s") && res.length() > 3) ? res.substring(0, res.length() - 1) : res;

        switch (res) {
            case "wood", "log", "logs", "tree", "trees", "lumber" -> {
                return name.endsWith("_log");
            }
            case "stone" -> {
                return name.equals("stone");
            }
            case "ore", "ores" -> {
                return name.endsWith("_ore");
            }
            case "dirt" -> {
                return name.equals("dirt") || name.equals("grass_block") || name.equals("coarse_dirt");
            }
            case "sand" -> {
                return name.equals("sand") || name.equals("red_sand");
            }
            default -> { }
        }
        if (ORES.contains(r)) return name.endsWith("_ore") && name.contains(r);
        return name.contains(r) || name.contains(res);
    }

    // [STRIPPED 66 bytes] digging

    private boolean breakable(ServerLevel level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        return !s.isAir()
                && s.getDestroySpeed(level, p) >= 0
                && s.getFluidState().isEmpty()
                && level.getBlockEntity(p) == null;
    }

    /** Break the blocks right in front of a stuck bot (feet and head height). */
    private void digForward(ServerPlayer bot, State st) {
        ServerLevel level = (ServerLevel) bot.level();
        int sx = Math.abs(st.dirX) >= Math.abs(st.dirZ) ? (int) Math.signum(st.dirX) : 0;
        int sz = sx == 0 ? (int) Math.signum(st.dirZ) : 0;
        if (sx == 0 && sz == 0) return;
        BlockPos feet = bot.blockPosition().offset(sx, 0, sz);
        BlockPos head = feet.above();
        if (breakable(level, feet)) level.destroyBlock(feet, false, bot);
        if (breakable(level, head)) level.destroyBlock(head, false, bot);
        bot.swing(InteractionHand.MAIN_HAND);
    }

    // [STRIPPED 66 bytes] delivering

    private void deliverTick(ServerPlayer bot, ServerPlayer owner, State st) {
        double dx = owner.getX() - bot.getX();
        double dz = owner.getZ() - bot.getZ();
        double h = Math.sqrt(dx * dx + dz * dz);
        if (h > 80 || Math.abs(owner.getY() - bot.getY()) > 10) {
            bot.setPos(owner.getX() + 1.5, owner.getY(), owner.getZ() + 1.5);
            st.vy = 0;
            return;
        }
        if (moveToward(bot, st, owner.position(), 0.3, 2.5)) {
            deliver(bot, owner, st);
            st.mode = Mode.FOLLOW;
        }
    }

    private void deliver(ServerPlayer bot, ServerPlayer owner, State st) {
        if (st.haul.isEmpty()) {
            BrainController.tell(owner, st.name + " has nothing to give you.");
            return;
        }
        Map<String, Integer> given = new LinkedHashMap<>();
        Iterator<ItemStack> it = st.haul.iterator();
        while (it.hasNext()) {
            ItemStack s = it.next();
            String name = s.getHoverName().getString();
            int before = s.getCount();
            owner.getInventory().add(s);
            int moved = before - s.getCount();
            if (moved > 0) given.merge(name, moved, Integer::sum);
            if (s.isEmpty()) it.remove();
        }
        StringBuilder sb = new StringBuilder(st.name + " gave you: ");
        boolean first = true;
        for (Map.Entry<String, Integer> e : given.entrySet()) {
            if (!first) sb.append(", ");
            sb.append(e.getValue()).append("x ").append(e.getKey());
            first = false;
        }
        if (given.isEmpty()) sb.append("nothing (your inventory is full)");
        if (!st.haul.isEmpty()) sb.append(" - still carrying the rest, your inventory is full");
        BrainController.tell(owner, sb.toString());
    }

    // [STRIPPED 66 bytes] real building

    private static final Mat WOOD = new Mat("wood", "wood", 4);
    private static final Mat STONE = new Mat("stone", "stone", 1);
    private static final Mat SAND = new Mat("sand", "sand", 1);
    private static final Mat DIRT = new Mat("dirt", "dirt", 1);
    private static final Mat GRAVEL = new Mat("gravel", "gravel", 1);
    private static final List<String> WOODS = List.of("oak", "spruce", "birch", "jungle", "acacia",
            "dark_oak", "mangrove", "cherry", "pale_oak", "bamboo");

    /** Start a build that the given bots do block by block. */
    public void startRealBuild(String name, List<Placement> placements, List<String> botNames) {
        BuildJob job = new BuildJob(name, new ArrayDeque<>(placements));
        job.active = botNames.size();
        realJob = job;
        for (String n : botNames) {
            State st = state(n);
            st.mode = Mode.BUILD;
            st.filter = "";
            st.resetWork();
            st.restocking = false;
            st.current = null;
            st.giveUps = 0;
            absorbHaul(st);
        }
    }

    private void leaveBuild(State st) {
        if (st.mode == Mode.BUILD) abandonBuild(st);
    }

    private void abandonBuild(State st) {
        if (realJob != null) {
            if (st.current != null) realJob.queue.addFirst(st.current);
            realJob.active--;
        }
        st.current = null;
        st.restocking = false;
    }

    private void buildTick(MinecraftServer server, ServerPlayer bot, ServerPlayer owner, State st) {
        BrainConfig cfg = BrainConfig.get();
        BuildJob job = realJob;
        if (job == null) {
            st.mode = Mode.FOLLOW;
            return;
        }
        if (st.restocking) {
            gather(bot, owner, st);
            return;
        }
        ServerLevel level = (ServerLevel) bot.level();

        if (st.current == null) {
            st.current = job.queue.poll();
            if (st.current == null) {
                st.mode = Mode.FOLLOW;
                job.active--;
                if (job.active <= 0 && !job.announced) {
                    job.announced = true;
                    BrainController.tell(owner, "Finished building " + job.name + "!");
                }
                return;
            }
        }

        Placement p = st.current;
        BlockPos pos = new BlockPos(p.x(), p.y(), p.z());
        boolean air = isAirId(p.block());

        if (!level.hasChunkAt(pos)) {
            moveToward(bot, st, Vec3.atCenterOf(pos), 0.3, 3.0);
            return;
        }

        // already there? skip
        BlockState here = level.getBlockState(pos);
        if (air ? here.isAir() : sameBlock(here, p.block())) {
            job.placed++;
            st.current = null;
            return;
        }

        // out of material? go and get some
        Mat m = air ? null : materialFor(p.block());
        if (m != null && st.stock.getOrDefault(m.key(), 0) < 1) {
            absorbHaul(st);
            if (st.stock.getOrDefault(m.key(), 0) < 1) {
                startRestock(owner, st, job, m);
                return;
            }
        }

        Vec3 c = Vec3.atCenterOf(pos);

        // do not stand inside the block we are about to place
        BlockPos feet = bot.blockPosition();
        if (!air && (feet.equals(pos) || feet.above().equals(pos))) {
            double ax = bot.getX() - c.x;
            double az = bot.getZ() - c.z;
            double len = Math.sqrt(ax * ax + az * az);
            if (len < 0.05) {
                ax = 1;
                az = 0;
                len = 1;
            }
            moveToward(bot, st, bot.position().add(ax / len * 3, 0, az / len * 3), 0.3, 0.1);
            return;
        }

        // walk close enough (or hop on top of the structure for high or unreachable blocks)
        double d = bot.getEyePosition().distanceTo(c);
        if (d > 4.3) {
            boolean high = c.y - bot.getY() > 3.0;
            if (!high && st.stuck <= 20) {
                if (!moveToward(bot, st, c, 0.3, 3.0)) return;
            }
            BlockPos above = pos.above();
            if (level.getBlockState(above).isAir() && level.getBlockState(above.above()).isAir()) {
                bot.setPos(c.x, pos.getY() + 1.0, c.z);
                st.vy = 0;
                st.stuck = 0;
            } else {
                // cannot reach it right now, try again later
                job.queue.addLast(p);
                st.current = null;
                return;
            }
        } else {
            moveToward(bot, st, bot.position(), 0.2, 0.5); // just gravity
        }

        if (tickCount < st.nextPlace) return;

        double fx = c.x - bot.getX();
        double fz = c.z - bot.getZ();
        float yaw = (float) (Math.toDegrees(Math.atan2(fz, fx)) - 90.0);
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        bot.swing(InteractionHand.MAIN_HAND);

        String cmd = air
                ? "setblock " + p.x() + " " + p.y() + " " + p.z() + " air destroy"
                : "setblock " + p.x() + " " + p.y() + " " + p.z() + " " + p.block();
        try {
            server.getCommands().performPrefixedCommand(
                    server.createCommandSourceStack().withLevel(level).withSuppressedOutput(), cmd);
        } catch (Exception ex) {
            VexBrainMod.LOG.warn("Placing block failed: {}", cmd, ex);
        }
        if (m != null) st.stock.merge(m.key(), -1, Integer::sum);
        job.placed++;
        st.current = null;
        st.nextPlace = tickCount + Math.max(1, cfg.placeDelayTicks);
    }

    private void startRestock(ServerPlayer owner, State st, BuildJob job, Mat m) {
        int remaining = 0;
        if (st.current != null && !isAirId(st.current.block())) {
            Mat cm = materialFor(st.current.block());
            if (cm != null && cm.key().equals(m.key())) remaining++;
        }
        for (Placement q : job.queue) {
            if (isAirId(q.block())) continue;
            Mat qm = materialFor(q.block());
            if (qm != null && qm.key().equals(m.key())) remaining++;
        }
        int share = Math.max(8, remaining / Math.max(1, job.active));
        int units = Math.min(Math.max(8, BrainConfig.get().restockUnits), share);
        int blocks = (int) Math.ceil(units / (double) m.perBlock());

        st.restocking = true;
        st.filter = m.gather();
        st.goalAmount = Math.max(1, blocks);
        st.gathered = 0;
        st.blacklist.clear();
        st.resetWork();
        BrainController.tell(owner, st.name + " is out of " + m.key() + ", going to get more.");
    }

    /** Turn collected items into building stock (1 log = 4 planks). */
    private void absorbHaul(State st) {
        Iterator<ItemStack> it = st.haul.iterator();
        while (it.hasNext()) {
            ItemStack s = it.next();
            String d = s.getItem().getDescriptionId().toLowerCase(Locale.ROOT);
            String name = d.substring(d.lastIndexOf('.') + 1);
            String key = null;
            int per = 1;
            if (name.endsWith("_log")) {
                key = "wood";
                per = 4;
            } else if (name.endsWith("_planks")) {
                key = "wood";
            } else if (name.equals("cobblestone") || name.equals("stone") || name.equals("cobbled_deepslate")) {
                key = "stone";
            } else if (name.equals("sand") || name.equals("red_sand")) {
                key = "sand";
            } else if (name.equals("dirt") || name.equals("grass_block") || name.equals("coarse_dirt")) {
                key = "dirt";
            } else if (name.equals("gravel")) {
                key = "gravel";
            }
            if (key != null) {
                st.stock.merge(key, s.getCount() * per, Integer::sum);
                it.remove();
            }
        }
    }

    private static String idName(String id) {
        String n = id.toLowerCase(Locale.ROOT);
        int br = n.indexOf('[');
        if (br >= 0) n = n.substring(0, br);
        int c = n.indexOf(':');
        if (c >= 0) n = n.substring(c + 1);
        return n;
    }

    private static boolean isAirId(String id) {
        String n = idName(id);
        return n.equals("air") || n.equals("cave_air") || n.equals("void_air");
    }

    private static boolean sameBlock(BlockState here, String id) {
        String d = here.getBlock().getDescriptionId().toLowerCase(Locale.ROOT);
        return d.substring(d.lastIndexOf('.') + 1).equals(idName(id));
    }

    /** What the bots must collect to place this block. null = free (air, torches, etc). */
    private static Mat materialFor(String id) {
        String n = idName(id);
        if (isAirId(id)) return null;
        for (String w : WOODS) if (n.contains(w + "_")) return WOOD;
        if (n.contains("glass") || n.contains("sandstone") || n.equals("sand") || n.equals("red_sand")) return SAND;
        if (n.contains("gravel")) return GRAVEL;
        if (n.contains("dirt") || n.equals("grass_block") || n.equals("coarse_dirt")) return DIRT;
        if (n.contains("stone") || n.contains("brick") || n.contains("andesite") || n.contains("diorite")
                || n.contains("granite") || n.contains("deepslate") || n.contains("tuff")) return STONE;
        return null;
    }

    // [STRIPPED 66 bytes] instant building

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
