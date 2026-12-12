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

    private static final String MOD_TITLE = "Crit Counter";
    private static final String PREFIX = "[Crit Counter] ";

    private static final int KILL_CREDIT_TICKS = 200;       // a kill counts if you hit them in the last 10s
    private static final int IDLE_FORGET_TICKS = 1200;      // forget a player after 60s without hits
    private static final float FORGET_DISTANCE = 100.0f;    // forget a player 100+ blocks away
    private static final int MISSING_FORGET_TICKS = 100;    // forget a player out of view for 5s
    private static final int VANISH_KILL_TICKS = 60;        // vanish/teleport within 3s of your hit
    private static final int COMBO_TIMEOUT_TICKS = 60;      // combo resets after 3s without a hit
    private static final double VICTIM_TELEPORT_BLOCKS = 60.0; // they jump this far in one tick = sent away
    private static final double SELF_TELEPORT_BLOCKS = 50.0;   // you jump this far in one tick = new lobby

    // ---- Settings (saved to config/crit-counter.properties) ----
    private static boolean killMessage = true;
    private static boolean showCombo = true;
    private static boolean showHit = true;

    // ---- Stats (reset on death and whenever the server/lobby/world changes) ----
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
        Vec3 lastPos;
    }

    private static final Map<UUID, HitData> tracked = new HashMap<>();
    private static long tickCounter = 0;
    private static KeyMapping menuKey;

    private Object lastLevel = null;
    private float lastHealth = -1f;
    private boolean wasDead = false;
    private Vec3 lastSelfPos = null;

    @Override
    public void onInitializeClient() {
        loadConfig();

        // Keybind that opens the menu (default K, changeable in Controls)
        KeyMapping.Category category =
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("crittracker", "main"));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "Open Crit Counter menu",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                category));

        // 1. Record your attacks on other players
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!level.isClientSide()) return InteractionResult.PASS;

            LocalPlayer self = Minecraft.getInstance().player;
            if (self == null || player != self) return InteractionResult.PASS;
            if (!(entity instanceof Player target) || target == self || isOut(target)) {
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

            // New world object = switched server/lobby, dimension change, joined or left a server
            if (client.level != lastLevel) {
                resetStats();
                lastLevel = client.level;
                lastHealth = -1f;
                lastSelfPos = null;
            }
            if (client.level == null || client.player == null) return;

            // Teleported very far in one tick = sent to another lobby/spawn
            Vec3 myPos = client.player.position();
            if (lastSelfPos != null && myPos.distanceTo(lastSelfPos) > SELF_TELEPORT_BLOCKS) {
                resetStats();
            }
            lastSelfPos = myPos;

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
                    Vec3 vp = victim.position();
                    boolean sentAway = d.lastPos != null
                            && vp.distanceTo(d.lastPos) > VICTIM_TELEPORT_BLOCKS
                            && tickCounter - d.lastHitTick <= VANISH_KILL_TICKS;
                    d.lastPos = vp;

                    if (isOut(victim)) {
                        // 0 hearts, dead, or switched to spectator
                        if (tickCounter - d.lastHitTick <= KILL_CREDIT_TICKS) announceKill(client.player, d);
                        it.remove(); // reset this player's count immediately
                    } else if (sentAway) {
                        if (d.crits > 0) announceKill(client.player, d);
                        it.remove();
                    } else if (victim.distanceTo(client.player) >= FORGET_DISTANCE
                            || tickCounter - d.lastHitTick > IDLE_FORGET_TICKS) {
                        it.remove(); // fight over, no message
                    }
                } else if (tickCounter - d.lastHitTick <= VANISH_KILL_TICKS) {
                    // Despawned right after your hit (some servers remove players instead of killing them)
                    if (d.crits > 0) announceKill(client.player, d);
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

    private static void announceKill(LocalPlayer player, HitData d) {
        if (killMessage) {
            sendMessage(player, "You killed " + d.name + " with " + d.crits + " critical hits!");
        }
        if (showCombo) {
            sendMessage(player, "Longest combo: " + longestCombo);
        }
        if (showHit) {
            sendMessage(player, String.format(Locale.ROOT, "Longest hit: %.2f blocks", longestHit));
        }
    }

    private static void sendMessage(LocalPlayer player, String text) {
        Component msg = Component.literal(PREFIX).withStyle(ChatFormatting.GOLD)
                .append(Component.literal(text).withStyle(ChatFormatting.WHITE));
        player.sendSystemMessage(msg); // local chat only, nothing goes to the server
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
            showCombo = Boolean.parseBoolean(p.getProperty("showCombo", "true"));
            showHit = Boolean.parseBoolean(p.getProperty("showHit", "true"));
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("killMessage", String.valueOf(killMessage));
        p.setProperty("showCombo", String.valueOf(showCombo));
        p.setProperty("showHit", String.valueOf(showHit));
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
            rows.add(new Row("Kill message (crit count)", () -> killMessage, v -> killMessage = v, null));
            rows.add(new Row("Longest combo", () -> showCombo, v -> showCombo = v, null));
            rows.add(new Row("Longest hit", () -> showHit, v -> showHit = v, null));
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
