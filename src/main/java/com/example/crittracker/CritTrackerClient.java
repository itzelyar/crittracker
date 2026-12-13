package com.example.crittracker;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Fontpackage com.example.crittracker;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class CritTrackerClient implements ClientModInitializer {

    private static final String MOD_TITLE = "Elyar sword helper tool's";

    // ---- Chat prefixes (one per kind of message) ----
    private static final String PREFIX_CRIT = "[Crit Counter] ";
    private static final String PREFIX_COMBO = "[Combo] ";
    private static final String PREFIX_HIT = "[Longest Hit] ";
    private static final String PREFIX_STYLE = "[Play Style] ";
    private static final String PREFIX_TOP = "[Top 5] ";
    private static final String PREFIX_RESET = "[Reset] ";

    private static final int KILL_CREDIT_TICKS = 200;       // a kill counts if you hit them in the last 10s
    private static final int IDLE_FORGET_TICKS = 1200;      // forget a player after 60s without hits
    private static final float FORGET_DISTANCE = 100.0f;    // forget a player 100+ blocks away
    private static final int MISSING_FORGET_TICKS = 100;    // forget a player out of view for 5s
    private static final int VANISH_KILL_TICKS = 60;        // vanish/teleport within 3s of your hit
    private static final int COMBO_TIMEOUT_TICKS = 60;      // combo resets after 3s without a hit
    private static final double VICTIM_TELEPORT_BLOCKS = 60.0; // they jump this far in one tick = sent away
    private static final double SELF_TELEPORT_BLOCKS = 50.0;   // you jump this far in one tick = new lobby

    // ---- Playstyle rules ----
    private static final float CLOSE_RANGE = 4.5f;           // swings only count as misses inside this range
    private static final float HIT_ATTRIBUTION_RANGE = 6.0f; // damage you take is blamed on a fighter this close
    private static final int MIN_COMBO_LENGTH = 3;           // a combo is at least 3 hits in a row
    private static final int CRIT_SPAMMER_MORE_THAN = 10;    // more than 10 crits = Crit Spammer
    private static final int COMBO_MASTER_MIN_HITS = 10;     // 10+ hits inside combos = Combo Master
    private static final int WHIFFER_MIN_MISSES = 5;         // 5+ close-range misses = Whiffer
    private static final int FLAWLESS_MIN_SWINGS = 3;        // need at least 3 close swings to be "flawless"
    // 1 to 4 close-range misses = Sharp Aim. No Crit Spammer / Combo Master = Trader.

    private static final int LEADERBOARD_SIZE = 5;
    private static final int MIN_RECORD_COMBO = 2;           // combos shorter than this are not ranked

    // ---- Settings (saved to config/crit-counter.properties) ----
    private static boolean killMessage = true;     // menu: "Crit Counter"
    private static boolean showOppCrits = true;    // menu: "Opponent Crit Counter"
    private static boolean showCombo = true;
    private static boolean showHit = true;
    private static boolean showStyle = true;
    private static boolean showOppStyle = true;
    private static boolean trackLeaderboard = true;

    // ---- Stats (reset on death and whenever the server/lobby/world changes) ----
    private static double longestHit = 0;
    private static int longestCombo = 0;
    private static int currentCombo = 0;
    private static UUID comboTarget = null;
    private static long lastComboHitTick = 0;

    /** Everything tracked about one fight (you vs one opponent). Removed when the fight ends. */
    private static final class HitData {
        UUID uuid;
        String name;
        long lastHitTick;
        long missingSince = -1;
        Vec3 lastPos;

        // You
        int crits;
        int hits;
        int closeSwings;
        int myRun;
        int bestRun;
        long myRunTick;
        int myComboHits;

        // Opponent
        int oppCrits;
        int oppHits;
        int oppCloseSwings;
        int oppRun;
        long oppRunTick;
        int oppComboHits;
        boolean oppLastSwinging;
        int oppLastSwingTime;
        double oppLastY = Double.NaN;
        boolean oppDescended;
    }

    // ---- Leaderboard data (saved to config/crit-counter-stats.json) ----
    private static final class Entry {
        String name = "";
        String uuid = "";
        int value;
        String date = "";
    }

    private static final class LeaderboardData {
        List<Entry> crits = new ArrayList<>();
        List<Entry> combos = new ArrayList<>();
        List<Entry> flawless = new ArrayList<>();
        Map<String, Entry> victims = new HashMap<>();
        int totalKills;
        int flawlessCount;
    }

    private static LeaderboardData stats = new LeaderboardData();

    private static final Map<UUID, HitData> tracked = new HashMap<>();
    private static long tickCounter = 0;
    private static KeyMapping menuKey;

    private Object lastLevel = null;
    private float lastHealth = -1f;
    private boolean wasDead = false;
    private Vec3 lastSelfPos = null;
    private boolean lastSwinging = false;
    private int lastSwingTime = 0;

    @Override
    public void onInitializeClient() {
        loadConfig();
        loadStats();

        // Keybind that opens the menu (default K, changeable in Controls)
        KeyMapping.Category category =
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("crittracker", "main"));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "Open Elyar sword helper tool's menu",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                category));

        // Client-side commands: /critcounter top, /critcounter reset, /cctop
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> {
            dispatcher.register(ClientCommands.literal("critcounter")
                    .then(ClientCommands.literal("top").executes(ctx -> {
                        printLeaderboard();
                        return 1;
                    }))
                    .then(ClientCommands.literal("reset").executes(ctx -> {
                        LocalPlayer p = Minecraft.getInstance().player;
                        if (p != null) {
                            sendMessage(p, PREFIX_TOP, ChatFormatting.RED,
                                    "This wipes your whole leaderboard. Type /critcounter reset confirm to do it.");
                        }
                        return 1;
                    }).then(ClientCommands.literal("confirm").executes(ctx -> {
                        resetLeaderboard();
                        return 1;
                    }))));
            dispatcher.register(ClientCommands.literal("cctop").executes(ctx -> {
                printLeaderboard();
                return 1;
            }));
        });

        // 1. Record your attacks on other players
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!level.isClientSide()) return InteractionResult.PASS;

            LocalPlayer self = Minecraft.getInstance().player;
            if (self == null || player != self) return InteractionResult.PASS;
            if (!(entity instanceof Player target) || target == self || isOut(target)) {
                return InteractionResult.PASS;
            }

            UUID id = target.getUUID();

            HitData d = tracked.computeIfAbsent(id, k -> new HitData());
            d.uuid = id;
            d.name = target.getName().getString();
            d.lastHitTick = tickCounter;
            d.hits++;
            if (isCrit(self)) d.crits++;

            // Your hit ends their combo on you; it extends your own run on them
            endOppRun(d);
            d.myRun++;
            if (d.myRun > d.bestRun) d.bestRun = d.myRun;
            d.myRunTick = tickCounter;

            // Longest hit: distance from your eyes to the closest point of their hitbox
            double dist = Math.sqrt(target.getBoundingBox().distanceToSqr(self.getEyePosition()));
            if (dist > longestHit) longestHit = dist;

            // Longest combo: hits in a row on the same player
            if (!id.equals(comboTarget) || tickCounter - lastComboHitTick > COMBO_TIMEOUT_TICKS) {
                currentCombo = 0;
            }
            comboTarget = id;
            currentCombo++;
            lastComboHitTick = tickCounter;
            if (currentCombo > longestCombo) longestCombo = currentCombo;

            return InteractionResult.PASS; // never cancel the attack
        });

        // 2. Every tick
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickCounter++;

            while (menuKey.consumeClick()) {
                openScreen(new MenuScreen());
            }

            // New world object = switched server/lobby, dimension change, joined or left a server
            if (client.level != lastLevel) {
                resetStats();
                lastLevel = client.level;
                lastHealth = -1f;
                lastSelfPos = null;
            }
            if (client.level == null || client.player == null) return;
            LocalPlayer me = client.player;

            // Teleported very far in one tick = sent to another lobby/spawn
            Vec3 myPos = me.position();
            if (lastSelfPos != null && myPos.distanceTo(lastSelfPos) > SELF_TELEPORT_BLOCKS) {
                resetStats();
            }
            lastSelfPos = myPos;

            // Health including absorption hearts, so golden apple hearts count as damage too
            float hp = me.getHealth() + me.getAbsorptionAmount();
            double lost = (lastHealth >= 0 && hp < lastHealth - 0.001f) ? (lastHealth - hp) : 0;
            lastHealth = hp;

            // You died: reset everything
            boolean dead = me.isDeadOrDying();
            if (dead && !wasDead) resetStats();
            wasDead = dead;
            if (dead) return;

            // Did you start a new swing this tick?
            boolean mySwinging = me.swinging;
            int mySwingTime = me.swingTime;
            boolean mySwingStarted = mySwinging && (!lastSwinging || mySwingTime < lastSwingTime);
            lastSwinging = mySwinging;
            lastSwingTime = mySwingTime;

            // Damage you took: breaks your combos, and counts as a hit from the nearest fighter
            if (lost > 0) {
                currentCombo = 0;
                HitData src = null;
                Player srcPlayer = null;
                double best = HIT_ATTRIBUTION_RANGE;
                for (Map.Entry<UUID, HitData> e : tracked.entrySet()) {
                    Player opp = client.level.getPlayerByUUID(e.getKey());
                    if (opp == null) continue;
                    double dd = opp.distanceTo(me);
                    if (dd <= best) {
                        best = dd;
                        src = e.getValue();
                        srcPlayer = opp;
                    }
                }
                if (src != null) {
                    endMyRun(src); // they hit you, so your combo on them is over
                    src.oppHits++;
                    src.oppRun++;
                    src.oppRunTick = tickCounter;
                    // Their crits are needed for the "Opponent Crit Counter" and for their playstyle
                    if ((showOppCrits || showOppStyle) && isOpponentCrit(srcPlayer, src)) src.oppCrits++;
                }
            }
            if (currentCombo > 0 && tickCounter - lastComboHitTick > COMBO_TIMEOUT_TICKS) currentCombo = 0;

            if (tracked.isEmpty()) return;

            Iterator<Map.Entry<UUID, HitData>> it = tracked.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, HitData> entry = it.next();
                HitData d = entry.getValue();
                Player victim = client.level.getPlayerByUUID(entry.getKey());

                // Combos that went quiet for 3 seconds are over
                if (d.myRun > 0 && tickCounter - d.myRunTick > COMBO_TIMEOUT_TICKS) endMyRun(d);
                if (d.oppRun > 0 && tickCounter - d.oppRunTick > COMBO_TIMEOUT_TICKS) endOppRun(d);

                if (victim != null) {
                    d.missingSince = -1;

                    // Your close-range swings
                    if (mySwingStarted && victim.distanceTo(me) <= CLOSE_RANGE) d.closeSwings++;

                    // Their close-range swings
                    boolean vSwinging = victim.swinging;
                    int vSwingTime = victim.swingTime;
                    if (vSwinging && (!d.oppLastSwinging || vSwingTime < d.oppLastSwingTime)
                            && victim.distanceTo(me) <= CLOSE_RANGE) {
                        d.oppCloseSwings++;
                    }
                    d.oppLastSwinging = vSwinging;
                    d.oppLastSwingTime = vSwingTime;

                    // Are they falling (needed for their crits)?
                    double vy = victim.getY();
                    if (victim.onGround()) {
                        d.oppDescended = false;
                    } else if (!Double.isNaN(d.oppLastY) && vy < d.oppLastY - 0.003) {
                        d.oppDescended = true;
                    }
                    d.oppLastY = vy;

                    Vec3 vp = victim.position();
                    boolean sentAway = d.lastPos != null
                            && vp.distanceTo(d.lastPos) > VICTIM_TELEPORT_BLOCKS
                            && tickCounter - d.lastHitTick <= VANISH_KILL_TICKS;
                    d.lastPos = vp;

                    if (isOut(victim)) {
                        // 0 hearts, dead, or switched to spectator
                        if (tickCounter - d.lastHitTick <= KILL_CREDIT_TICKS) announceKill(me, d);
                        it.remove(); // reset all counters for this fight
                    } else if (sentAway) {
                        if (d.crits > 0) announceKill(me, d);
                        it.remove();
                    } else if (victim.distanceTo(me) >= FORGET_DISTANCE
                            || tickCounter - d.lastHitTick > IDLE_FORGET_TICKS) {
                        it.remove(); // fight over, no message
                    }
                } else if (tickCounter - d.lastHitTick <= VANISH_KILL_TICKS) {
                    // Despawned right after your hit (some servers remove players instead of killing them)
                    if (d.crits > 0) announceKill(me, d);
                    it.remove();
                } else {
                    if (d.missingSince < 0) d.missingSince = tickCounter;
                    if (tickCounter - d.missingSince > MISSING_FORGET_TICKS) it.remove();
                }
            }
        });

        // 3. Clear everything when you leave or join a server (including proxy lobby switches)
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> resetStats());
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> resetStats());
    }

    private static void openScreen(Screen screen) {
        Minecraft.getInstance().gui.setScreen(screen);
    }

    /** Clears the current fights and the session records (longest combo / longest hit). */
    private static void resetStats() {
        longestHit = 0;
        longestCombo = 0;
        currentCombo = 0;
        comboTarget = null;
        tracked.clear();
    }

    private static void resetSettings() {
        killMessage = true;
        showOppCrits = true;
        showCombo = true;
        showHit = true;
        showStyle = true;
        showOppStyle = true;
        trackLeaderboard = true;
        saveConfig();
    }

    private static void endMyRun(HitData d) {
        if (d.myRun >= MIN_COMBO_LENGTH) d.myComboHits += d.myRun;
        d.myRun = 0;
    }

    private static void endOppRun(HitData d) {
        if (d.oppRun >= MIN_COMBO_LENGTH) d.oppComboHits += d.oppRun;
        d.oppRun = 0;
    }

    /** A player is "out" at 0 hearts, when dying, or when switched to spectator mode. */
    private static boolean isOut(Player p) {
        return p.isDeadOrDying() || p.getHealth() <= 0.0F || p.isSpectator();
    }

    private static boolean isCrit(LocalPlayer p) {
        return p.fallDistance > 0.0
                && !p.onGround()
                && !p.onClimbable()
                && !p.isInWater()
                && !p.hasEffect(MobEffects.BLINDNESS)
                && !p.hasEffect(MobEffects.SLOW_FALLING)
                && !p.isPassenger();
    }

    /** Estimate: the opponent was in the air and falling when they hit you. */
    private static boolean isOpponentCrit(Player p, HitData d) {
        return !p.onGround()
                && d.oppDescended
                && !p.onClimbable()
                && !p.isInWater()
                && !p.hasEffect(MobEffects.BLINDNESS)
                && !p.isPassenger();
    }

    // ---- Playstyles ----
    private static String primaryStyle(int crits, int comboHits) {
        if (crits > CRIT_SPAMMER_MORE_THAN) return "Crit Spammer";
        if (comboHits >= COMBO_MASTER_MIN_HITS) return "Combo Master";
        return "Trader";
    }

    /** Returns null when no accuracy tag applies. */
    private static String accuracyStyle(int closeSwings, int hitsLanded) {
        int swings = Math.max(closeSwings, hitsLanded);
        int misses = swings - hitsLanded;
        if (misses >= WHIFFER_MIN_MISSES) return "Whiffer";
        if (misses == 0) return swings >= FLAWLESS_MIN_SWINGS ? "Flawless Aim" : null;
        return "Sharp Aim";
    }

    private static String describeStyle(int crits, int comboHits, int closeSwings, int hitsLanded) {
        String primary = primaryStyle(crits, comboHits);
        String accuracy = accuracyStyle(closeSwings, hitsLanded);
        return accuracy == null ? primary : primary + ", " + accuracy;
    }

    private static void announceKill(LocalPlayer player, HitData d) {
        // Count any combo still going when the fight ends
        endMyRun(d);
        endOppRun(d);

        if (killMessage) {
            sendMessage(player, PREFIX_CRIT, ChatFormatting.GOLD,
                    "You killed " + d.name + " with " + d.crits + " critical hits!");
        }
        if (showOppCrits) {
            sendMessage(player, PREFIX_CRIT, ChatFormatting.GOLD,
                    d.name + " landed " + d.oppCrits + " critical hits on you");
        }
        if (showCombo) {
            sendMessage(player, PREFIX_COMBO, ChatFormatting.AQUA, "Longest combo: " + longestCombo);
        }
        if (showHit) {
            sendMessage(player, PREFIX_HIT, ChatFormatting.GREEN,
                    String.format(Locale.ROOT, "Longest hit: %.2f blocks", longestHit));
        }
        if (showStyle) {
            StringBuilder sb = new StringBuilder();
            sb.append("You: ").append(describeStyle(d.crits, d.myComboHits, d.closeSwings, d.hits));
            if (showOppStyle) {
                sb.append(" | ").append(d.name).append(": ")
                        .append(describeStyle(d.oppCrits, d.oppComboHits, d.oppCloseSwings, d.oppHits));
            }
            sendMessage(player, PREFIX_STYLE, ChatFormatting.LIGHT_PURPLE, sb.toString());
        }
        if (trackLeaderboard) recordFight(d);
    }

    private static void sendMessage(LocalPlayer player, String prefix, ChatFormatting color, String text) {
        Component msg = Component.literal(prefix).withStyle(color)
                .append(Component.literal(text).withStyle(ChatFormatting.WHITE));
        player.sendSystemMessage(msg); // local chat only, nothing goes to the server
    }

    private static void sendReset(String text) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null) sendMessage(p, PREFIX_RESET, ChatFormatting.RED, text);
    }

    // ---- Leaderboard ----
    private static Path statsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("crit-counter-stats.json");
    }

    private static void loadStats() {
        Path f = statsFile();
        if (!Files.exists(f)) return;
        try (BufferedReader r = Files.newBufferedReader(f)) {
            LeaderboardData loaded = new Gson().fromJson(r, LeaderboardData.class);
            if (loaded != null) {
                if (loaded.crits == null) loaded.crits = new ArrayList<>();
                if (loaded.combos == null) loaded.combos = new ArrayList<>();
                if (loaded.flawless == null) loaded.flawless = new ArrayList<>();
                if (loaded.victims == null) loaded.victims = new HashMap<>();
                stats = loaded;
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void saveStats() {
        try (BufferedWriter w = Files.newBufferedWriter(statsFile())) {
            new GsonBuilder().setPrettyPrinting().create().toJson(stats, w);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void addTop(List<Entry> list, HitData d, int value, String date) {
        Entry e = new Entry();
        e.name = d.name;
        e.uuid = d.uuid == null ? "" : d.uuid.toString();
        e.value = value;
        e.date = date;
        list.add(e);
        list.sort((a, b) -> Integer.compare(b.value, a.value));
        while (list.size() > LEADERBOARD_SIZE) list.remove(list.size() - 1);
    }

    /** Called when a fight ends in a win. */
    private static void recordFight(HitData d) {
        String date = LocalDate.now().toString();
        String uuid = d.uuid == null ? "" : d.uuid.toString();

        stats.totalKills++;
        Entry victim = stats.victims.computeIfAbsent(uuid.isEmpty() ? d.name : uuid, k -> new Entry());
        victim.name = d.name;
        victim.uuid = uuid;
        victim.value++;
        victim.date = date;

        if (d.crits > 0) addTop(stats.crits, d, d.crits, date);
        if (d.bestRun >= MIN_RECORD_COMBO) addTop(stats.combos, d, d.bestRun, date);
        if ("Flawless Aim".equals(accuracyStyle(d.closeSwings, d.hits))) {
            stats.flawlessCount++;
            addTop(stats.flawless, d, d.hits, date);
        }
        saveStats();
    }

    private static void resetLeaderboard() {
        stats = new LeaderboardData();
        saveStats();
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null) sendMessage(p, PREFIX_TOP, ChatFormatting.RED, "Leaderboard reset.");
    }

    /** The players you have beaten most often, best first. */
    private static List<Entry> topVictims() {
        List<Entry> beaten = new ArrayList<>(stats.victims.values());
        beaten.sort((a, b) -> Integer.compare(b.value, a.value));
        while (beaten.size() > LEADERBOARD_SIZE) beaten.remove(beaten.size() - 1);
        return beaten;
    }

    private static void printLeaderboard() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE, "Most crits in a fight");
        printEntries(p, stats.crits, "crits");

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE, "Longest combo");
        printEntries(p, stats.combos, "hits");

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE,
                "Wins: " + stats.totalKills + " total (most beaten players)");
        List<Entry> beaten = topVictims();
        if (beaten.isEmpty()) {
            sendMessage(p, "  ", ChatFormatting.GRAY, "No records yet");
        } else {
            for (int i = 0; i < beaten.size(); i++) {
                Entry e = beaten.get(i);
                sendMessage(p, "  ", ChatFormatting.GRAY,
                        (i + 1) + ". " + e.name + " - " + e.value + " wins (last " + e.date + ")");
            }
        }

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE,
                "Flawless Aim fights: " + stats.flawlessCount + " total (most hits landed)");
        printEntries(p, stats.flawless, "hits");
    }

    private static void printEntries(LocalPlayer p, List<Entry> list, String unit) {
        if (list.isEmpty()) {
            sendMessage(p, "  ", ChatFormatting.GRAY, "No records yet");
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            sendMessage(p, "  ", ChatFormatting.GRAY,
                    (i + 1) + ". " + e.value + " " + unit + " - " + e.name + " (" + e.date + ")");
        }
    }

    // ---- Config ----
    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("crit-counter.properties");
    }

    private static void loadConfig() {
        Path f = configFile();
        if (!Files.exists(f)) return;
        try (InputStream in = Files.newInputStream(f)) {
            Properties p = new Properties();
            p.load(in);
            killMessage = Boolean.parseBoolean(p.getProperty("killMessage", "true"));
            showOppCrits = Boolean.parseBoolean(p.getProperty("showOppCrits", "true"));
            showCombo = Boolean.parseBoolean(p.getProperty("showCombo", "true"));
            showHit = Boolean.parseBoolean(p.getProperty("showHit", "true"));
            showStyle = Boolean.parseBoolean(p.getProperty("showStyle", "true"));
            showOppStyle = Boolean.parseBoolean(p.getProperty("showOppStyle", "true"));
            trackLeaderboard = Boolean.parseBoolean(p.getProperty("trackLeaderboard", "true"));
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("killMessage", String.valueOf(killMessage));
        p.setProperty("showOppCrits", String.valueOf(showOppCrits));
        p.setProperty("showCombo", String.valueOf(showCombo));
        p.setProperty("showHit", String.valueOf(showHit));
        p.setProperty("showStyle", String.valueOf(showStyle));
        p.setProperty("showOppStyle", String.valueOf(showOppStyle));
        p.setProperty("trackLeaderboard", String.valueOf(trackLeaderboard));
        try (OutputStream out = Files.newOutputStream(configFile())) {
            p.store(out, MOD_TITLE);
        } catch (IOException ignored) {
        }
    }

    // ---- Menus ----

    /** One clickable line in a menu: a checkbox toggle, or a plain action. */
    private static final class Row {
        final String label;
        final BooleanSupplier get;     // null for an action row
        final Consumer<Boolean> set;
        final Runnable action;
        final int color;               // text color of an action row

        private Row(String label, BooleanSupplier get, Consumer<Boolean> set, Runnable action, int color) {
            this.label = label;
            this.get = get;
            this.set = set;
            this.action = action;
            this.color = color;
        }

        static Row toggle(String label, BooleanSupplier get, Consumer<Boolean> set) {
            return new Row(label, get, set, null, 0xFFFFFFFF);
        }

        static Row action(String label, Runnable action) {
            return new Row(label, null, null, action, 0xFFFFD166);
        }

        static Row danger(String label, Runnable action) {
            return new Row(label, null, null, action, 0xFFFF5555);
        }
    }

    /** Shared look for the K menu and the Resets screen: a dark panel with a list of rows. */
    private abstract static class RowScreen extends Screen {

        private static final int HEADER_H = 34;
        private static final int ROW_H = 20;
        private static final int PAD = 12;

        private final String headerText;
        private final int panelW;
        private final List<Row> rows = new ArrayList<>();
        protected String footer = "";
        private int px;
        private int py;
        private int ph;

        protected RowScreen(String headerText, int panelW) {
            super(Component.literal(headerText));
            this.headerText = headerText;
            this.panelW = panelW;
        }

        protected abstract List<Row> buildRows();

        @Override
        protected void init() {
            layout();
        }

        /** Rebuilds the rows (so labels reflect the current state) and recomputes the panel size. */
        protected void layout() {
            rows.clear();
            rows.addAll(buildRows());
            int footerH = footer.isEmpty() ? 0 : 14;
            ph = HEADER_H + rows.size() * ROW_H + PAD + footerH;
            px = (this.width - panelW) / 2;
            py = (this.height - ph) / 2;
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
            Font font = Minecraft.getInstance().font;

            g.fill(0, 0, this.width, this.height, 0x88000000);                    // dim the game
            g.fill(px, py, px + panelW, py + ph, 0xF0161B22);                     // panel
            g.fill(px, py, px + panelW, py + 1, 0xFF3A4252);                      // border
            g.fill(px, py + ph - 1, px + panelW, py + ph, 0xFF3A4252);
            g.fill(px, py, px + 1, py + ph, 0xFF3A4252);
            g.fill(px + panelW - 1, py, px + panelW, py + ph, 0xFF3A4252);

            int titleX = px + (panelW - font.width(headerText)) / 2;
            g.text(font, headerText, titleX, py + 10, 0xFFFFD166, true);
            g.fill(px + PAD, py + HEADER_H - 6, px + panelW - PAD, py + HEADER_H - 5, 0xFFFFD166);

            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                int ry = py + HEADER_H + i * ROW_H;
                boolean hover = mouseX >= px && mouseX < px + panelW && mouseY >= ry && mouseY < ry + ROW_H;
                if (hover) g.fill(px + 4, ry, px + panelW - 4, ry + ROW_H, 0x30FFFFFF);

                if (row.get != null) {
                    boolean on = row.get.getAsBoolean();
                    int bx = px + PAD;
                    int by = ry + 4;
                    g.fill(bx, by, bx + 12, by + 12, 0xFF5A6478);
                    g.fill(bx + 1, by + 1, bx + 11, by + 11, on ? 0xFF3DDC84 : 0xFF0E1116);
                    g.text(font, row.label, bx + 20, ry + 6, 0xFFFFFFFF, true);
                } else {
                    g.text(font, row.label, px + PAD, ry + 6, row.color, true);
                }
            }

            if (!footer.isEmpty()) {
                g.text(font, footer, px + PAD, py + HEADER_H + rows.size() * ROW_H + 6, 0xFF3DDC84, true);
            }
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (event.button() == 0) {
                double mx = event.x();
                double my = event.y();
                for (int i = 0; i < rows.size(); i++) {
                    int ry = py + HEADER_H + i * ROW_H;
                    if (mx >= px && mx < px + panelW && my >= ry && my < ry + ROW_H) {
                        Row row = rows.get(i);
                        if (row.get != null) {
                            row.set.accept(!row.get.getAsBoolean());
                            saveConfig();
                        } else if (row.action != null) {
                            row.action.run();
                        }
                        layout(); // refresh labels after the click
                        return true;
                    }
                }
            }
            return super.mouseClicked(event, doubleClick);
        }
    }

    /** The main menu that opens with the K key. */
    private static final class MenuScreen extends RowScreen {

        MenuScreen() {
            super(MOD_TITLE, 250);
        }

        @Override
        protected List<Row> buildRows() {
            List<Row> r = new ArrayList<>();
            r.add(Row.toggle("Crit Counter", () -> killMessage, v -> killMessage = v));
            r.add(Row.toggle("Opponent Crit Counter", () -> showOppCrits, v -> showOppCrits = v));
            r.add(Row.toggle("Longest combo", () -> showCombo, v -> showCombo = v));
            r.add(Row.toggle("Longest hit", () -> showHit, v -> showHit = v));
            r.add(Row.toggle("Playstyle detection", () -> showStyle, v -> showStyle = v));
            r.add(Row.toggle("Show opponent's style", () -> showOppStyle, v -> showOppStyle = v));
            r.add(Row.toggle("Leaderboard tracking", () -> trackLeaderboard, v -> trackLeaderboard = v));
            r.add(Row.action("Leaderboard", () -> openScreen(new LeaderboardScreen())));
            r.add(Row.action("Resets", () -> openScreen(new ResetsScreen())));
            return r;
        }
    }

    /** All reset options. Every reset needs a second click to confirm. */
    private static final class ResetsScreen extends RowScreen {

        private int pending = -1; // which reset is waiting for its confirming click

        ResetsScreen() {
            super("Resets", 290);
        }

        @Override
        protected List<Row> buildRows() {
            List<Row> r = new ArrayList<>();
            r.add(resetRow(0, "Reset leaderboard", () -> {
                resetLeaderboard();
            }, "Leaderboard reset."));
            r.add(resetRow(1, "Reset current fight counts", () -> {
                resetStats();
                sendReset("Current fight counts reset.");
            }, "Current fight counts reset."));
            r.add(resetRow(2, "Reset settings to default", () -> {
                resetSettings();
                sendReset("Settings reset to default.");
            }, "Settings reset to default."));
            r.add(resetRow(3, "Reset all", () -> {
                resetSettings();
                resetStats();
                resetLeaderboard();
                sendReset("Everything reset.");
            }, "Everything reset."));
            r.add(Row.action("Back", () -> openScreen(new MenuScreen())));
            return r;
        }

        private Row resetRow(int id, String label, Runnable doIt, String doneText) {
            if (pending == id) {
                return Row.danger("Click again to confirm: " + label, () -> {
                    pending = -1;
                    doIt.run();
                    footer = doneText;
                });
            }
            return Row.action(label, () -> {
                pending = id;
                footer = "";
            });
        }
    }

    /** Top 5 records for every category. */
    private static final class LeaderboardScreen extends Screen {

        private static final int HEADER_H = 34;
        private static final int LINE_H = 11;
        private static final int PAD = 12;
        private static final int CATEGORY_H = 6 * LINE_H + 6; // title + 5 lines
        private static final int BACK_H = 18;

        private int px;
        private int py;
        private int pw;
        private int ph;

        LeaderboardScreen() {
            super(Component.literal("Leaderboard"));
        }

        @Override
        protected void init() {
            pw = Math.min(430, this.width - 16);
            ph = HEADER_H + 2 * CATEGORY_H + BACK_H + 20;
            px = (this.width - pw) / 2;
            py = (this.height - ph) / 2;
        }

        private static String fit(Font font, String text, int maxWidth) {
            String s = text;
            while (s.length() > 1 && font.width(s) > maxWidth) s = s.substring(0, s.length() - 1);
            return s;
        }

        private void drawCategory(GuiGraphicsExtractor g, Font font, int x, int y, int w,
                                  String title, List<String> lines) {
            g.text(font, fit(font, title, w), x, y, 0xFFFFD166, true);
            if (lines.isEmpty()) {
                g.text(font, "No records yet", x, y + LINE_H, 0xFF8A93A6, true);
                return;
            }
            for (int i = 0; i < lines.size(); i++) {
                g.text(font, fit(font, lines.get(i), w), x, y + (i + 1) * LINE_H, 0xFFFFFFFF, true);
            }
        }

        private static List<String> entryLines(List<Entry> list, String unit) {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < list.size() && i < LEADERBOARD_SIZE; i++) {
                Entry e = list.get(i);
                out.add((i + 1) + ". " + e.value + " " + unit + " - " + e.name + " " + e.date);
            }
            return out;
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
            Font font = Minecraft.getInstance().font;

            g.fill(0, 0, this.width, this.height, 0x88000000);                    // dim the game
            g.fill(px, py, px + pw, py + ph, 0xF0161B22);                         // panel
            g.fill(px, py, px + pw, py + 1, 0xFF3A4252);                          // border
            g.fill(px, py + ph - 1, px + pw, py + ph, 0xFF3A4252);
            g.fill(px, py, px + 1, py + ph, 0xFF3A4252);
            g.fill(px + pw - 1, py, px + pw, py + ph, 0xFF3A4252);

            String title = "Leaderboard (Top " + LEADERBOARD_SIZE + ")";
            g.text(font, title, px + (pw - font.width(title)) / 2, py + 10, 0xFFFFD166, true);
            g.fill(px + PAD, py + HEADER_H - 6, px + pw - PAD, py + HEADER_H - 5, 0xFFFFD166);

            int colW = (pw - 3 * PAD) / 2;
            int leftX = px + PAD;
            int rightX = px + PAD + colW + PAD;
            int topY = py + HEADER_H;
            int bottomY = topY + CATEGORY_H;

            drawCategory(g, font, leftX, topY, colW, "Most Crits (one fight)", entryLines(stats.crits, "crits"));
            drawCategory(g, font, rightX, topY, colW, "Longest Combo", entryLines(stats.combos, "hits"));

            List<String> winLines = new ArrayList<>();
            List<Entry> beaten = topVictims();
            for (int i = 0; i < beaten.size(); i++) {
                Entry e = beaten.get(i);
                winLines.add((i + 1) + ". " + e.name + " - " + e.value + " wins " + e.date);
            }
            drawCategory(g, font, leftX, bottomY, colW, "Wins (" + stats.totalKills + " total)", winLines);
            drawCategory(g, font, rightX, bottomY, colW,
                    "Flawless Aim fights (" + stats.flawlessCount + " total)", entryLines(stats.flawless, "hits"));

            // Back button
            int bx = px + PAD;
            int by = py + ph - BACK_H - 8;
            int bw = pw - 2 * PAD;
            boolean hover = mouseX >= bx && mouseX < bx + bw && mouseY >= by && mouseY < by + BACK_H;
            g.fill(bx, by, bx + bw, by + BACK_H, hover ? 0x50FFFFFF : 0x30FFFFFF);
            g.text(font, "Back", bx + (bw - font.width("Back")) / 2, by + 5, 0xFFFFD166, true);
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (event.button() == 0) {
                int bx = px + PAD;
                int by = py + ph - BACK_H - 8;
                int bw = pw - 2 * PAD;
                double mx = event.x();
                double my = event.y();
                if (mx >= bx && mx < bx + bw && my >= by && my < by + BACK_H) {
                    openScreen(new MenuScreen());
                    return true;
                }
            }
            return super.mouseClicked(event, doubleClick);
        }
    }
}
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class CritTrackerClient implements ClientModInitializer {

    private static final String MOD_TITLE = "Elyar sword helper tool's";

    // ---- Chat prefixes (one per kind of message) ----
    private static final String PREFIX_CRIT = "[Crit Counter] ";
    private static final String PREFIX_COMBO = "[Combo] ";
    private static final String PREFIX_HIT = "[Longest Hit] ";
    private static final String PREFIX_STYLE = "[Play Style] ";
    private static final String PREFIX_TOP = "[Top 5] ";

    private static final int KILL_CREDIT_TICKS = 200;       // a kill counts if you hit them in the last 10s
    private static final int IDLE_FORGET_TICKS = 1200;      // forget a player after 60s without hits
    private static final float FORGET_DISTANCE = 100.0f;    // forget a player 100+ blocks away
    private static final int MISSING_FORGET_TICKS = 100;    // forget a player out of view for 5s
    private static final int VANISH_KILL_TICKS = 60;        // vanish/teleport within 3s of your hit
    private static final int COMBO_TIMEOUT_TICKS = 60;      // combo resets after 3s without a hit
    private static final double VICTIM_TELEPORT_BLOCKS = 60.0; // they jump this far in one tick = sent away
    private static final double SELF_TELEPORT_BLOCKS = 50.0;   // you jump this far in one tick = new lobby

    // ---- Playstyle rules ----
    private static final float CLOSE_RANGE = 4.5f;           // swings only count as misses inside this range
    private static final float HIT_ATTRIBUTION_RANGE = 6.0f; // damage you take is blamed on a fighter this close
    private static final int MIN_COMBO_LENGTH = 3;           // a combo is at least 3 hits in a row
    private static final int CRIT_SPAMMER_MORE_THAN = 10;    // more than 10 crits = Crit Spammer
    private static final int COMBO_MASTER_MIN_HITS = 10;     // 10+ hits inside combos = Combo Master
    private static final int WHIFFER_MIN_MISSES = 5;         // 5+ close-range misses = Whiffer
    private static final int FLAWLESS_MIN_SWINGS = 3;        // need at least 3 close swings to be "flawless"
    // 1 to 4 close-range misses = Sharp Aim. No Crit Spammer / Combo Master = Trader.

    private static final int LEADERBOARD_SIZE = 5;
    private static final int MIN_RECORD_COMBO = 2;           // combos shorter than this are not ranked

    // ---- Settings (saved to config/crit-counter.properties) ----
    private static boolean killMessage = true;     // menu: "Crit Counter"
    private static boolean showOppCrits = true;    // menu: "Opponent Crit Counter"
    private static boolean showCombo = true;
    private static boolean showHit = true;
    private static boolean showStyle = true;
    private static boolean showOppStyle = true;
    private static boolean trackLeaderboard = true;

    // ---- Stats (reset on death and whenever the server/lobby/world changes) ----
    private static double longestHit = 0;
    private static int longestCombo = 0;
    private static int currentCombo = 0;
    private static UUID comboTarget = null;
    private static long lastComboHitTick = 0;

    /** Everything tracked about one fight (you vs one opponent). Removed when the fight ends. */
    private static final class HitData {
        UUID uuid;
        String name;
        long lastHitTick;
        long missingSince = -1;
        Vec3 lastPos;

        // You
        int crits;
        int hits;
        int closeSwings;
        int myRun;
        int bestRun;
        long myRunTick;
        int myComboHits;

        // Opponent
        int oppCrits;
        int oppHits;
        int oppCloseSwings;
        int oppRun;
        long oppRunTick;
        int oppComboHits;
        boolean oppLastSwinging;
        int oppLastSwingTime;
        double oppLastY = Double.NaN;
        boolean oppDescended;
    }

    // ---- Leaderboard data (saved to config/crit-counter-stats.json) ----
    private static final class Entry {
        String name = "";
        String uuid = "";
        int value;
        String date = "";
    }

    private static final class LeaderboardData {
        List<Entry> crits = new ArrayList<>();
        List<Entry> combos = new ArrayList<>();
        List<Entry> flawless = new ArrayList<>();
        Map<String, Entry> victims = new HashMap<>();
        int totalKills;
        int flawlessCount;
    }

    private static LeaderboardData stats = new LeaderboardData();

    private static final Map<UUID, HitData> tracked = new HashMap<>();
    private static long tickCounter = 0;
    private static KeyMapping menuKey;

    private Object lastLevel = null;
    private float lastHealth = -1f;
    private boolean wasDead = false;
    private Vec3 lastSelfPos = null;
    private boolean lastSwinging = false;
    private int lastSwingTime = 0;

    @Override
    public void onInitializeClient() {
        loadConfig();
        loadStats();

        // Keybind that opens the menu (default K, changeable in Controls)
        KeyMapping.Category category =
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("crittracker", "main"));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "Open Elyar sword helper tool's menu",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                category));

        // Client-side commands: /critcounter top, /critcounter reset, /cctop
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> {
            dispatcher.register(ClientCommands.literal("critcounter")
                    .then(ClientCommands.literal("top").executes(ctx -> {
                        printLeaderboard();
                        return 1;
                    }))
                    .then(ClientCommands.literal("reset").executes(ctx -> {
                        LocalPlayer p = Minecraft.getInstance().player;
                        if (p != null) {
                            sendMessage(p, PREFIX_TOP, ChatFormatting.RED,
                                    "This wipes your whole leaderboard. Type /critcounter reset confirm to do it.");
                        }
                        return 1;
                    }).then(ClientCommands.literal("confirm").executes(ctx -> {
                        resetLeaderboard();
                        return 1;
                    }))));
            dispatcher.register(ClientCommands.literal("cctop").executes(ctx -> {
                printLeaderboard();
                return 1;
            }));
        });

        // 1. Record your attacks on other players
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!level.isClientSide()) return InteractionResult.PASS;

            LocalPlayer self = Minecraft.getInstance().player;
            if (self == null || player != self) return InteractionResult.PASS;
            if (!(entity instanceof Player target) || target == self || isOut(target)) {
                return InteractionResult.PASS;
            }

            UUID id = target.getUUID();

            HitData d = tracked.computeIfAbsent(id, k -> new HitData());
            d.uuid = id;
            d.name = target.getName().getString();
            d.lastHitTick = tickCounter;
            d.hits++;
            if (isCrit(self)) d.crits++;

            // Your hit ends their combo on you; it extends your own run on them
            endOppRun(d);
            d.myRun++;
            if (d.myRun > d.bestRun) d.bestRun = d.myRun;
            d.myRunTick = tickCounter;

            // Longest hit: distance from your eyes to the closest point of their hitbox
            double dist = Math.sqrt(target.getBoundingBox().distanceToSqr(self.getEyePosition()));
            if (dist > longestHit) longestHit = dist;

            // Longest combo: hits in a row on the same player
            if (!id.equals(comboTarget) || tickCounter - lastComboHitTick > COMBO_TIMEOUT_TICKS) {
                currentCombo = 0;
            }
            comboTarget = id;
            currentCombo++;
            lastComboHitTick = tickCounter;
            if (currentCombo > longestCombo) longestCombo = currentCombo;

            return InteractionResult.PASS; // never cancel the attack
        });

        // 2. Every tick
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickCounter++;

            while (menuKey.consumeClick()) {
                client.gui.setScreen(new MenuScreen());
            }

            // New world object = switched server/lobby, dimension change, joined or left a server
            if (client.level != lastLevel) {
                resetStats();
                lastLevel = client.level;
                lastHealth = -1f;
                lastSelfPos = null;
            }
            if (client.level == null || client.player == null) return;
            LocalPlayer me = client.player;

            // Teleported very far in one tick = sent to another lobby/spawn
            Vec3 myPos = me.position();
            if (lastSelfPos != null && myPos.distanceTo(lastSelfPos) > SELF_TELEPORT_BLOCKS) {
                resetStats();
            }
            lastSelfPos = myPos;

            // Health including absorption hearts, so golden apple hearts count as damage too
            float hp = me.getHealth() + me.getAbsorptionAmount();
            double lost = (lastHealth >= 0 && hp < lastHealth - 0.001f) ? (lastHealth - hp) : 0;
            lastHealth = hp;

            // You died: reset everything
            boolean dead = me.isDeadOrDying();
            if (dead && !wasDead) resetStats();
            wasDead = dead;
            if (dead) return;

            // Did you start a new swing this tick?
            boolean mySwinging = me.swinging;
            int mySwingTime = me.swingTime;
            boolean mySwingStarted = mySwinging && (!lastSwinging || mySwingTime < lastSwingTime);
            lastSwinging = mySwinging;
            lastSwingTime = mySwingTime;

            // Damage you took: breaks your combos, and counts as a hit from the nearest fighter
            if (lost > 0) {
                currentCombo = 0;
                HitData src = null;
                Player srcPlayer = null;
                double best = HIT_ATTRIBUTION_RANGE;
                for (Map.Entry<UUID, HitData> e : tracked.entrySet()) {
                    Player opp = client.level.getPlayerByUUID(e.getKey());
                    if (opp == null) continue;
                    double dd = opp.distanceTo(me);
                    if (dd <= best) {
                        best = dd;
                        src = e.getValue();
                        srcPlayer = opp;
                    }
                }
                if (src != null) {
                    endMyRun(src); // they hit you, so your combo on them is over
                    src.oppHits++;
                    src.oppRun++;
                    src.oppRunTick = tickCounter;
                    // Their crits are needed for the "Opponent Crit Counter" and for their playstyle
                    if ((showOppCrits || showOppStyle) && isOpponentCrit(srcPlayer, src)) src.oppCrits++;
                }
            }
            if (currentCombo > 0 && tickCounter - lastComboHitTick > COMBO_TIMEOUT_TICKS) currentCombo = 0;

            if (tracked.isEmpty()) return;

            Iterator<Map.Entry<UUID, HitData>> it = tracked.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, HitData> entry = it.next();
                HitData d = entry.getValue();
                Player victim = client.level.getPlayerByUUID(entry.getKey());

                // Combos that went quiet for 3 seconds are over
                if (d.myRun > 0 && tickCounter - d.myRunTick > COMBO_TIMEOUT_TICKS) endMyRun(d);
                if (d.oppRun > 0 && tickCounter - d.oppRunTick > COMBO_TIMEOUT_TICKS) endOppRun(d);

                if (victim != null) {
                    d.missingSince = -1;

                    // Your close-range swings
                    if (mySwingStarted && victim.distanceTo(me) <= CLOSE_RANGE) d.closeSwings++;

                    // Their close-range swings
                    boolean vSwinging = victim.swinging;
                    int vSwingTime = victim.swingTime;
                    if (vSwinging && (!d.oppLastSwinging || vSwingTime < d.oppLastSwingTime)
                            && victim.distanceTo(me) <= CLOSE_RANGE) {
                        d.oppCloseSwings++;
                    }
                    d.oppLastSwinging = vSwinging;
                    d.oppLastSwingTime = vSwingTime;

                    // Are they falling (needed for their crits)?
                    double vy = victim.getY();
                    if (victim.onGround()) {
                        d.oppDescended = false;
                    } else if (!Double.isNaN(d.oppLastY) && vy < d.oppLastY - 0.003) {
                        d.oppDescended = true;
                    }
                    d.oppLastY = vy;

                    Vec3 vp = victim.position();
                    boolean sentAway = d.lastPos != null
                            && vp.distanceTo(d.lastPos) > VICTIM_TELEPORT_BLOCKS
                            && tickCounter - d.lastHitTick <= VANISH_KILL_TICKS;
                    d.lastPos = vp;

                    if (isOut(victim)) {
                        // 0 hearts, dead, or switched to spectator
                        if (tickCounter - d.lastHitTick <= KILL_CREDIT_TICKS) announceKill(me, d);
                        it.remove(); // reset all counters for this fight
                    } else if (sentAway) {
                        if (d.crits > 0) announceKill(me, d);
                        it.remove();
                    } else if (victim.distanceTo(me) >= FORGET_DISTANCE
                            || tickCounter - d.lastHitTick > IDLE_FORGET_TICKS) {
                        it.remove(); // fight over, no message
                    }
                } else if (tickCounter - d.lastHitTick <= VANISH_KILL_TICKS) {
                    // Despawned right after your hit (some servers remove players instead of killing them)
                    if (d.crits > 0) announceKill(me, d);
                    it.remove();
                } else {
                    if (d.missingSince < 0) d.missingSince = tickCounter;
                    if (tickCounter - d.missingSince > MISSING_FORGET_TICKS) it.remove();
                }
            }
        });

        // 3. Clear everything when you leave or join a server (including proxy lobby switches)
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> resetStats());
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> resetStats());
    }

    private static void resetStats() {
        longestHit = 0;
        longestCombo = 0;
        currentCombo = 0;
        comboTarget = null;
        tracked.clear();
    }

    private static void endMyRun(HitData d) {
        if (d.myRun >= MIN_COMBO_LENGTH) d.myComboHits += d.myRun;
        d.myRun = 0;
    }

    private static void endOppRun(HitData d) {
        if (d.oppRun >= MIN_COMBO_LENGTH) d.oppComboHits += d.oppRun;
        d.oppRun = 0;
    }

    /** A player is "out" at 0 hearts, when dying, or when switched to spectator mode. */
    private static boolean isOut(Player p) {
        return p.isDeadOrDying() || p.getHealth() <= 0.0F || p.isSpectator();
    }

    private static boolean isCrit(LocalPlayer p) {
        return p.fallDistance > 0.0
                && !p.onGround()
                && !p.onClimbable()
                && !p.isInWater()
                && !p.hasEffect(MobEffects.BLINDNESS)
                && !p.hasEffect(MobEffects.SLOW_FALLING)
                && !p.isPassenger();
    }

    /** Estimate: the opponent was in the air and falling when they hit you. */
    private static boolean isOpponentCrit(Player p, HitData d) {
        return !p.onGround()
                && d.oppDescended
                && !p.onClimbable()
                && !p.isInWater()
                && !p.hasEffect(MobEffects.BLINDNESS)
                && !p.isPassenger();
    }

    // ---- Playstyles ----
    private static String primaryStyle(int crits, int comboHits) {
        if (crits > CRIT_SPAMMER_MORE_THAN) return "Crit Spammer";
        if (comboHits >= COMBO_MASTER_MIN_HITS) return "Combo Master";
        return "Trader";
    }

    /** Returns null when no accuracy tag applies. */
    private static String accuracyStyle(int closeSwings, int hitsLanded) {
        int swings = Math.max(closeSwings, hitsLanded);
        int misses = swings - hitsLanded;
        if (misses >= WHIFFER_MIN_MISSES) return "Whiffer";
        if (misses == 0) return swings >= FLAWLESS_MIN_SWINGS ? "Flawless Aim" : null;
        return "Sharp Aim";
    }

    private static String describeStyle(int crits, int comboHits, int closeSwings, int hitsLanded) {
        String primary = primaryStyle(crits, comboHits);
        String accuracy = accuracyStyle(closeSwings, hitsLanded);
        return accuracy == null ? primary : primary + ", " + accuracy;
    }

    private static void announceKill(LocalPlayer player, HitData d) {
        // Count any combo still going when the fight ends
        endMyRun(d);
        endOppRun(d);

        if (killMessage) {
            sendMessage(player, PREFIX_CRIT, ChatFormatting.GOLD,
                    "You killed " + d.name + " with " + d.crits + " critical hits!");
        }
        if (showOppCrits) {
            sendMessage(player, PREFIX_CRIT, ChatFormatting.GOLD,
                    d.name + " landed " + d.oppCrits + " critical hits on you");
        }
        if (showCombo) {
            sendMessage(player, PREFIX_COMBO, ChatFormatting.AQUA, "Longest combo: " + longestCombo);
        }
        if (showHit) {
            sendMessage(player, PREFIX_HIT, ChatFormatting.GREEN,
                    String.format(Locale.ROOT, "Longest hit: %.2f blocks", longestHit));
        }
        if (showStyle) {
            StringBuilder sb = new StringBuilder();
            sb.append("You: ").append(describeStyle(d.crits, d.myComboHits, d.closeSwings, d.hits));
            if (showOppStyle) {
                sb.append(" | ").append(d.name).append(": ")
                        .append(describeStyle(d.oppCrits, d.oppComboHits, d.oppCloseSwings, d.oppHits));
            }
            sendMessage(player, PREFIX_STYLE, ChatFormatting.LIGHT_PURPLE, sb.toString());
        }
        if (trackLeaderboard) recordFight(d);
    }

    private static void sendMessage(LocalPlayer player, String prefix, ChatFormatting color, String text) {
        Component msg = Component.literal(prefix).withStyle(color)
                .append(Component.literal(text).withStyle(ChatFormatting.WHITE));
        player.sendSystemMessage(msg); // local chat only, nothing goes to the server
    }

    // ---- Leaderboard ----
    private static Path statsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("crit-counter-stats.json");
    }

    private static void loadStats() {
        Path f = statsFile();
        if (!Files.exists(f)) return;
        try (BufferedReader r = Files.newBufferedReader(f)) {
            LeaderboardData loaded = new Gson().fromJson(r, LeaderboardData.class);
            if (loaded != null) {
                if (loaded.crits == null) loaded.crits = new ArrayList<>();
                if (loaded.combos == null) loaded.combos = new ArrayList<>();
                if (loaded.flawless == null) loaded.flawless = new ArrayList<>();
                if (loaded.victims == null) loaded.victims = new HashMap<>();
                stats = loaded;
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void saveStats() {
        try (BufferedWriter w = Files.newBufferedWriter(statsFile())) {
            new GsonBuilder().setPrettyPrinting().create().toJson(stats, w);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void addTop(List<Entry> list, HitData d, int value, String date) {
        Entry e = new Entry();
        e.name = d.name;
        e.uuid = d.uuid == null ? "" : d.uuid.toString();
        e.value = value;
        e.date = date;
        list.add(e);
        list.sort((a, b) -> Integer.compare(b.value, a.value));
        while (list.size() > LEADERBOARD_SIZE) list.remove(list.size() - 1);
    }

    /** Called when a fight ends in a win. */
    private static void recordFight(HitData d) {
        String date = LocalDate.now().toString();
        String uuid = d.uuid == null ? "" : d.uuid.toString();

        stats.totalKills++;
        Entry victim = stats.victims.computeIfAbsent(uuid.isEmpty() ? d.name : uuid, k -> new Entry());
        victim.name = d.name;
        victim.uuid = uuid;
        victim.value++;
        victim.date = date;

        if (d.crits > 0) addTop(stats.crits, d, d.crits, date);
        if (d.bestRun >= MIN_RECORD_COMBO) addTop(stats.combos, d, d.bestRun, date);
        if ("Flawless Aim".equals(accuracyStyle(d.closeSwings, d.hits))) {
            stats.flawlessCount++;
            addTop(stats.flawless, d, d.hits, date);
        }
        saveStats();
    }

    private static void resetLeaderboard() {
        stats = new LeaderboardData();
        saveStats();
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null) sendMessage(p, PREFIX_TOP, ChatFormatting.RED, "Leaderboard reset.");
    }

    private static void printLeaderboard() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE, "Most crits in a fight");
        printEntries(p, stats.crits, "crits");

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE, "Longest combo");
        printEntries(p, stats.combos, "hits");

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE,
                "Wins: " + stats.totalKills + " total (most beaten players)");
        List<Entry> beaten = new ArrayList<>(stats.victims.values());
        beaten.sort((a, b) -> Integer.compare(b.value, a.value));
        if (beaten.isEmpty()) {
            sendMessage(p, "  ", ChatFormatting.GRAY, "No records yet");
        } else {
            for (int i = 0; i < Math.min(LEADERBOARD_SIZE, beaten.size()); i++) {
                Entry e = beaten.get(i);
                sendMessage(p, "  ", ChatFormatting.GRAY,
                        (i + 1) + ". " + e.name + " - " + e.value + " wins (last " + e.date + ")");
            }
        }

        sendMessage(p, PREFIX_TOP, ChatFormatting.LIGHT_PURPLE,
                "Flawless Aim fights: " + stats.flawlessCount + " total (most hits landed)");
        printEntries(p, stats.flawless, "hits");
    }

    private static void printEntries(LocalPlayer p, List<Entry> list, String unit) {
        if (list.isEmpty()) {
            sendMessage(p, "  ", ChatFormatting.GRAY, "No records yet");
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            sendMessage(p, "  ", ChatFormatting.GRAY,
                    (i + 1) + ". " + e.value + " " + unit + " - " + e.name + " (" + e.date + ")");
        }
    }

    // ---- Config ----
    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("crit-counter.properties");
    }

    private static void loadConfig() {
        Path f = configFile();
        if (!Files.exists(f)) return;
        try (InputStream in = Files.newInputStream(f)) {
            Properties p = new Properties();
            p.load(in);
            killMessage = Boolean.parseBoolean(p.getProperty("killMessage", "true"));
            showOppCrits = Boolean.parseBoolean(p.getProperty("showOppCrits", "true"));
            showCombo = Boolean.parseBoolean(p.getProperty("showCombo", "true"));
            showHit = Boolean.parseBoolean(p.getProperty("showHit", "true"));
            showStyle = Boolean.parseBoolean(p.getProperty("showStyle", "true"));
            showOppStyle = Boolean.parseBoolean(p.getProperty("showOppStyle", "true"));
            trackLeaderboard = Boolean.parseBoolean(p.getProperty("trackLeaderboard", "true"));
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("killMessage", String.valueOf(killMessage));
        p.setProperty("showOppCrits", String.valueOf(showOppCrits));
        p.setProperty("showCombo", String.valueOf(showCombo));
        p.setProperty("showHit", String.valueOf(showHit));
        p.setProperty("showStyle", String.valueOf(showStyle));
        p.setProperty("showOppStyle", String.valueOf(showOppStyle));
        p.setProperty("trackLeaderboard", String.valueOf(trackLeaderboard));
        try (OutputStream out = Files.newOutputStream(configFile())) {
            p.store(out, MOD_TITLE);
        } catch (IOException ignored) {
        }
    }

    // ---- Menu (opens with the keybind) ----
    private static final class MenuScreen extends Screen {

        private static final int PANEL_W = 250;
        private static final int HEADER_H = 34;
        private static final int ROW_H = 20;
        private static final int PAD = 12;

        private static final class Row {
            String label;
            final BooleanSupplier get;     // null for a plain action row
            final Consumer<Boolean> set;
            Runnable action;

            Row(String label, BooleanSupplier get, Consumer<Boolean> set, Runnable action) {
                this.label = label;
                this.get = get;
                this.set = set;
                this.action = action;
            }
        }

        private final List<Row> rows = new ArrayList<>();
        private Row resetRow;
        private boolean confirmReset = false;
        private int px;
        private int py;
        private int ph;

        MenuScreen() {
            super(Component.literal(MOD_TITLE));
            rows.add(new Row("Crit Counter", () -> killMessage, v -> killMessage = v, null));
            rows.add(new Row("Opponent Crit Counter", () -> showOppCrits, v -> showOppCrits = v, null));
            rows.add(new Row("Longest combo", () -> showCombo, v -> showCombo = v, null));
            rows.add(new Row("Longest hit", () -> showHit, v -> showHit = v, null));
            rows.add(new Row("Playstyle detection", () -> showStyle, v -> showStyle = v, null));
            rows.add(new Row("Show opponent's style", () -> showOppStyle, v -> showOppStyle = v, null));
            rows.add(new Row("Leaderboard tracking", () -> trackLeaderboard, v -> trackLeaderboard = v, null));
            rows.add(new Row("Show Top 5 in chat", null, null, () -> {
                printLeaderboard();
                onClose(); // close the menu so you can see the chat
            }));

            resetRow = new Row("Reset leaderboard", null, null, null);
            resetRow.action = () -> {
                if (confirmReset) {
                    resetLeaderboard();
                    confirmReset = false;
                    resetRow.label = "Reset leaderboard";
                } else {
                    confirmReset = true;
                    resetRow.label = "Click again to confirm reset";
                }
            };
            rows.add(resetRow);

            rows.add(new Row("Reset session stats", null, null, CritTrackerClient::resetStats));
        }

        @Override
        protected void init() {
            ph = HEADER_H + rows.size() * ROW_H + PAD;
            px = (this.width - PANEL_W) / 2;
            py = (this.height - ph) / 2;
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
            Font font = Minecraft.getInstance().font;

            g.fill(0, 0, this.width, this.height, 0x88000000);                    // dim the game
            g.fill(px, py, px + PANEL_W, py + ph, 0xF0161B22);                    // panel
            g.fill(px, py, px + PANEL_W, py + 1, 0xFF3A4252);                     // border
            g.fill(px, py + ph - 1, px + PANEL_W, py + ph, 0xFF3A4252);
            g.fill(px, py, px + 1, py + ph, 0xFF3A4252);
            g.fill(px + PANEL_W - 1, py, px + PANEL_W, py + ph, 0xFF3A4252);

            int titleX = px + (PANEL_W - font.width(MOD_TITLE)) / 2;
            g.text(font, MOD_TITLE, titleX, py + 10, 0xFFFFD166, true);
            g.fill(px + PAD, py + HEADER_H - 6, px + PANEL_W - PAD, py + HEADER_H - 5, 0xFFFFD166);

            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                int ry = py + HEADER_H + i * ROW_H;
                boolean hover = mouseX >= px && mouseX < px + PANEL_W && mouseY >= ry && mouseY < ry + ROW_H;
                if (hover) g.fill(px + 4, ry, px + PANEL_W - 4, ry + ROW_H, 0x30FFFFFF);

                if (row.get != null) {
                    boolean on = row.get.getAsBoolean();
                    int bx = px + PAD;
                    int by = ry + 4;
                    g.fill(bx, by, bx + 12, by + 12, 0xFF5A6478);
                    g.fill(bx + 1, by + 1, bx + 11, by + 11, on ? 0xFF3DDC84 : 0xFF0E1116);
                    g.text(font, row.label, bx + 20, ry + 6, 0xFFFFFFFF, true);
                } else {
                    g.text(font, row.label, px + PAD, ry + 6, 0xFFFFD166, true);
                }
            }
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (event.button() == 0) {
                double mx = event.x();
                double my = event.y();
                for (int i = 0; i < rows.size(); i++) {
                    int ry = py + HEADER_H + i * ROW_H;
                    if (mx >= px && mx < px + PANEL_W && my >= ry && my < ry + ROW_H) {
                        Row row = rows.get(i);
                        // Clicking anything except the reset row cancels a pending reset
                        if (row != resetRow && confirmReset) {
                            confirmReset = false;
                            resetRow.label = "Reset leaderboard";
                        }
                        if (row.get != null) {
                            row.set.accept(!row.get.getAsBoolean());
                            saveConfig();
                        } else if (row.action != null) {
                            row.action.run();
                        }
                        return true;
                    }
                }
            }
            return super.mouseClicked(event, doubleClick);
        }
    }
}
