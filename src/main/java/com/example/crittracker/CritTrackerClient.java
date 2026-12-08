package com.example.crittracker;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

public class CritTrackerClient implements ClientModInitializer {

    /** A kill only counts if your last hit on the victim was within this many ticks (200 = 10s). */
    private static final int CREDIT_WINDOW_TICKS = 200;

    /** Vanilla also requires a mostly charged attack and no sprinting for a crit. Off by default to match your spec. */
    private static final boolean REQUIRE_FULL_CHARGE = false;
    private static final boolean EXCLUDE_SPRINTING = false;

    /** Send the message even if the victim took 0 crits from you. */
    private static final boolean MESSAGE_WHEN_ZERO_CRITS = true;

    private static final class HitData {
        String name;
        int crits;
        long lastHitTick;
    }

    private final Map<UUID, HitData> tracked = new HashMap<>();
    private long tickCounter = 0;
    private Object lastLevel = null;

    @Override
    public void onInitializeClient() {
        // 1. Record attacks (fires client-side when the local player left-clicks an entity)
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (!level.isClientSide()) return InteractionResult.PASS;

            LocalPlayer self = Minecraft.getInstance().player;
            if (self == null || player != self) return InteractionResult.PASS;
            if (!(entity instanceof Player target) || target == self) return InteractionResult.PASS;

            HitData data = tracked.computeIfAbsent(target.getUUID(), id -> new HitData());
            data.name = target.getName().getString();
            data.lastHitTick = tickCounter;
            if (isCrit(self)) {
                data.crits++;
            }
            return InteractionResult.PASS; // never cancel the attack
        });

        // 2. Detect deaths each tick (and reset when the world changes)
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickCounter++;

            // New world object = dimension change, joined a server, or left one
            if (client.level != lastLevel) {
                tracked.clear();
                lastLevel = client.level;
            }

            if (client.level == null || client.player == null || tracked.isEmpty()) return;

            Iterator<Map.Entry<UUID, HitData>> it = tracked.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, HitData> entry = it.next();
                Player victim = client.level.getPlayerByUUID(entry.getKey());
                if (victim == null) continue; // out of render range: keep data

                if (victim.isDeadOrDying() || victim.getHealth() <= 0.0F) {
                    HitData data = entry.getValue();
                    boolean credited = tickCounter - data.lastHitTick <= CREDIT_WINDOW_TICKS;
                    if (credited && (data.crits > 0 || MESSAGE_WHEN_ZERO_CRITS)) {
                        sendLocalMessage(client.player, data.name, data.crits);
                    }
                    it.remove(); // reset immediately on death
                }
            }
        });

        // 3. Reset on disconnect / join
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> tracked.clear());
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> tracked.clear());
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

    private static void sendLocalMessage(LocalPlayer player, String name, int crits) {
        Component msg = Component.literal("[Crit Tracker] ").withStyle(ChatFormatting.GOLD)
                .append(Component.literal("You killed " + name + " with " + crits + " critical hits!")
                        .withStyle(ChatFormatting.WHITE));
        // Local chat HUD only; nothing is sent to the server.
        player.sendSystemMessage(msg);
    }
}
