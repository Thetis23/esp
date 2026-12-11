package com.example.addon.modules;

import com.example.addon.AddonTemplate;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.network.packet.s2c.play.BlockBreakingProgressS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerRemoveS2CPacket;
import net.minecraft.util.math.BlockPos;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/** All-in-one: Drill Area ESP + Anti Vanish (tab removal check + ghost check). */
public class DrillWatch extends Module {
    private final SettingGroup sgDrill = settings.createGroup("Drill ESP");
    private final SettingGroup sgRender = settings.createGroup("Drill Render");
    private final SettingGroup sgVanish = settings.createGroup("Anti Vanish");

    // ---- Drill ESP settings ----
    private final Setting<Boolean> drillEsp = sgDrill.add(new BoolSetting.Builder()
        .name("drill-esp").description("Highlight blocks other players are mining and their drill area.")
        .defaultValue(true).build());
    private final Setting<Integer> expireSeconds = sgDrill.add(new IntSetting.Builder()
        .name("expire-time").description("Seconds before a drill area is forgotten.")
        .defaultValue(30).min(1).sliderMax(300).build());
    private final Setting<Boolean> ignoreSelf = sgDrill.add(new BoolSetting.Builder()
        .name("ignore-self").defaultValue(true).build());
    private final Setting<Double> maxDistance = sgDrill.add(new DoubleSetting.Builder()
        .name("max-distance").description("0 = unlimited.").defaultValue(128).min(0).sliderMax(512).build());

    private final Setting<Boolean> renderCurrent = sgRender.add(new BoolSetting.Builder()
        .name("render-current-block").defaultValue(true).build());
    private final Setting<Boolean> renderArea = sgRender.add(new BoolSetting.Builder()
        .name("render-area").defaultValue(true).build());
    private final Setting<ShapeMode> shapeMode = sgRender.add(new EnumSetting.Builder<ShapeMode>()
        .name("shape-mode").defaultValue(ShapeMode.Both).build());
    private final Setting<SettingColor> blockSide = sgRender.add(new ColorSetting.Builder()
        .name("block-side-color").defaultValue(new SettingColor(255, 80, 0, 60)).build());
    private final Setting<SettingColor> blockLine = sgRender.add(new ColorSetting.Builder()
        .name("block-line-color").defaultValue(new SettingColor(255, 80, 0, 255)).build());
    private final Setting<SettingColor> areaSide = sgRender.add(new ColorSetting.Builder()
        .name("area-side-color").defaultValue(new SettingColor(255, 200, 0, 25)).build());
    private final Setting<SettingColor> areaLine = sgRender.add(new ColorSetting.Builder()
        .name("area-line-color").defaultValue(new SettingColor(255, 200, 0, 200)).build());

    // ---- Anti Vanish settings ----
    private final Setting<Boolean> tabRemoval = sgVanish.add(new BoolSetting.Builder()
        .name("tab-removal-check").description("Alert when a nearby player vanishes from the tab list.")
        .defaultValue(true).build());
    private final Setting<Boolean> ghostCheck = sgVanish.add(new BoolSetting.Builder()
        .name("ghost-check").description("Alert when a loaded player has no tab list entry.")
        .defaultValue(true).build());
    private final Setting<Integer> ghostDelay = sgVanish.add(new IntSetting.Builder()
        .name("ghost-delay").description("Ticks without a tab entry before alerting.")
        .defaultValue(40).min(5).sliderMax(200).visible(ghostCheck::get).build());
    private final Setting<Boolean> notifyOnce = sgVanish.add(new BoolSetting.Builder()
        .name("notify-once").defaultValue(true).build());

    // ---- State ----
    private final Map<Integer, Drill> drills = new ConcurrentHashMap<>();
    private final Queue<UUID> removed = new ConcurrentLinkedQueue<>();
    private final Map<UUID, Integer> ghostTicks = new HashMap<>();
    private final Set<UUID> alerted = new HashSet<>();

    public DrillWatch() {
        super(AddonTemplate.CATEGORY, "drill-watch", "Drill area ESP + anti vanish in one module.");
    }

