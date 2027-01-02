package com.abcdwater;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Mod(ABCDwaterMod.MODID)
public class ABCDwaterMod {
    public static final String MODID = "abcdwater";

    public ABCDwaterMod() {
        System.out.println("[ABCDwater] Loaded!");
        NeoForge.EVENT_BUS.register(new WaterClutchHandler());
    }
}

/** 一次落点预测的结果。ticks = 还有多少 tick 落地（1 = 下一 tick 落地）。 */
record Landing(boolean found, boolean safe, BlockPos intercept, BlockPos waterPos, int ticks, double fallDist) {
    static final Landing NONE = new Landing(false, false, null, null, -1, 0);
    static final Landing SAFE = new Landing(true, true, null, null, -1, 0);
}

class WaterClutchHandler {
    private static final long CLUTCH_COOLDOWN_MS = 800;
    private long lastClutchTime = 0;

    // Water recycle state
    private BlockPos recycleTarget = null;
    private int recycleAttempts = 0;

    // ====== 落点预测（按原版 travelInAir 的顺序，见 predictLanding 注释）======
    private static final double GRAVITY = 0.08;          // Player 默认重力/tick²
    private static final double V_DRAG = 0.98;          // 垂直阻力
    private static final double H_FRICTION = 0.91;      // 空中水平摩擦
    private static final int MAX_PREDICT_TICKS = 200;    // 最多往前模拟 10 秒
    // 预测坠落距离的容错余量：宁可多放一次水，也不冒险让玩家掉血
    private static final double FALL_SAFETY_MARGIN = 0.1;

    // ====== 岩浆收水的灼烧代价（26.1.2 Entity 字节码核实）======
    // lavaHurt：4 点/10 tick，进岩浆第一跳立即结算（舀走流程约 2~4 tick，只会挨第一跳）
    // lavaIgnite：进岩浆即着火 15 秒，着火每秒 1 点；抗火药水对岩浆和着火全部免疫
    private static final double LAVA_HIT = 4.0;
    private static final double FIRE_AFTER = 15.0;

    // ====== 落地前接管移动 ======
    private static final int TAKEOVER_AT_TICKS = 4;      // 距落地 ≤ 4 tick 开始接管
    private static final int TAKEOVER_RELEASE_TICKS = 8; // 落点又变远（> 8 tick）就解除
    private static final int TAKEOVER_MAX_TICKS = 12;    // 兜底：最多接管 12 tick，防止锁死
    private static final String RELEASE_CHAT_TEXT = "---";
    private boolean takeover = false;
    private int takeoverTicks = 0;
    private KeyMapping[] moveKeysCache = null;

    // 舀水两段式：aim tick 对准水方块（朝向随下一 tick 的正常移动包同步给服务器），
    // 下一 tick 的 Post 里右击并恢复视角。不伪造任何移动包序，反作弊无从判非法。
    private float scoopAimYaw = Float.NaN;
    private float scoopAimPitch = Float.NaN;

    // 「这次没用上水桶」的聊天提示：每次坠落只提示一次
    private boolean noWaterNoteShown = false;

    // ====== 坠落观察与现场快照 ======
    private List<double[]> trajectory = null;       // 本次坠落的每 tick 玩家位置
    private boolean clutchWatch = false;            // 放水成功后进入观察窗：预期一滴血不掉
    private float healthAtClutch = Float.MAX_VALUE;
    private long clutchPlacedMs = 0;
    private double predictedFallAtClutch = 0;       // 放水时的预判数据，受伤后写进快照
    private double predictedDmgAtClutch = 0;
    private BlockPos predictedFluidAtClutch = null;

    /** 接管期间要释放的移动键（移动方向 + 跳 + 疾跑 + 潜行）。 */
    private KeyMapping[] moveKeys() {
        if (moveKeysCache == null) {
            var o = Minecraft.getInstance().options;
            moveKeysCache = new KeyMapping[]{
                o.keyUp, o.keyDown, o.keyLeft, o.keyRight, o.keyJump, o.keySprint, o.keyShift};
        }
        return moveKeysCache;
    }

