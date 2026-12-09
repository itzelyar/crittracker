package com.example.crittracker;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class CritTrackerClient implements ClientModInitializer {

    private static final String MOD_TITLE = "Elyar's Sword Helper Tool's";

    /** A kill only counts if your last hit on the victim was within this many ticks (200 = 10s). */
    private static final int CREDIT_WINDOW_TICKS = 200;

    /** A fight ends after this many ticks with no hit from either side (1200 = 60s). */
    private static final int FIGHT_TIMEOUT_TICKS = 1200;

    /** A fight ends when the other player is this many blocks away. */
    private static final float FIGHT_MAX_DISTANCE = 100.0f;

    /** If the other player stays out of view this long, the fight ends (100 = 5s). */
    private static final int MISSING_TICKS = 100;

    /** Damage you take counts as coming from a fight opponent if they are within this many blocks. */
    private static final float NEARBY_BLOCKS = 10.0f;

    /** Vanilla also requires a mostly charged attack and no sprinting for a crit. */
    private static final boolean REQUIRE_FULL_CHARGE = false;
    private static final boolean EXCLUDE_SPRINTING = false;

    /** Send the kill message even if you landed 0 crits. */
    private static final boolean MESSAGE_WHEN_ZERO_CRITS = true;

    // ---- Settings (saved to config/elyars-sword-helper.properties) ----
    private static boolean enabled = true;
    private static boolean killMessage = true;
    private static boolean fightStats = true;
    private static boolean pvphcOnly = false;

    private static final class HitData {
        String name;
        int hits;
        int sprintHits;
        int crits;
        double longestHit;
        int combo;
        int bestCombo;
        int hitsTaken;
        double damageTaken;
        long firstHitTick;
        long lastMyHitTick;
        long lastActivityTick;
        long missingSince = -1;
    }

    private final Map<UUID, HitData> tracked = new HashMap<>();
    private long tickCounter = 0;
    private Object lastLevel = null;
    private float lastHealth = -1f;
    private static KeyMapping menuKey;

    @Override
    public void onInitializeClient() {
        loadConfig();

        // Keybind that opens the menu (default K, changeable in Controls)
        KeyMapping.Category category =
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("crittracker", "main"));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "Open Elyar's Sword Helper Tool's menu",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                category));

        // 1. Record your attacks on other players
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!level.isClientSide()) return InteractionResult.PASS;
            if (!activeHere()) return InteractionResult.PASS;

            LocalPlayer self = Minecraft.getInstance().player;
            if (self == null || player != self) return InteractionResult.PASS;
            if (!(entity instanceof Player target) || target == self) return InteractionResult.PASS;

            HitData d = tracked.computeIfAbsent(target.getUUID(), id -> {
                HitData n = new HitData();
                n.firstHitTick = tickCounter;
                return n;
            });
            d.name = target.getName().getString();

            d.hits++;
            if (self.isSprinting()) d.sprintHits++;
            if (isCrit(self)) d.crits++;

            // Distance from your eyes to the closest point of their hitbox
            double dist = Math.sqrt(target.getBoundingBox().distanceToSqr(self.getEyePosition()));
            if (dist > d.longestHit) d.longestHit = dist;

            d.combo++;
            if (d.combo > d.bestCombo) d.bestCombo = d.combo;

            d.lastMyHitTick = tickCounter;
            d.lastActivityTick = tickCounter;
            return InteractionResult.PASS; // never cancel the attack
        });

        // 2. Every tick: menu key, world change, damage taken, deaths, fight ends
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickCounter++;

            while (menuKey.consumeClick()) {
              client.gui.setScreen(new MenuScreen());  
            }

            // New world object = dimension change, joined a server, or left one
            if (client.level != lastLevel) {
                tracked.clear();
                lastLevel = client.level;
                lastHealth = -1f;
            }
            if (client.level == null || client.player == null) return;

            float hp = client.player.getHealth();
            double lost = (lastHealth >= 0 && hp < lastHealth) ? (lastHealth - hp) : 0;
            lastHealth = hp;
            if (tracked.isEmpty()) return;

            // Damage you took: counts against nearby opponents and breaks their combo
            if (lost > 0) {
                for (Map.Entry<UUID, HitData> e : tracked.entrySet()) {
                    Player opp = client.level.getPlayerByUUID(e.getKey());
                    if (opp != null && opp.distanceTo(client.player) <= NEARBY_BLOCKS) {
                        HitData d = e.getValue();
                        d.hitsTaken++;
                        d.damageTaken += lost;
                        d.combo = 0;
                        d.lastActivityTick = tickCounter;
                    }
                }
            }

            // You died: fight lost
            if (client.player.isDeadOrDying()) {
                if (fightStats && activeHere()) {
                    for (HitData d : tracked.values()) sendStats(client.player, d, "you died");
                }
                tracked.clear();
                return;
            }

            Iterator<Map.Entry<UUID, HitData>> it = tracked.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, HitData> entry = it.next();
                HitData d = entry.getValue();
                Player victim = client.level.getPlayerByUUID(entry.getKey());

                if (victim != null) {
                    d.missingSince = -1;
                } else if (d.missingSince < 0) {
                    d.missingSince = tickCounter;
                }

                if (victim != null && (victim.isDeadOrDying() || victim.getHealth() <= 0.0F)) {
                    boolean credited = tickCounter - d.lastMyHitTick <= CREDIT_WINDOW_TICKS;
                    if (credited && activeHere()) {
                        if (killMessage && (d.crits > 0 || MESSAGE_WHEN_ZERO_CRITS)) {
                            sendKillMessage(client.player, d.name, d.crits);
                        }
                        if (fightStats) sendStats(client.player, d, "won");
                    }
                    it.remove(); // reset immediately on death
                } else if (victim != null && victim.distanceTo(client.player) >= FIGHT_MAX_DISTANCE) {
                    if (fightStats && activeHere()) sendStats(client.player, d, "100+ blocks apart");
                    it.remove();
                } else if (victim == null && tickCounter - d.missingSince > MISSING_TICKS) {
                    if (fightStats && activeHere()) sendStats(client.player, d, "out of range");
                    it.remove();
                } else if (tickCounter - d.lastActivityTick > FIGHT_TIMEOUT_TICKS) {
                    if (fightStats && activeHere()) sendStats(client.player, d, "1 minute without hits");
                    it.remove();
                }
            }
        });

        // 3. Reset on disconnect / join
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            tracked.clear();
            lastHealth = -1f;
        });
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            tracked.clear();
            lastHealth = -1f;
        });
    }

    /** True if the mod should be doing anything on the current server. */
    private static boolean activeHere() {
        if (!enabled) return false;
        if (!pvphcOnly) return true;
        ServerData server = Minecraft.getInstance().getCurrentServer();
        return server != null && server.ip != null
                && server.ip.toLowerCase(Locale.ROOT).contains("pvphc.com");
    }

    private static boolean isCrit(LocalPlayer p) {
        boolean crit = p.fallDistance > 0.0
                && !p.onGround()
                && !p.onClimbable()
                && !p.isInWater()
                && !p.hasEffect(MobEffects.BLINDNESS)
                && !p.hasEffect(MobEffects.SLOW_FALLING)
                && !p.isPassenger();

        if (crit && EXCLUDE_SPRINTING && p.isSprinting()) crit = false;
        if (crit && REQUIRE_FULL_CHARGE && p.getAttackStrengthScale(0.5F) <= 0.9F) crit = false;
        return crit;
    }

    private static void sendKillMessage(LocalPlayer player, String name, int crits) {
        Component msg = Component.literal("[Crit Tracker] ").withStyle(ChatFormatting.GOLD)
                .append(Component.literal("You killed " + name + " with " + crits + " critical hits!")
                        .withStyle(ChatFormatting.WHITE));
        player.sendSystemMessage(msg); // local chat only, nothing goes to the server
    }

    private static void sendStats(LocalPlayer player, HitData d, String result) {
        double secs = Math.max(0, d.lastActivityTick - d.firstHitTick) / 20.0;
        int critPct = d.hits == 0 ? 0 : Math.round(100f * d.crits / d.hits);

        sendStatLine(player, String.format(Locale.ROOT, "Fight vs %s (%s) - %.1fs", d.name, result, secs), true);
        sendStatLine(player, String.format(Locale.ROOT, "Hits: %d | Sprint hits: %d | Crits: %d (%d%%)",
                d.hits, d.sprintHits, d.crits, critPct), false);
        sendStatLine(player, String.format(Locale.ROOT, "Longest hit: %.2f blocks | Biggest combo: %d",
                d.longestHit, d.bestCombo), false);
        sendStatLine(player, String.format(Locale.ROOT, "You took %d hits (%.1f hearts)",
                d.hitsTaken, d.damageTaken / 2.0), false);
    }

    private static void sendStatLine(LocalPlayer player, String text, boolean header) {
        Component prefix = Component.literal(header ? "[Fight Stats] " : "  ").withStyle(ChatFormatting.AQUA);
        player.sendSystemMessage(prefix.copy().append(Component.literal(text).withStyle(ChatFormatting.WHITE)));
    }

    // ---- Config ----
    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("elyars-sword-helper.properties");
    }

    private static void loadConfig() {
        Path f = configFile();
        if (!Files.exists(f)) return;
        try (InputStream in = Files.newInputStream(f)) {
            Properties p = new Properties();
            p.load(in);
            enabled = Boolean.parseBoolean(p.getProperty("enabled", "true"));
            killMessage = Boolean.parseBoolean(p.getProperty("killMessage", "true"));
            fightStats = Boolean.parseBoolean(p.getProperty("fightStats", "true"));
            pvphcOnly = Boolean.parseBoolean(p.getProperty("pvphcOnly", "false"));
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("enabled", String.valueOf(enabled));
        p.setProperty("killMessage", String.valueOf(killMessage));
        p.setProperty("fightStats", String.valueOf(fightStats));
        p.setProperty("pvphcOnly", String.valueOf(pvphcOnly));
        try (OutputStream out = Files.newOutputStream(configFile())) {
            p.store(out, MOD_TITLE);
        } catch (IOException ignored) {
        }
    }

    // ---- Menu (opens with the keybind) ----
    private static final class MenuScreen extends Screen {

        MenuScreen() {
            super(Component.literal(MOD_TITLE));
        }

        @Override
        protected void init() {
            int w = 240;
            int x = this.width / 2 - w / 2;
            int y = this.height / 4;

            Button header = Button.builder(Component.literal(MOD_TITLE), b -> {}).bounds(x, y, w, 20).build();
            header.active = false;
            addRenderableWidget(header);
            y += 30;

            y = addToggle(x, y, w, "Mod enabled", () -> enabled, v -> enabled = v);
            y = addToggle(x, y, w, "Kill message", () -> killMessage, v -> killMessage = v);
            y = addToggle(x, y, w, "Alert fight statistics", () -> fightStats, v -> fightStats = v);
            y = addToggle(x, y, w, "Only on pvphc.com", () -> pvphcOnly, v -> pvphcOnly = v);

            addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose())
                    .bounds(x, y + 10, w, 20).build());
        }

        private int addToggle(int x, int y, int w, String label, BooleanSupplier get, Consumer<Boolean> set) {
            addRenderableWidget(Button.builder(toggleText(label, get.getAsBoolean()), b -> {
                set.accept(!get.getAsBoolean());
                saveConfig();
                b.setMessage(toggleText(label, get.getAsBoolean()));
            }).bounds(x, y, w, 20).build());
            return y + 24;
        }

        private static Component toggleText(String label, boolean on) {
            return Component.literal(label + ": " + (on ? "ON" : "OFF"))
                    .withStyle(on ? ChatFormatting.GREEN : ChatFormatting.RED);
        }
    }
}