    @Override
    public void onDeactivate() {
        drills.clear(); removed.clear(); ghostTicks.clear(); alerted.clear();
    }

    // ---- Packets (network thread: only touch thread-safe collections) ----
    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        if (drillEsp.get() && event.packet instanceof BlockBreakingProgressS2CPacket p) {
            if (mc.world == null) return;
            int id = p.getEntityId();
            if (ignoreSelf.get() && mc.player != null && id == mc.player.getId()) return;
            BlockPos pos = p.getPos();
            drills.compute(id, (k, d) -> {
                if (d == null) d = new Drill();
                d.update(pos, p.getProgress());
                return d;
            });
        }

        if (tabRemoval.get() && event.packet instanceof PlayerRemoveS2CPacket p) {
            removed.addAll(p.profileIds());
        }
    }

    // ---- Anti Vanish ----
    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.world == null || mc.player == null || mc.getNetworkHandler() == null) return;

        UUID id;
        while ((id = removed.poll()) != null) {
            PlayerEntity target = mc.world.getPlayerByUuid(id);
            if (target != null && target != mc.player) alert(target, "removed from tab list while still nearby");
        }

        if (ghostCheck.get()) {
            Set<UUID> seen = new HashSet<>();
            for (PlayerEntity p : mc.world.getPlayers()) {
                if (p == mc.player) continue;
                UUID uuid = p.getUuid();
                seen.add(uuid);
                if (mc.getNetworkHandler().getPlayerListEntry(uuid) == null) {
                    int t = ghostTicks.merge(uuid, 1, Integer::sum);
                    if (t >= ghostDelay.get()) alert(p, "loaded but not in tab list");
                } else {
                    ghostTicks.remove(uuid);
                    alerted.remove(uuid);
                }
            }
            ghostTicks.keySet().retainAll(seen);
        }
    }

    private void alert(PlayerEntity p, String reason) {
        if (notifyOnce.get() && !alerted.add(p.getUuid())) return;
        warning("Possible vanish: (highlight)%s(default) %s at (%d, %d, %d).",
            p.getName().getString(), reason, p.getBlockX(), p.getBlockY(), p.getBlockZ());
    }

    // ---- Drill ESP render ----
    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!drillEsp.get()) return;
        long now = System.currentTimeMillis();
        long ttl = expireSeconds.get() * 1000L;
        double maxDist = maxDistance.get();

        drills.entrySet().removeIf(e -> now - e.getValue().lastUpdate > ttl);

        for (Drill d : drills.values()) {
            if (mc.player != null && maxDist > 0
                && mc.player.squaredDistanceTo(d.current.getX(), d.current.getY(), d.current.getZ()) > maxDist * maxDist) continue;

            if (renderArea.get() && d.hasArea) {
                event.renderer.box(d.minX, d.minY, d.minZ, d.maxX + 1, d.maxY + 1, d.maxZ + 1,
                    areaSide.get(), areaLine.get(), shapeMode.get(), 0);
            }
            if (renderCurrent.get() && d.active) {
                event.renderer.box(d.current, blockSide.get(), blockLine.get(), shapeMode.get(), 0);
            }
        }
    }

    @Override
    public String getInfoString() {
        return drillEsp.get() ? String.valueOf(drills.size()) : null;
    }

    private static class Drill {
        BlockPos current = BlockPos.ORIGIN;
        boolean active, hasArea;
        int minX, minY, minZ, maxX, maxY, maxZ;
        volatile long lastUpdate;

        void update(BlockPos pos, int progress) {
            lastUpdate = System.currentTimeMillis();
            current = pos;
            active = progress >= 0 && progress <= 9;
            if (!hasArea) {
                minX = maxX = pos.getX(); minY = maxY = pos.getY(); minZ = maxZ = pos.getZ();
                hasArea = true;
            } else {
                minX = Math.min(minX, pos.getX()); maxX = Math.max(maxX, pos.getX());
                minY = Math.min(minY, pos.getY()); maxY = Math.max(maxY, pos.getY());
                minZ = Math.min(minZ, pos.getZ()); maxZ = Math.max(maxZ, pos.getZ());
            }
        }
    }
}