    private boolean isScoopableFluid(BlockState state) {
        var b = state.getBlock();
        return b == Blocks.WATER || b == Blocks.BUBBLE_COLUMN || b == Blocks.LAVA;
    }
    private boolean isSafeLanding(BlockState state) {
        var b = state.getBlock();
        return b == Blocks.WATER || b == Blocks.BUBBLE_COLUMN
            || b == Blocks.KELP || b == Blocks.KELP_PLANT || b == Blocks.LAVA
            || b == Blocks.SEAGRASS || b == Blocks.TALL_SEAGRASS;
    }

    /**
     * 用碰撞箱底面的 4 个角点做落点判定。
     *
     * 玩家碰撞箱宽 = getBbWidth()（默认 0.6），底面 4 个角点：
     *   (x ± w/2, y, z ± w/2)，floor 后落在 1~4 个方块列里。
     * 玩家下落时，哪个方块列的碰撞体顶面先托住脚底，就是「拦截方块」。
     * 几个列同时拦截（顶面等高）时任意取一个 —— 这里取离玩家中心最近的那个。
     * 顶面高度用 getCollisionShape().max(Y)，所以半砖/床/栅栏等非完整方块也算得准。
     *
     * 每一步按原版 travelInAir 的顺序：
     *   1. 先按当前速度位移
     *   2. 水平速度 × 0.91（脚下方块的摩擦）
     *   3. 垂直速度 = (vy - 0.08) × 0.98
     * 接管期间玩家输入已归零，所以模拟里不含输入加速度。
     */
    private Landing predictLanding(LocalPlayer p, ClientLevel level) {
        double x = p.getX(), y = p.getY(), z = p.getZ();
        Vec3 v = p.getDeltaMovement();
        double vx = v.x, vy = v.y, vz = v.z;
        double fall = p.fallDistance;
        double half = p.getBbWidth() / 2.0;
        int minY = level.getMinY();

        for (int t = 1; t <= MAX_PREDICT_TICKS; t++) {
            double prevY = y;          // 位移前的脚底高度
            x += vx; y += vy; z += vz;
            vx *= H_FRICTION; vz *= H_FRICTION;
            vy = (vy - GRAVITY) * V_DRAG;
            double dropped = prevY - y;                 // 本 tick 的下落量
            if (y < minY) return Landing.NONE;  // 掉出世界

            // 底面 4 个角点所在的方块列
            int minX = Mth.floor(x - half), maxX = Mth.floor(x + half);
            int minZ = Mth.floor(z - half), maxZ = Mth.floor(z + half);

            BlockPos intercept = null;
            double topBest = Double.NEGATIVE_INFINITY, distBest = Double.MAX_VALUE;
            boolean liquid = false;

            // 本步脚底从 prevY 落到 y，只可能被顶面落在 [y, prevY] 区间里的方块拦截，
            // 所以只需扫这一小段，不必每 tick 把整根方块列都查一遍。
            int from = Mth.floor(prevY), to = Mth.floor(y);
            for (int bx = minX; bx <= maxX; bx++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    for (int yy = from; yy >= to; yy--) {
                        BlockPos pos = new BlockPos(bx, yy, bz);
                        BlockState s = level.getBlockState(pos);
                        if (s.isAir()) continue;
                        if (isSafeLanding(s)) { liquid = true; continue; }
                        VoxelShape shape = s.getCollisionShape(level, pos);
                        if (shape.isEmpty()) continue;      // 火把/草等没有碰撞体，不拦截
                        double top = yy + shape.max(Direction.Axis.Y);
                        if (top > prevY + 1e-9) continue;   // 顶面高于原脚底：是侧面挡住，不算落地
                        if (y > top) continue;              // 还没落到这个顶面
                        double d = (bx + 0.5 - x) * (bx + 0.5 - x) + (bz + 0.5 - z) * (bz + 0.5 - z);
                        if (top > topBest || (top == topBest && d < distBest)) {
                            topBest = top; distBest = d; intercept = pos;
                        }
                    }
                }
            }
            // 有方块拦截就必须放水（哪怕旁边一列是水）；没有拦截、但脚底进了液体，算安全落地
            // fallDistance 只累加到脚底实际停住的高度：落地 tick 会被顶面截停，不能按整段位移算
            if (intercept != null) {
                return new Landing(true, false, intercept, intercept.above(), t,
                    fall + Math.max(0.0, prevY - topBest));
            }
            if (liquid) return Landing.SAFE;
            fall += Math.max(0.0, dropped);
        }
        return Landing.NONE;
    }

    /** 聊天栏里输入「---」即视为解除指令（不必回车发送）。 */
    private boolean releaseTextTyped(Minecraft mc) {
        if (!(mc.screen instanceof ChatScreen screen)) return false;
        for (var l : screen.children()) {
            if (l instanceof EditBox box && box.getValue().strip().equals(RELEASE_CHAT_TEXT)) return true;
        }
        return false;
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;

        var p = mc.player;
        var level = mc.level;

        // ========= 坠落观察：轨迹记录 + 放水后受伤监测 =========
        // 轨迹：空中每 tick 记一次位置（放水后仍受伤时随快照保存）
        if (!p.onGround() && !p.isInWater() && !p.isInLava()) {
            if (trajectory == null) trajectory = new ArrayList<>();
            if (trajectory.size() < 600) trajectory.add(new double[]{p.getX(), p.getY(), p.getZ()});
        } else if (!clutchWatch && trajectory != null) {
            trajectory = null;   // 正常落地且没有待观察的放水：丢弃旧轨迹
        }
        // 受伤监测：放水成功本应一滴血不掉；观察窗内掉血 → 保存现场快照（覆盖式）
        if (clutchWatch) {
            float hp = p.getHealth();
            if (hp < healthAtClutch - 0.01f) {
                clutchWatch = false;
                saveFallDump(mc, p, hp);
            } else if (System.currentTimeMillis() - clutchPlacedMs > 10000) {
                clutchWatch = false;   // 10 秒平安无事：观察结束
                trajectory = null;
            }
        }

        // ========= 接管：释放移动键 =========
        // v2.4.0：不再包装/伪造输入（会被服务器反作弊判为「非法玩家移动的数据包」），
        // 改成把移动键的按键状态按下去（setDown(false)），效果等同玩家真的松开了键——
        // 本地物理、发给服务器的输入和移动包三者天然一致。
        // 松开的键在接管结束后由系统的按键重复事件自动恢复按住状态（约 0.5 秒内）。
        if (takeover) {
            takeoverTicks++;
            for (KeyMapping k : moveKeys()) k.setDown(false);
            if (releaseTextTyped(mc)) endTakeover(mc, "chat");
            else if (p.onGround() || p.isInWater() || p.isInLava()) endTakeover(mc, "land");
            else if (takeoverTicks > TAKEOVER_MAX_TICKS) endTakeover(mc, "timeout");
        }

        // ========= RECYCLE: 落地后收回水 =========
        // 舀水的真实路径（26.1.2 BucketItem 反编译）：空桶没有 useOn 重载，只走 use()，
        // 内部用「只命中水源」的视线射线（射程 = player.blockInteractionRange()，默认 4.5），
        // 且服务器的射线用的是上一次移动包的朝向（不采信右击包里的旋转）。
        // 所以收水用两段式：本 tick 只把视线对准水方块中心 → 下一 tick 的正常移动包
        // 会把该朝向带给服务器 → 那时再右击。全程不伪造包序，反作弊无从判非法。
        if (recycleTarget != null) {
            if (!isScoopableFluid(level.getBlockState(recycleTarget))) {
                restoreScoopAim(p);          // 水没了：把对准水时改掉的视角还回去
                recycleTarget = null;
                recycleAttempts = 0;
            } else {
                boolean waiting = !p.onGround() && !p.isInWater();   // 还在空中/坠落：等落地，不烧次数
                double eyeDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(recycleTarget));
                if (waiting || eyeDist > p.blockInteractionRange() + 1.5) {
                    restoreScoopAim(p);      // 落地/走远前先把视角还回去，改天再收
                    // 放下的水是水源不会自己消失：等落地/回来再收，不烧次数
                } else {
                    Inventory inv = p.getInventory();
                    int bucketSlot = -1;
                    for (int i = 0; i < 9; i++) {
                        if (inv.getItem(i).is(Items.BUCKET)) {
                            bucketSlot = i;
                            break;
                        }
                    }
                    if (bucketSlot < 0) {
                        restoreScoopAim(p);  // 没有空桶：不烧次数，等玩家腾出桶再收
                    } else {
                        int prev = inv.getSelectedSlot();
                        if (bucketSlot != prev) inv.setSelectedSlot(bucketSlot);
                        boolean ok;
                        if (!Float.isNaN(scoopAimYaw)) {
                            // aim tick：朝向已随上一 tick 的正常移动包同步给服务器，现在右击并恢复视角
                            forceAim(p, recycleTarget);
                            InteractionResult result = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
                            p.setYRot(scoopAimYaw);
                            p.setXRot(scoopAimPitch);
                            scoopAimYaw = Float.NaN;
                            ok = result.consumesAction();
                        } else {
                            // 对准 tick：本 tick 只把视线转向水方块中心，右击放到下一 tick
                            scoopAimYaw = p.getYRot();
                            scoopAimPitch = p.getXRot();
                            forceAim(p, recycleTarget);
                            ok = false;
                        }
                        if (bucketSlot != prev) inv.setSelectedSlot(prev);
                        if (ok) {
                            System.out.println("[ABCDwater] Water recycled! at=" + recycleTarget);
                            // 水没了 → 下一 tick isWaterBlock 为假，自动清空 target
                        } else if (++recycleAttempts > 40) {
                            restoreScoopAim(p);
                            System.out.println("[ABCDwater] Recycle gave up after " + recycleAttempts + " attempts");
                            recycleTarget = null;
                            recycleAttempts = 0;
                        }
                    }
                }
            }
        }

        // ========= CLUTCH: 预测落点 → 落地前接管 → 最后一 tick 放水 =========

        // 不适合放水的情形：直接返回，已开始的接管也一并解除
        String skip = null;
        if (p.onGround()) skip = "ground";
        else if (p.isCreative() || p.isSpectator()) skip = "creative";
        else if (p.getAbilities().flying) skip = "flying";
        else if (p.isFallFlying()) skip = "elytra";
        else if (p.isInWater() || p.isInLava()) skip = "liquid";
        else if (p.onClimbable()) skip = "climbing";             // 梯子/藤蔓上：不会摔，也不符合自由落体模型
        else if (p.hasEffect(MobEffects.SLOW_FALLING) || p.hasEffect(MobEffects.LEVITATION)) skip = "effect";
        if (skip != null) {
            noWaterNoteShown = false;   // 落地/入水等：下一次坠落重新允许提示
            endTakeover(mc, skip);
            return;
        }
        // 注意：这里不再有「已下落不足 N 格就不预测」的门槛——
        // 目标是有桶且放得了就一滴血不掉，所以从离地第一 tick 起就预测（含 3~4 格的短摔）。

        // Cooldown（只拦重复放水，不打断进行中的接管）
        long now = System.currentTimeMillis();
        if (now - lastClutchTime < CLUTCH_COOLDOWN_MS) return;

        // — 落点预测：碰撞箱底面 4 角点 → 拦截方块（见 predictLanding）—
        Landing landing = predictLanding(p, level);

        if (!landing.found() || landing.safe()) {
            if (landing.safe()) {
                noWaterNoteShown = false;   // 落点是液体：下一次坠落重新允许提示
                endTakeover(mc, "landing-now-safe");
            }
            return;
        }

        // 按原版公式结算的摔落伤害；为 0 就不用救
        double fallDmg = fallDamageOf(p, landing.fallDist());
        if (fallDmg <= 0) {
            endTakeover(mc, "no-damage");
            return;
        }

        // 落点又变远 / 预测不到 → 解除接管
        if (takeover && (landing.ticks() > TAKEOVER_RELEASE_TICKS || landing.ticks() < 1)) {
            endTakeover(mc, "landing-moved");
        }

        // —— 选容器：优先水桶（无灼烧）；下界的水放不出来；没水桶时按伤害比较决定岩浆 ——
        // 凡是没用上水桶的（用岩浆/权衡后不用/没桶），聊天栏都要有体现；每坠落只提示一次
        boolean nether = level.dimension() == Level.NETHER;
        Inventory inv = p.getInventory();
        int waterSlot = findWaterBucketSlot(inv);
        int lavaSlot = findBucketSlot(inv, Items.LAVA_BUCKET);
        String fluid;
        int containerSlot;
        if (waterSlot >= 0 && !nether) {
            fluid = "water";
            containerSlot = waterSlot;
        } else {
            double burn = lavaBurnDamage(p);
            if (lavaSlot < 0) {
                if (!noWaterNoteShown) {
                    noWaterNoteShown = true;
                    mc.gui.getChat().addClientSystemMessage(Component.translatable("message.abcdwater.noteNoBucket"));
                }
                endTakeover(mc, nether ? "nether-no-lava" : "no-bucket");
                return;
            }
            if (fallDmg <= burn) {
                if (!noWaterNoteShown) {
                    noWaterNoteShown = true;
                    mc.gui.getChat().addClientSystemMessage(Component.translatable(
                        "message.abcdwater.noteNoLava",
                        String.format("%.0f", fallDmg), String.format("%.0f", burn)));
                }
                endTakeover(mc, "lava-not-worth");
                return;
            }
            fluid = "lava";
            containerSlot = lavaSlot;
        }

        BlockPos belowFeet = landing.intercept();  // 拦截方块（放流体目标）
        double accumFall = landing.fallDist();

        // — 落地前 4 tick：接管移动，让玩家的移动输入失效，保证预测的落点不变 —
        if (!takeover && landing.ticks() <= TAKEOVER_AT_TICKS) {
            takeover = true;
            takeoverTicks = 0;
            for (KeyMapping k : moveKeys()) k.setDown(false);
            BlockPos w = landing.waterPos();
            mc.gui.getChat().addClientSystemMessage(Component.translatable(
                "message.abcdwater.takeover", w.getX(), w.getY(), w.getZ(), landing.ticks(),
                Component.translatable("lava".equals(fluid)
                    ? "message.abcdwater.fluid.lava" : "message.abcdwater.fluid.water")));
            System.out.println("[ABCDwater] Takeover ON(" + fluid + "): landing=" + w + " in " + landing.ticks() + " ticks");
        }

        // 还没到最后一 tick：只接管，不放水
        if (landing.ticks() > 1) return;

        // Check distance: can we reach the ground face by looking down?
        double eyeY = p.getEyeY();
        double faceY = belowFeet.getY() + 1.0;
        double distToFace = eyeY - faceY;
        if (distToFace > 4.4 || distToFace < 0.3) {
            System.out.println("[ABCDwater] Can't reach: " + String.format("%.2f", distToFace));
            return;
        }

        int prevSlot = inv.getSelectedSlot();
        if (containerSlot != prevSlot) inv.setSelectedSlot(containerSlot);

        // —— 潜行放置判定：正下方命中箱子/按钮/门等可交互方块时，不潜行右键会被方块交互拦下 ——
        // 复刻放水的俯视射线拿到命中方块，再按原版语义试触发一次「方块右键」；
        // 会消耗交互 → 放水期间潜行（空中潜行不影响放水与移动）。
        boolean prevSneak = p.isShiftKeyDown();
        if (!prevSneak && detectNeedsSneak(mc, p)) p.setShiftKeyDown(true);

        // Method 1: look down + useItem (raytrace to block face)
        float prevXRot = p.getXRot();
        float prevYRot = p.getYRot();
        p.setXRot(90.0f);
        InteractionResult result = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
        boolean success = result.consumesAction();

        if (!success) {
            // Method 2: fallback — direct block interaction
            double centerDist = p.getEyeY() - (belowFeet.getY() + 0.5);
            if (centerDist <= 4.4) {
                Vec3 hitVec = Vec3.atBottomCenterOf(belowFeet).add(0, 1, 0);
                BlockHitResult bh = new BlockHitResult(hitVec, Direction.UP, belowFeet, false);
                result = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, bh);
                success = result.consumesAction();
            }
        }

        p.setXRot(prevXRot);
        p.setYRot(prevYRot);
        if (!prevSneak) p.setShiftKeyDown(false);
        if (containerSlot != prevSlot) inv.setSelectedSlot(prevSlot);

        // —— 成功验证：consumesAction 也可能是方块交互（Method 2 落在箱子上）——
        // 以客户端预测里真的出现可舀流体为准，并让回收瞄准实际放置的位置
        BlockPos placed = success ? findPlacedFluid(level, landing.waterPos()) : null;
        success = placed != null;

        if (success) {
            // 流体已放 — 记住实际位置，落地后舀回来
            recycleTarget = placed;
            recycleAttempts = 0;
            // 游戏内提示，跟随游戏语言（assets/abcdwater/lang/{en_us,zh_cn}.json）
            // 26.1 起 ChatComponent.addMessage 按来源拆分（javap 26.1.2 client.jar 核实）
            mc.gui.getChat().addClientSystemMessage(Component.translatable(
                "lava".equals(fluid) ? "message.abcdwater.clutchLava" : "message.abcdwater.clutch",
                String.format("%.1f", accumFall),
                "lava".equals(fluid) ? String.format("%.0f", lavaBurnDamage(p)) : "0"));
            System.out.println("[ABCDwater] CLUTCH(" + fluid + ")! predicted fall="
                + String.format("%.2f", accumFall)
                + " burn=" + String.format("%.1f", "lava".equals(fluid) ? lavaBurnDamage(p) : 0)
                + " fluidAt=" + placed);
            // 水路进入观察窗：本应一滴血不掉；若仍掉血，保存现场快照
            // （岩浆路永远有 4 点岩浆伤害，不观察）
            if ("water".equals(fluid)) {
                clutchWatch = true;
                healthAtClutch = p.getHealth();
                clutchPlacedMs = now;
                predictedFallAtClutch = accumFall;
                predictedDmgAtClutch = fallDmg;
                predictedFluidAtClutch = placed;
            }
        } else {
            System.out.println("[ABCDwater] Clutch FAILED: " + result);
        }

        lastClutchTime = now;
    }

    /**
     * 潜行放置判定：复刻放水的俯视射线（COLLIDER + 流体 NONE），拿到命中方块后
     * 按原版语义试触发一次「方块右键」——会消耗交互的方块（箱子/按钮/门等）
     * 会拦下不潜行的右键，此时放水前需要潜行。
     * 注：客户端试触发对按钮类方块可能有 1 tick 的视觉预测，服务器会自动回滚。
     */
    private boolean detectNeedsSneak(Minecraft mc, LocalPlayer p) {
        try {
            Vec3 eye = p.getEyePosition();
            Vec3 end = eye.add(p.calculateViewVector(p.getXRot(), p.getYRot()).scale(p.blockInteractionRange()));
            ClipContext ctx = new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p);
            BlockHitResult hit = mc.level.clip(ctx);
            if (hit.getType() != BlockHitResult.Type.BLOCK) return false;
            var state = mc.level.getBlockState(hit.getBlockPos());
            return state.useWithoutItem(mc.level, p, hit).consumesAction();
        } catch (Exception e) {
            return false;
        }
    }

    /** 放水后在预判位置附近找客户端预测里真的出现的可舀流体（没有则 null）。 */
    private BlockPos findPlacedFluid(Level level, BlockPos around) {
        for (int dy = -1; dy <= 1; dy++)
            for (int dx = -2; dx <= 2; dx++)
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos bp = around.offset(dx, dy, dz);
                    if (isScoopableFluid(level.getBlockState(bp))) return bp;
                }
        return null;
    }

    /**
     * 放水后玩家仍受到坠落伤害：把现场快照覆盖写入 config/abcdwater/clutch_fail.json。
     * 内容：时间/维度/玩家状态/预判落点/实际流体位置/每 tick 轨迹/流体周围 7×7×7 方块布局。
     */
    private void saveFallDump(Minecraft mc, LocalPlayer p, float hp) {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("time", Instant.now().toString());
            root.addProperty("dimension", String.valueOf(mc.level.dimension().identifier()));

            JsonObject pl = new JsonObject();
            pl.addProperty("x", p.getX());
            pl.addProperty("y", p.getY());
            pl.addProperty("z", p.getZ());
            pl.addProperty("yaw", p.getYRot());
            pl.addProperty("pitch", p.getXRot());
            pl.addProperty("onGround", p.onGround());
            pl.addProperty("healthNow", hp);
            root.add("player", pl);

            JsonObject pr = new JsonObject();
            if (predictedFluidAtClutch != null) {
                pr.addProperty("fluidPos", predictedFluidAtClutch.getX() + "," + predictedFluidAtClutch.getY() + "," + predictedFluidAtClutch.getZ());
            }
            pr.addProperty("predictedFallDist", predictedFallAtClutch);
            pr.addProperty("predictedFallDamage", predictedDmgAtClutch);
            root.add("predict", pr);

            JsonArray traj = new JsonArray();
            if (trajectory != null) {
                for (double[] t : trajectory) {
                    JsonArray a = new JsonArray();
                    a.add(t[0]); a.add(t[1]); a.add(t[2]);
                    traj.add(a);
                }
            }
            root.add("trajectory", traj);

            JsonObject blocks = new JsonObject();
            BlockPos c = predictedFluidAtClutch != null
                ? predictedFluidAtClutch
                : BlockPos.containing(p.getX(), p.getY(), p.getZ());
            for (int dy = -3; dy <= 3; dy++)
                for (int dx = -3; dx <= 3; dx++)
                    for (int dz = -3; dz <= 3; dz++) {
                        BlockPos bp = c.offset(dx, dy, dz);
                        var st = mc.level.getBlockState(bp);
                        blocks.addProperty(bp.getX() + "," + bp.getY() + "," + bp.getZ(),
                            String.valueOf(BuiltInRegistries.BLOCK.getKey(st.getBlock())));
                    }
            root.add("blocks", blocks);

            Path dir = mc.gameDirectory.toPath().resolve("config").resolve("abcdwater");
            Files.createDirectories(dir);
            Path file = dir.resolve("clutch_fail.json");
            Files.write(file, new GsonBuilder().setPrettyPrinting().create()
                .toJson(root).getBytes(StandardCharsets.UTF_8));
            System.out.println("[ABCDwater] Still took fall damage after clutch! Snapshot saved: " + file);
        } catch (Exception e) {
            System.out.println("[ABCDwater] Save clutch_fail.json failed: " + e);
        }
    }

    /** 把视线对准水方块中心（供舀水两段式使用）。 */
    private void forceAim(LocalPlayer p, BlockPos target) {
        Vec3 d = Vec3.atCenterOf(target).subtract(p.getEyePosition());
        double horiz = Math.sqrt(d.x * d.x + d.z * d.z);
        if (d.x * d.x + d.y * d.y + d.z * d.z < 1e-6) return;
        p.setYRot((float) (Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0));
        p.setXRot((float) (-Math.toDegrees(Math.atan2(d.y, horiz))));
    }

    /** 舀水流程中断时，把对准水方块时改掉的玩家视角还回去。 */
    private void restoreScoopAim(LocalPlayer p) {
        if (!Float.isNaN(scoopAimYaw)) {
            p.setYRot(scoopAimYaw);
            p.setXRot(scoopAimPitch);
            scoopAimYaw = Float.NaN;
        }
    }

    /**
     * 按这个高度落地会掉多少血（按原版公式结算，可能为 0）。
     *
     * 原版公式（26.1.2 LivingEntity.calculateFallDamage 字节码核实）：
     *   伤害 = floor((fallDistance + 1e-6 − SAFE_FALL_DISTANCE) × 倍率 × FALL_DAMAGE_MULTIPLIER)
     * 默认 SAFE_FALL_DISTANCE = 3，且向下取整 —— 所以实际不足 4 格一滴血都不掉，
     * 3~4 格之间放水纯属浪费桶。这里不写死默认值，直接读玩家当前的两个属性
     * （数据包/模组/药水改了判定线也跟得上），再加 0.1 格余量覆盖模拟与浮点误差。
     * 倍率参数只由跳跃提升等降低伤害的效果传入（<1），忽略它只会更保守，不会漏放。
     */
    private double fallDamageOf(LocalPlayer p, double fallDist) {
        double power = fallDist + FALL_SAFETY_MARGIN + 1e-6
            - p.getAttributeValue(Attributes.SAFE_FALL_DISTANCE);
        return Math.max(0.0, Math.floor(power * p.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER)));
    }

    /**
     * 用岩浆收一次水的灼烧代价。抗火药水对岩浆伤害和着火全部免疫 → 0；
     * 否则 = 岩浆内第一跳 4 点 + 舀走后仍着火 15 秒 × 1 点/秒 = 19。
     */
    private double lavaBurnDamage(LocalPlayer p) {
        return p.hasEffect(MobEffects.FIRE_RESISTANCE) ? 0.0 : LAVA_HIT + FIRE_AFTER;
    }

    /** 在快捷栏里找装着指定流体的桶。 */
    private int findBucketSlot(Inventory inv, Item bucket) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(bucket)) return i;
        }
        return -1;
    }

    // 能当「水桶」用的桶：纯水桶优先，其次装着水生生物的桶
    // （MobBucketItem 继承 BucketItem 且未覆盖 emptyContents，放出来同样是一个水源，
    //  小动物随水落地，玩家自会照看；舀回时桶变回空桶，小动物留在原地）
    private static final Item[] WATER_LIKE_BUCKETS = {
        Items.WATER_BUCKET, Items.AXOLOTL_BUCKET, Items.TROPICAL_FISH_BUCKET,
        Items.COD_BUCKET, Items.SALMON_BUCKET, Items.PUFFERFISH_BUCKET, Items.TADPOLE_BUCKET};

    private int findWaterBucketSlot(Inventory inv) {
        for (Item bucket : WATER_LIKE_BUCKETS) {
            int slot = findBucketSlot(inv, bucket);
            if (slot >= 0) return slot;
        }
        return -1;
    }

    /** 解除接管；没在接管时是空操作。 */
    private void endTakeover(Minecraft mc, String reason) {
        if (!takeover) return;
        takeover = false;
        takeoverTicks = 0;
        if ("chat".equals(reason)) {
            mc.gui.getChat().addClientSystemMessage(Component.translatable("message.abcdwater.release"));
        }
        System.out.println("[ABCDwater] Takeover released: " + reason);
    }
}
