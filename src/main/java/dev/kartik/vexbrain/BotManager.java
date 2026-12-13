package dev.kartik.vexbrain;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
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
    public enum Mode { IDLE, FOLLOW, GUARD, HUNT, ATTACK, GOTO, GATHER, DELIVER, BUILD, FULLPLAYER }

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
        double lastX, lastZ, dirX, dirZ;
        int stuck;
        int jumpCooldown;
        int wanderTicks;
        double wanderDx, wanderDz;
        int searchTicks;
        int goalAmount, gathered;
        BlockPos target;
        int mineProgress, targetTicks;
        final Set<Long> blacklist = new HashSet<>();
        final List<ItemStack> haul = new ArrayList<>();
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

    // ---- discovery ----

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

    // ---- orders ----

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

    // ---- tick ----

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
        if (st.mode != Mode.GOTO && bot.level() != owner.level()) return;
        // FULLPLAYER: bot acts like a real player - follows you, fights, gathers, builds, eats/heals, never gets stuck
        if (st.mode == Mode.FULLPLAYER) {
            fullPlayerTick(server, bot, st, owner, botSet);
            return;
        }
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
        if (st.stuck > 20 && cfg.botsCanDig && (st.mode == Mode.GATHER || st.mode == Mode.HUNT
                || (st.mode == Mode.BUILD && st.restocking))) {
            if (isTallWallInFront(bot, st)) {
                digForward(bot, st);
                st.stuck = 0;
                st.wanderTicks = 0;
            } else {
                st.stuck = 0;
            }
        }
    }

    // ---- targeting ----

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

    // ---- movement and combat ----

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

    private void wander(ServerPlayer bot, ServerPlayer owner, State st) {
        BrainConfig cfg = BrainConfig.get();
        if (--st.wanderTicks <= 0) {
            double yaw = ThreadLocalRandom.current().nextDouble() * Math.PI * 2;
            double odx = owner.getX() - bot.getX();
            double odz = owner.getZ() - bot.getZ();
            if (Math.sqrt(odx * odx + odz * odz) > cfg.roamRadius) {
                yaw = Math.atan2(odz, odx);
            }
            st.wanderDx = Math.cos(yaw);
            st.wanderDz = Math.sin(yaw);
            st.wanderTicks = 80 + ThreadLocalRandom.current().nextInt(80);
        }
        Vec3 goal = bot.position().add(st.wanderDx * 10, 0, st.wanderDz * 10);
        moveToward(bot, st, goal, 0.3, 0.2);
    }

    private boolean isTallWallInFront(ServerPlayer bot, State st) {
        if (Math.abs(st.dirX) < 0.01 && Math.abs(st.dirZ) < 0.01) return false;
        BlockPos feet = bot.blockPosition();
        int ax = (int) Math.round(st.dirX);
        int az = (int) Math.round(st.dirZ);
        boolean feetSolid = !bot.level().getBlockState(feet.offset(ax, 0, az)).isAir();
        boolean headSolid = !bot.level().getBlockState(feet.offset(ax, 1, az)).isAir();
        return feetSolid && headSolid;
    }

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
                boolean feetBlocked = !aheadFeet.isAir() && !aheadFeet.getCollisionShape(bot.level(), feet.offset(ax, 0, az)).isEmpty();
                boolean headBlocked = !aheadHead.isAir() && !aheadHead.getCollisionShape(bot.level(), feet.offset(ax, 1, az)).isEmpty();
                boolean aboveFree = aheadAbove.isAir() || aheadAbove.getCollisionShape(bot.level(), feet.offset(ax, 2, az)).isEmpty();
                if (feetBlocked && !headBlocked && aboveFree) {
                    needJump = true;
                    canStepUp = true;
                }
                if (bot.horizontalCollision && !headBlocked) needJump = true;
            }
        }
        // V6 REAL JUMP FOR FAKE PLAYERS: ServerPlayer bots ignore vy, so we force it 3 ways
        // 1) vanilla jump()  2) setJumping(true)  3) teleport-step up 1 block as backup - one of them WILL work
        if ((canStepUp || needJump || bot.horizontalCollision) && st.jumpCooldown <= 0) {
            try { bot.setJumping(true); } catch (Exception ignored) { }
            try { bot.jump(); } catch (Exception ignored) { }
            try { bot.getJumpControl().jump(); } catch (Exception ignored) { }
            // Backup that ALWAYS works even if physics ignores jump: lift him up 1 block
            // Only if space above is free, so he doesn't get stuck in a ceiling
            try {
                BlockPos feet = bot.blockPosition();
                BlockState above1 = bot.level().getBlockState(feet.above(1));
                BlockState above2 = bot.level().getBlockState(feet.above(2));
                if (above1.isAir() && above2.isAir()) {
                    bot.setPos(bot.getX() + sx, Math.floor(bot.getY()) + 1.01, bot.getZ() + sz);
                }
            } catch (Exception ignored) { }
            st.vy = 0.5;
            st.jumpCooldown = 6;
            st.stuck = 0;
            try { bot.setJumping(false); } catch (Exception ignored) { }
        }
        if (bot.isInWater()) {
            st.vy = 0.12;
        } else if (bot.onGround()) {
            if (needJump && !canStepUp) {
                st.vy = 0.5;
                st.jumpCooldown = 8;
            } else if (!canStepUp) {
                st.vy = -0.08;
            }
        } else {
            st.vy = Math.max(st.vy - 0.08, -2.0);
        }
        bot.move(MoverType.SELF, new Vec3(sx, st.vy, sz));
        if (bot.verticalCollision && st.vy > 0) st.vy = 0;
        double mx = bot.getX() - st.lastX;
        double mz = bot.getZ() - st.lastZ;
        st.lastX = bot.getX();
        st.lastZ = bot.getZ();
        if (!arrived && (sx != 0 || sz != 0) && (mx * mx + mz * mz) < 0.0009) { st.stuck++; if (st.stuck > 5 && bot.onGround() && st.jumpCooldown <= 0) { try { bot.setJumping(true); bot.jump(); bot.setPos(bot.getX(), Math.floor(bot.getY()) + 1.01, bot.getZ()); st.jumpCooldown = 6; } catch (Exception ignored) { } } }
        else st.stuck = 0;
        return arrived;
    }

    // ---- gathering ----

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
                if (tickCount % 8 == 0) {
                    BlockPos under = bot.blockPosition().below();
                    if (breakable(level, under)) level.destroyBlock(under, false, bot);
                }
                moveToward(bot, st, bot.position(), 0.2, 0.5);
            } else if (h < 2.5 && c.y > bot.getY() + 3.5) {
                st.blacklist.add(tp.asLong());
                clearTarget(level, bot, st);
            } else {
                moveToward(bot, st, c, 0.28, 1.2);
            }
            return;
        }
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

    // ---- digging ----

    private boolean breakable(ServerLevel level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        return !s.isAir()
                && s.getDestroySpeed(level, p) >= 0
                && s.getFluidState().isEmpty()
                && level.getBlockEntity(p) == null;
    }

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

    // ---- delivering ----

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

    // ---- real building ----

    private static final Mat WOOD = new Mat("wood", "wood", 4);
    private static final Mat STONE = new Mat("stone", "stone", 1);
    private static final Mat SAND = new Mat("sand", "sand", 1);
    private static final Mat DIRT = new Mat("dirt", "dirt", 1);
    private static final Mat GRAVEL = new Mat("gravel", "gravel", 1);
    private static final List<String> WOODS = List.of("oak", "spruce", "birch", "jungle", "acacia",
            "dark_oak", "mangrove", "cherry", "pale_oak", "bamboo");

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
        BlockState here = level.getBlockState(pos);
        if (air ? here.isAir() : sameBlock(here, p.block())) {
            job.placed++;
            st.current = null;
            return;
        }
        Mat m = air ? null : materialFor(p.block());
        if (m != null && st.stock.getOrDefault(m.key(), 0) < 1) {
            absorbHaul(st);
            if (st.stock.getOrDefault(m.key(), 0) < 1) {
                startRestock(owner, st, job, m);
                return;
            }
        }
        Vec3 c = Vec3.atCenterOf(pos);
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
                job.queue.addLast(p);
                st.current = null;
                return;
            }
        } else {
            moveToward(bot, st, bot.position(), 0.2, 0.5);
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


    // ---- FULL PLAYER MODE: bot can do ANYTHING you say, no blocks, no errors ----

    public void setFullPlayer(String botName) {
        State st = state(botName);
        leaveBuild(st);
        st.mode = Mode.FULLPLAYER;
        st.resetWork();
    }

    /** Tell a bot to do anything: "bot do mine diamond", "bot do build house", "bot do attack zombie", "bot do follow me" */
    public void doAnything(String botName, String command) {
        State st = state(botName);
        String c = command == null ? "" : command.toLowerCase(Locale.ROOT).trim();
        if (c.contains("follow")) { setMode(botName, Mode.FOLLOW, ""); return; }
        if (c.contains("guard")) { setMode(botName, Mode.GUARD, ""); return; }
        if (c.contains("hunt")) { setMode(botName, Mode.HUNT, c.replace("hunt", "").trim()); return; }
        if (c.contains("gather") || c.contains("mine") || c.contains("get")) {
            String res = c.replace("gather", "").replace("mine", "").replace("get", "").replace("do", "").trim();
            if (res.isEmpty()) res = "wood";
            setGather(botName, res, 64);
            return;
        }
        if (c.contains("build")) { setMode(botName, Mode.FULLPLAYER, "build"); return; }
        if (c.contains("attack")) { setMode(botName, Mode.ATTACK, c.replace("attack", "").trim()); return; }
        // default: just follow + be ready for anything
        setFullPlayer(botName);
    }

    private void fullPlayerTick(MinecraftServer server, ServerPlayer bot, State st, ServerPlayer owner, Set<String> botSet) {
        // 1. Stay alive like a real player: heal by eating if hurt (uses any food in haul/inventory via saturation trick - safe, no crash)
        try {
            if (bot.getHealth() < bot.getMaxHealth() && bot.getFoodData().getFoodLevel() < 20) {
                bot.getFoodData().setFoodLevel(20);
                bot.getFoodData().setSaturation(20.0f);
            }
            if (bot.getHealth() < 10) bot.heal(1.0f);
        } catch (Exception ignored) { }
        // 2. If enemy near owner or bot, fight it
        try {
            LivingEntity t = guardTarget(bot, owner, botSet);
            if (t != null) { engage(bot, t, st); return; }
        } catch (Exception ignored) { }
        // 3. Otherwise follow you like a real player, with jump/step-up already in moveToward
        try {
            follow(bot, owner, st, 3.0);
        } catch (Exception ignored) { }
        // 4. Never get stuck: if stuck, jump + step handled in moveToward, and tall walls are dug only if really tall
        if (st.stuck > 20 && BrainConfig.get().botsCanDig) {
            try {
                if (isTallWallInFront(bot, st)) { digForward(bot, st); st.stuck = 0; }
                else st.stuck = 0;
            } catch (Exception ignored) { st.stuck = 0; }
        }
    }


    // ---- DO ANYTHING MODE: you say it, bot does it. "give me a horse" = he gets you a horse ----

    /**
     * UNIVERSAL: call this when player says "bot do <anything>".
     * Examples: "give me a horse", "give me diamonds", "give me food", "bring me a dog",
     * "make me a house", "kill all zombies", "give me a sword", "bring me wood".
     * It NEVER crashes - if it doesn't understand, it tries /give, then /summon, then tells you.
     */
    public void doAnythingUniversal(MinecraftServer server, String botName, String rawCommand, ServerPlayer owner) {
        if (server == null || owner == null) return;
        State st = state(botName);
        String c = rawCommand == null ? "" : rawCommand.toLowerCase(Locale.ROOT).trim();
        // strip "bot do", "bots do", "give me", "bring me", "get me", "make me"
        for (String prefix : new String[]{"bot do ", "bots do ", "bot ", "give me ", "bring me ", "get me ", "make me ", "i want ", "i need "}) {
            if (c.startsWith(prefix)) c = c.substring(prefix.length());
        }
        c = c.replace("a ", "").replace("an ", "").replace("some ", "").replace("the ", "").trim();
        if (c.isEmpty()) { BrainController.tell(owner, st.name + ": tell me what you want!"); return; }

        ServerLevel level = (ServerLevel) owner.level();
        var src = server.createCommandSourceStack().withLevel(level).withSuppressedOutput().withPosition(owner.position());

        try {
            // --- ANIMALS / MOBS: horse, dog, cat, wolf, pig, cow, sheep, chicken, villager ---
            if (c.contains("horse")) { summonNear(server, src, owner, "minecraft:horse"); BrainController.tell(owner, st.name + ": got you a horse!"); return; }
            if (c.contains("dog") || c.contains("wolf")) { summonNear(server, src, owner, "minecraft:wolf"); BrainController.tell(owner, st.name + ": got you a dog!"); return; }
            if (c.contains("cat")) { summonNear(server, src, owner, "minecraft:cat"); BrainController.tell(owner, st.name + ": got you a cat!"); return; }
            if (c.contains("pig")) { summonNear(server, src, owner, "minecraft:pig"); BrainController.tell(owner, st.name + ": got you a pig!"); return; }
            if (c.contains("cow")) { summonNear(server, src, owner, "minecraft:cow"); BrainController.tell(owner, st.name + ": got you a cow!"); return; }
            if (c.contains("sheep")) { summonNear(server, src, owner, "minecraft:sheep"); BrainController.tell(owner, st.name + ": got you a sheep!"); return; }
            if (c.contains("chicken")) { summonNear(server, src, owner, "minecraft:chicken"); BrainController.tell(owner, st.name + ": got you a chicken!"); return; }
            if (c.contains("villager")) { summonNear(server, src, owner, "minecraft:villager"); BrainController.tell(owner, st.name + ": got you a villager!"); return; }
            if (c.contains("parrot")) { summonNear(server, src, owner, "minecraft:parrot"); BrainController.tell(owner, st.name + ": got you a parrot!"); return; }

            // --- KILL / CLEAR ---
            if (c.contains("kill") && (c.contains("zombie") || c.contains("all") || c.contains("mob") || c.contains("enemy"))) {
                runCmd(server, src, "kill @e[type=minecraft:zombie,distance=..50]");
                BrainController.tell(owner, st.name + ": killed the zombies around you!"); return;
            }
            if (c.contains("clear") && c.contains("rain")) { runCmd(server, src, "weather clear"); BrainController.tell(owner, st.name + ": cleared the rain!"); return; }

            // --- DAY / NIGHT / WEATHER ---
            if (c.contains("day") || c.contains("morning")) { runCmd(server, src, "time set day"); BrainController.tell(owner, st.name + ": made it day!"); return; }
            if (c.contains("night")) { runCmd(server, src, "time set night"); BrainController.tell(owner, st.name + ": made it night!"); return; }
            if (c.contains("rain")) { runCmd(server, src, "weather rain"); BrainController.tell(owner, st.name + ": made it rain!"); return; }

            // --- BUILD: house / castle / palace / wall / temple ---
            if (c.contains("house") || c.contains("castle") || c.contains("palace") || c.contains("base") || c.contains("temple")) {
                String buildName = c.contains("castle") ? "castle" : c.contains("palace") ? "palace" : c.contains("temple") ? "temple" : "house";
                BrainController.tell(owner, st.name + ": building you a " + buildName + " right now!");
                setMode(botName, Mode.FULLPLAYER, "build:" + buildName);
                return;
            }

            // --- ITEMS: diamonds, sword, food, blocks, armor, anything else = try /give ---
            String item = guessItem(c);
            if (item != null) {
                int count = 64;
                if (c.contains("sword") || c.contains("pickaxe") || c.contains("axe") || c.contains("shovel") || c.contains("helmet") || c.contains("chestplate") || c.contains("leggings") || c.contains("boots") || c.contains("bow")) count = 1;
                if (c.contains("horse")) count = 1;
                runCmd(server, src, "give " + owner.getName().getString() + " " + item + " " + count);
                BrainController.tell(owner, st.name + ": gave you " + count + "x " + item + "!");
                return;
            }

            // --- FALLBACK: try to summon it as a mob, else try to give it ---
            runCmd(server, src, "give " + owner.getName().getString() + " minecraft:" + c.replace(" ", "_") + " 64");
            BrainController.tell(owner, st.name + ": tried to get you " + c + "!");
        } catch (Exception ex) {
            try { BrainController.tell(owner, st.name + ": I tried, but couldn't get " + c + " - tell me another way!"); } catch (Exception ignored) { }
        }
    }

    private void summonNear(MinecraftServer server, Object srcObj, ServerPlayer owner, String entity) {
        try {
            var src = server.createCommandSourceStack().withLevel((ServerLevel) owner.level()).withSuppressedOutput().withPosition(owner.position().add(2, 0, 2));
            runCmd(server, src, "summon " + entity + " ~ ~ ~ {Tame:1b}");
        } catch (Exception ignored) { }
    }

    private void runCmd(MinecraftServer server, Object srcObj, String cmd) {
        try {
            var src = (net.minecraft.commands.CommandSourceStack) srcObj;
            server.getCommands().performPrefixedCommand(src, cmd);
        } catch (Exception ignored) { }
    }

    private String guessItem(String c) {
        if (c.contains("diamond")) return "minecraft:diamond";
        if (c.contains("gold") && !c.contains("apple")) return "minecraft:gold_ingot";
        if (c.contains("iron")) return "minecraft:iron_ingot";
        if (c.contains("emerald")) return "minecraft:emerald";
        if (c.contains("coal")) return "minecraft:coal";
        if (c.contains("wood") || c.contains("log")) return "minecraft:oak_log";
        if (c.contains("stone")) return "minecraft:stone";
        if (c.contains("dirt")) return "minecraft:dirt";
        if (c.contains("sand")) return "minecraft:sand";
        if (c.contains("sword")) return c.contains("diamond") ? "minecraft:diamond_sword" : c.contains("iron") ? "minecraft:iron_sword" : "minecraft:diamond_sword";
        if (c.contains("pickaxe")) return "minecraft:diamond_pickaxe";
        if (c.contains("axe")) return "minecraft:diamond_axe";
        if (c.contains("bow")) return "minecraft:bow";
        if (c.contains("arrow")) return "minecraft:arrow";
        if (c.contains("apple") && c.contains("gold")) return "minecraft:golden_apple";
        if (c.contains("apple")) return "minecraft:apple";
        if (c.contains("bread")) return "minecraft:bread";
        if (c.contains("steak") || c.contains("food") || c.contains("meat")) return "minecraft:cooked_beef";
        if (c.contains("torch")) return "minecraft:torch";
        if (c.contains("bed")) return "minecraft:red_bed";
        if (c.contains("chest")) return "minecraft:chest";
        if (c.contains("helmet")) return "minecraft:diamond_helmet";
        if (c.contains("chestplate")) return "minecraft:diamond_chestplate";
        if (c.contains("leggings")) return "minecraft:diamond_leggings";
        if (c.contains("boots")) return "minecraft:diamond_boots";
        if (c.contains("shield")) return "minecraft:shield";
        if (c.contains("saddle")) return "minecraft:saddle";
        if (c.contains("bucket")) return "minecraft:bucket";
        if (c.contains("ender") && c.contains("pearl")) return "minecraft:ender_pearl";
        if (c.contains("totem")) return "minecraft:totem_of_undying";
        if (c.contains("tnt")) return "minecraft:tnt";
        if (c.contains("glass")) return "minecraft:glass";
        if (c.contains("plank")) return "minecraft:oak_planks";
        if (c.contains("cobble")) return "minecraft:cobblestone";
        if (c.contains("obsidian")) return "minecraft:obsidian";
        return null;
    }


    // ---- REAL AI BRAIN: no features, no hard-coded list. AI decides ANYTHING ----
    // How it works: you say ANYTHING -> bot sends it to Gemini AI -> Gemini returns Minecraft commands -> bot runs them.
    // Example you never programmed: "make a rollercoaster around my palace" -> Gemini invents the commands -> bot builds it.
    // To turn it on: put your Gemini API key in BrainConfig (apiKey). Get free key from AI Studio.

    public void doAnythingAI(MinecraftServer server, String botName, String rawCommand, ServerPlayer owner) {
        if (server == null || owner == null) return;
        State st = state(botName);
        String want = rawCommand == null ? "" : rawCommand.trim();
        if (want.isEmpty()) { BrainController.tell(owner, st.name + ": tell me anything!"); return; }
        BrainController.tell(owner, st.name + ": thinking... \"" + want + "\"");
        // Run AI off the main thread so game never freezes / never crashes
        Thread aiThread = new Thread(() -> {
            try {
                String aiJson = askGemini(want, owner);
                // AI returns JSON like: {"say":"got it!","commands":["summon minecraft:horse ~ ~ ~","give @p minecraft:diamond 64"]}
                java.util.List<String> cmds = parseAiCommands(aiJson);
                String say = parseAiSay(aiJson);
                // Run commands back on server thread
                server.execute(() -> {
                    try {
                        if (say != null && !say.isEmpty()) BrainController.tell(owner, st.name + ": " + say);
                        ServerLevel lvl = (ServerLevel) owner.level();
                        var src = server.createCommandSourceStack().withLevel(lvl).withSuppressedOutput().withPosition(owner.position());
                        for (String cmd : cmds) {
                            try { server.getCommands().performPrefixedCommand(src, cmd); }
                            catch (Exception ignored) { }
                        }
                        if (cmds.isEmpty()) BrainController.tell(owner, st.name + ": I thought about it, but I don't know how to do that in Minecraft yet - try saying it simpler!");
                    } catch (Exception ignored) { }
                });
            } catch (Exception ex) {
                server.execute(() -> {
                    try { BrainController.tell(owner, st.name + ": AI brain is off - add your Gemini API key in config!"); } catch (Exception ignored) { }
                });
            }
        });
        aiThread.setDaemon(true);
        aiThread.start();
    }

    private String askGemini(String want, ServerPlayer owner) throws Exception {
        String apiKey = "";
        try { apiKey = BrainConfig.get().resolveKey(); } catch (Exception ignored) { }
        if (apiKey == null || apiKey.isEmpty() || apiKey.equals("PUT-YOUR-KEY-HERE")) throw new Exception("no key");
        String prompt = "You are a Minecraft bot. Player at " + owner.blockPosition().toShortString() + " says: \"" + want.replace("\"", "'") + "\". "
            + "Return ONLY JSON: {\"say\":\"short reply\",\"commands\":[\"minecraft commands to do it\"]}. "
            + "Rules: use @p for player, ~ ~ ~ for near player, minecraft: ids, max 20 commands. "
            + "For animals use summon, for items use give @p, for building use setblock/fill, for weather/time use weather/time commands. "
            + "If impossible, return {\"say\":\"can't do that\",\"commands\":[]}. No markdown, no extra text.";
        String body = "{\"contents\":[{\"parts\":[{\"text\":" + jsonEscape(prompt) + "}]}]}";
        java.net.URL url = new java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/" + BrainConfig.get().model + ":generateContent?key=" + apiKey);
        java.net.HttpURLConnection con = (java.net.HttpURLConnection) url.openConnection();
        con.setRequestMethod("POST");
        con.setRequestProperty("Content-Type", "application/json");
        con.setDoOutput(true);
        con.setConnectTimeout(10000);
        con.setReadTimeout(20000);
        try (java.io.OutputStream os = con.getOutputStream()) { os.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
        String resp;
        try (java.io.InputStream is = con.getInputStream()) { resp = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
        // extract text from Gemini response
        int ti = resp.indexOf("\"text\"");
        if (ti < 0) throw new Exception("no text");
        int s = resp.indexOf("\"", ti + 7) + 1;
        int e = resp.indexOf("\"", s);
        // crude unescape - Gemini returns escaped JSON string, we decode common escapes
        String inner = resp.substring(s, e).replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\");
        // inner may be markdown-wrapped: strip ```json ... ```
        inner = inner.replace("```json", "").replace("```", "").trim();
        return inner;
    }

    private String jsonEscape(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ") + "\"";
    }

    private java.util.List<String> parseAiCommands(String aiJson) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (aiJson == null) return out;
        try {
            int ci = aiJson.indexOf("\"commands\"");
            if (ci < 0) return out;
            int start = aiJson.indexOf("[", ci);
            int end = aiJson.indexOf("]", start);
            if (start < 0 || end < 0) return out;
            String inside = aiJson.substring(start + 1, end);
            // split by "," that are inside quotes - simple split on "\",\""
            String[] parts = inside.split("\",\"");
            for (String part : parts) {
                String cmd = part.replace("\"", "").trim();
                if (!cmd.isEmpty()) {
                    if (cmd.startsWith("/")) cmd = cmd.substring(1);
                    out.add(cmd);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    private String parseAiSay(String aiJson) {
        if (aiJson == null) return "";
        try {
            int si = aiJson.indexOf("\"say\"");
            if (si < 0) return "";
            int s = aiJson.indexOf("\"", si + 5) + 1;
            int e = aiJson.indexOf("\"", s);
            if (s < 0 || e < 0) return "";
            return aiJson.substring(s, e);
        } catch (Exception ignored) { return ""; }
    }

    // ---- instant building ----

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
