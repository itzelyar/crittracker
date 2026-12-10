package com.example.crittracker;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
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

    private static final String MOD_TITLE = "Elyar's Sword Helper Tool's";

    private static final int KILL_CREDIT_TICKS = 200;     // kill counts if you hit them in the last 10s
    private static final int IDLE_FORGET_TICKS = 1200;    // forget a player after 60s without hits
    private static final float FORGET_DISTANCE = 100.0f;  // forget a player 100+ blocks away
    private static final int MISSING_FORGET_TICKS = 100;  // forget a player out of view for 5s
    private static final int VANISH_KILL_TICKS = 60;      // player vanishes within 3s of your hit = kill
    private static final int COMBO_TIMEOUT_TICKS = 60;    // combo resets after 3s without a hit

    // ---- Settings (saved to config/elyars-sword-helper.properties) ----
    private static boolean enabled = true;
    private static boolean killMessage = true;
    private static boolean showCombo = true;
    private static boolean showHit = true;
    private static boolean pvphcOnly = false;

    // ---- Stats (reset when you die) ----
    private static double longestHit = 0;
    private static int longestCombo = 0;
    private static int currentCombo = 0;
    private static UUID comboTarget = null;
    private static long lastComboHitTick = 0;

    private static final class HitData {
        String name;
        int crits;
        long lastHitTick;
        long missingSince = -1;
    }

    private static final Map<UUID, HitData> tracked = new HashMap<>();
    private static long tickCounter = 0;
    private static KeyMapping menuKey;

    private Object lastLevel = null;
    private float lastHealth = -1f;
    private boolean wasDead = false;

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

        // On-screen display (top-left)
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("crittracker", "stats"),
                (graphics, deltaTracker) -> {
                    if (!activeHere()) return;
                    Font font = Minecraft.getInstance().font;
                    int y = 6;
                    if (showCombo) {
                        graphics.text(font, "Longest combo: " + longestCombo, 6, y, 0xFFFFFFFF, true);
                        y += 11;
                    }
                    if (showHit) {
                        graphics.text(font, String.format(Locale.ROOT, "Longest hit: %.2f", longestHit),
                                6, y, 0xFFFFFFFF, true);
                    }
                });

        // 1. Record your attacks on other players
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!level.isClientSide()) return InteractionResult.PASS;
            if (!activeHere()) return InteractionResult.PASS;

            LocalPlayer self = Minecraft.getInstance().player;
            if (self == null || player != self) return InteractionResult.PASS;
            if (!(entity instanceof Player target) || target == self || !target.isAlive()) {
                return InteractionResult.PASS;
            }

            UUID id = target.getUUID();

            // Crit count for the kill message
            HitData d = tracked.computeIfAbsent(id, k -> new HitData());
            d.name = target.getName().getString();
            d.lastHitTick = tickCounter;
            if (isCrit(self)) d.crits++;

            // Longest hit: distance from your eyes to the closest point of their hitbox
            double dist = Math.sqrt(target.getBoundingBox().distanceToSqr(self.getEyePosition()));
            if (dist > longestHit) longestHit = dist;

            // Combo: hits in a row on the same player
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

            // You died: reset everything
            boolean dead = client.player.isDeadOrDying();
            if (dead && !wasDead) resetStats();
            wasDead = dead;
            if (dead) return;

            // Taking damage or waiting too long breaks your combo
            if (lost > 0) currentCombo = 0;
            if (currentCombo > 0 && tickCounter - lastComboHitTick > COMBO_TIMEOUT_TICKS) currentCombo = 0;

            if (tracked.isEmpty()) return;

            Iterator<Map.Entry<UUID, HitData>> it = tracked.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, HitData> entry = it.next();
                HitData d = entry.getValue();
                Player victim = client.level.getPlayerByUUID(entry.getKey());

                if (victim != null) {
                    d.missingSince = -1;
                    if (victim.isDeadOrDying() || victim.getHealth() <= 0.0F) {
                        if (tickCounter - d.lastHitTick <= KILL_CREDIT_TICKS) announceKill(client.player, d);
                        it.remove(); // reset immediately on death
                    } else if (victim.distanceTo(client.player) >= FORGET_DISTANCE
                            || tickCounter - d.lastHitTick > IDLE_FORGET_TICKS) {
                        it.remove(); // fight over
                    }
                } else if (tickCounter - d.lastHitTick <= VANISH_KILL_TICKS) {
                    // Some servers remove a dead player instantly instead of showing the death
                    announceKill(client.player, d);
                    it.remove();
                } else {
                    if (d.missingSince < 0) d.missingSince = tickCounter;
                    if (tickCounter - d.missingSince > MISSING_FORGET_TICKS) it.remove();
                }
            }
        });

        // 3. Reset when you leave or join a server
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

    /** True if the mod should be doing anything on the current server. */
    private static boolean activeHere() {
        if (!enabled) return false;
        if (!pvphcOnly) return true;
        ServerData server = Minecraft.getInstance().getCurrentServer();
        return server != null && server.ip != null
                && server.ip.toLowerCase(Locale.ROOT).contains("pvphc.com");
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

    private static void announceKill(LocalPlayer player, HitData d) {
        if (!activeHere() || !killMessage) return;
        Component msg = Component.literal("[Crit Tracker] ").withStyle(ChatFormatting.GOLD)
                .append(Component.literal("You killed " + d.name + " with " + d.crits + " critical hits!")
                        .withStyle(ChatFormatting.WHITE));
        player.sendSystemMessage(msg); // local chat only, nothing goes to the server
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
            showCombo = Boolean.parseBoolean(p.getProperty("showCombo", "true"));
            showHit = Boolean.parseBoolean(p.getProperty("showHit", "true"));
            pvphcOnly = Boolean.parseBoolean(p.getProperty("pvphcOnly", "false"));
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("enabled", String.valueOf(enabled));
        p.setProperty("killMessage", String.valueOf(killMessage));
        p.setProperty("showCombo", String.valueOf(showCombo));
        p.setProperty("showHit", String.valueOf(showHit));
        p.setProperty("pvphcOnly", String.valueOf(pvphcOnly));
        try (OutputStream out = Files.newOutputStream(configFile())) {
            p.store(out, MOD_TITLE);
        } catch (IOException ignored) {
        }
    }

    // ---- Menu (opens with the keybind) ----
    private static final class MenuScreen extends Screen {

        private static final int PANEL_W = 250;
        private static final int HEADER_H = 34;
        private static final int ROW_H = 22;
        private static final int PAD = 12;

        private static final class Row {
            final String label;
            final BooleanSupplier get;     // null for a plain action row
            final Consumer<Boolean> set;
            final Runnable action;

            Row(String label, BooleanSupplier get, Consumer<Boolean> set, Runnable action) {
                this.label = label;
                this.get = get;
                this.set = set;
                this.action = action;
            }
        }

        private final List<Row> rows = new ArrayList<>();
        private int px;
        private int py;
        private int ph;

        MenuScreen() {
            super(Component.literal(MOD_TITLE));
            rows.add(new Row("Mod enabled", () -> enabled, v -> enabled = v, null));
            rows.add(new Row("Longest combo", () -> showCombo, v -> showCombo = v, null));
            rows.add(new Row("Longest hit", () -> showHit, v -> showHit = v, null));
            rows.add(new Row("Kill message", () -> killMessage, v -> killMessage = v, null));
            rows.add(new Row("Only on pvphc.com", () -> pvphcOnly, v -> pvphcOnly = v, null));
            rows.add(new Row("Reset stats", null, null, CritTrackerClient::resetStats));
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
                    int by = ry + 5;
                    g.fill(bx, by, bx + 12, by + 12, 0xFF5A6478);
                    g.fill(bx + 1, by + 1, bx + 11, by + 11, on ? 0xFF3DDC84 : 0xFF0E1116);
                    g.text(font, row.label, bx + 20, ry + 7, 0xFFFFFFFF, true);
                } else {
                    g.text(font, row.label, px + PAD, ry + 7, 0xFFFFD166, true);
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
