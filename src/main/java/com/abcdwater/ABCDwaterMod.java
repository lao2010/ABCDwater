package com.abcdwater;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

@Mod(ABCDwaterMod.MODID)
public class ABCDwaterMod {
    public static final String MODID = "abcdwater";

    public ABCDwaterMod() {
        System.out.println("[ABCDwater] Loaded!");
        NeoForge.EVENT_BUS.register(new WaterClutchHandler());
    }
}

/**
 * 接管移动用的输入替身（26.1.2 client.jar 反编译核实）。
 *
 * 原版链路：
 *   LocalPlayer.aiStep():  input.tick() 读键盘 → applyInput() 用 input.getMoveVector() / input.keyPresses.jump()
 *   LocalPlayer.tick():    把 input.keyPresses 原样发给服务器（ServerboundPlayerInputPacket）
 * ClientInput 是普通可继承类、LocalPlayer.input 是 public 字段，
 * 所以包一层：原键盘输入照常采样，接管期间把「本地物理用到的」和「发给服务器的」输入一起归零。
 */
class TakeoverInput extends ClientInput {
    private final ClientInput delegate;
    volatile boolean takeover;

    TakeoverInput(ClientInput delegate) {
        this.delegate = delegate;
    }

    @Override
    public void tick() {
        delegate.tick();
        keyPresses = delegate.keyPresses;
        moveVector = delegate.getMoveVector();
        if (takeover) {
            keyPresses = Input.EMPTY;
            moveVector = Vec2.ZERO;
        }
    }

    @Override
    public Vec2 getMoveVector() {
        return takeover ? Vec2.ZERO : super.getMoveVector();
    }

    @Override
    public boolean hasForwardImpulse() {
        return !takeover && super.hasForwardImpulse();
    }

    @Override
    public void makeJump() {
        if (!takeover) delegate.makeJump();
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

    // ====== 落地前接管移动 ======
    private static final int TAKEOVER_AT_TICKS = 4;      // 距落地 ≤ 4 tick 开始接管
    private static final int TAKEOVER_RELEASE_TICKS = 8; // 落点又变远（> 8 tick）就解除
    private static final int TAKEOVER_MAX_TICKS = 12;    // 兜底：最多接管 12 tick，防止锁死
    private static final String RELEASE_CHAT_TEXT = "---";
    private boolean takeover = false;
    private int takeoverTicks = 0;

    private boolean isWaterBlock(BlockState state) {
        var b = state.getBlock();
        return b == Blocks.WATER || b == Blocks.BUBBLE_COLUMN;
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

        // ========= 接管：安装输入替身 + 维护接管状态 =========
        // 原版在登录/重生时会给 player.input 重新赋一个新的 KeyboardInput，所以每 tick 核对一次
        TakeoverInput ti;
        if (p.input instanceof TakeoverInput t) {
            ti = t;
        } else {
            ti = new TakeoverInput(p.input);
            p.input = ti;
        }

        // 接管期间每 tick 检查解除条件：聊天栏「---」/ 已落地或入水 / 兜底超时
        if (takeover) {
            takeoverTicks++;
            if (releaseTextTyped(mc)) endTakeover(mc, ti, "chat");
            else if (p.onGround() || p.isInWater() || p.isInLava()) endTakeover(mc, ti, "land");
            else if (takeoverTicks > TAKEOVER_MAX_TICKS) endTakeover(mc, ti, "timeout");
        }
        ti.takeover = takeover;

        // ========= RECYCLE: 落地后收回水 =========
        // 舀水的真实路径（26.1.2 BucketItem 反编译）：空桶没有 useOn 重载，只走 use()，
        // 内部用「只命中水源」的视线射线（射程 = player.blockInteractionRange()，默认 4.5）。
        // 所以收水 = 把视线对准水方块中心再右击；并且要先补发一个位置+朝向包——
        // 服务器不采信右击包里的旋转，用的是上一次移动包的朝向，不同步的话客户端舀到、服务器舀不到。
        if (recycleTarget != null) {
            if (!isWaterBlock(level.getBlockState(recycleTarget))) {
                recycleTarget = null;
                recycleAttempts = 0;
            } else {
                boolean waiting = !p.onGround() && !p.isInWater();   // 还在空中/坠落：等落地，不烧次数
                double eyeDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(recycleTarget));
                if (waiting) {
                    // noop
                } else if (eyeDist > p.blockInteractionRange() + 1.5) {
                    // 人走远了：放下的水是水源不会自己消失，等玩家回来再收，也不烧次数
                } else {
                    Inventory inv = p.getInventory();
                    int bucketSlot = -1;
                    for (int i = 0; i < 9; i++) {
                        if (inv.getItem(i).is(Items.BUCKET)) {
                            bucketSlot = i;
                            break;
                        }
                    }
                    if (bucketSlot >= 0) {
                        int prev = inv.getSelectedSlot();
                        if (bucketSlot != prev) inv.setSelectedSlot(bucketSlot);
                        boolean ok = aimAndScoop(mc, p, recycleTarget);
                        if (bucketSlot != prev) inv.setSelectedSlot(prev);
                        if (ok) {
                            System.out.println("[ABCDwater] Water recycled! at=" + recycleTarget);
                            // 水没了 → 下一 tick isWaterBlock 为假，自动清空 target
                        } else if (++recycleAttempts > 40) {
                            System.out.println("[ABCDwater] Recycle gave up after " + recycleAttempts + " attempts");
                            recycleTarget = null;
                            recycleAttempts = 0;
                        }
                    }
                    // 没有空桶：不烧次数，等玩家腾出桶再收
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
        else if (level.dimension() == Level.NETHER) skip = "nether"; // 下界的水会蒸发
        else if (p.onClimbable()) skip = "climbing";             // 梯子/藤蔓上：不会摔，也不符合自由落体模型
        else if (p.hasEffect(MobEffects.SLOW_FALLING) || p.hasEffect(MobEffects.LEVITATION)) skip = "effect";
        if (skip != null) {
            endTakeover(mc, ti, skip);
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
            if (landing.safe()) endTakeover(mc, ti, "landing-now-safe");
            return;
        }

        // 只要按原版公式算出来会掉血（哪怕 1 点）就放水
        if (!willTakeFallDamage(p, landing.fallDist())) {
            endTakeover(mc, ti, "no-damage");
            return;
        }

        // 落点又变远 / 预测不到 → 解除接管
        if (takeover && (landing.ticks() > TAKEOVER_RELEASE_TICKS || landing.ticks() < 1)) {
            endTakeover(mc, ti, "landing-moved");
        }

        // Find water bucket
        Inventory inv = p.getInventory();
        int waterSlot = -1;
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.WATER_BUCKET)) {
                waterSlot = i;
                break;
            }
        }
        if (waterSlot < 0) {
            endTakeover(mc, ti, "no-bucket");
            return;
        }

        BlockPos belowFeet = landing.intercept();  // 拦截方块（放水目标）
        double accumFall = landing.fallDist();

        // — 落地前 4 tick：接管移动，让玩家的移动输入失效，保证预测的落点不变 —
        if (!takeover && landing.ticks() <= TAKEOVER_AT_TICKS) {
            takeover = true;
            takeoverTicks = 0;
            ti.takeover = true;
            BlockPos w = landing.waterPos();
            mc.gui.getChat().addClientSystemMessage(Component.translatable(
                "message.abcdwater.takeover", w.getX(), w.getY(), w.getZ(), landing.ticks()));
            System.out.println("[ABCDwater] Takeover ON: landing=" + w + " in " + landing.ticks() + " ticks");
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
        if (waterSlot != prevSlot) inv.setSelectedSlot(waterSlot);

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
        if (waterSlot != prevSlot) inv.setSelectedSlot(prevSlot);

        if (success) {
            // Water placed — remember where for recycling (1 block above ground)
            recycleTarget = landing.waterPos();
            recycleAttempts = 0;
            // 游戏内提示，跟随游戏语言（assets/abcdwater/lang/{en_us,zh_cn}.json）
            // 26.1 起 ChatComponent.addMessage 按来源拆分（javap 26.1.2 client.jar 核实）
            mc.gui.getChat().addClientSystemMessage(Component.translatable(
                "message.abcdwater.clutch", String.format("%.1f", accumFall)));
            System.out.println("[ABCDwater] CLUTCH! predicted fall="
                + String.format("%.2f", accumFall)
                + " waterAt=" + recycleTarget);
        } else {
            System.out.println("[ABCDwater] Clutch FAILED: " + result);
        }

        lastClutchTime = now;
    }

    /**
     * 把视线对准水方块中心后右击，让原版空桶的「只命中水源」射线去舀水。
     * 服务器端射线用的是上一次移动包的朝向（不采信右击包里的旋转），
     * 所以先补发一个 PosRot 包把强制后的朝向同步给服务器，客户端/服务器才会同时命中。
     */
    private boolean aimAndScoop(Minecraft mc, LocalPlayer p, BlockPos target) {
        Vec3 eye = p.getEyePosition();
        Vec3 aim = Vec3.atCenterOf(target);
        Vec3 d = aim.subtract(eye);
        double horiz = Math.sqrt(d.x * d.x + d.z * d.z);
        if (d.x * d.x + d.y * d.y + d.z * d.z < 1e-6) return false;

        float prevYRot = p.getYRot(), prevXRot = p.getXRot();
        float yaw = (float) (Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(d.y, horiz)));
        p.setYRot(yaw);
        p.setXRot(pitch);
        // 同步朝向给服务器（同 tick 内旧朝向的移动包已经发过了，这条补上新的）
        p.connection.send(new ServerboundMovePlayerPacket.PosRot(
            p.getX(), p.getY(), p.getZ(), yaw, pitch, p.onGround(), false));
        InteractionResult result = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
        p.setYRot(prevYRot);
        p.setXRot(prevXRot);
        return result.consumesAction();
    }

    /**
     * 按这个高度落地会不会摔伤。
     *
     * 原版公式（26.1.2 LivingEntity.calculateFallDamage 字节码核实）：
     *   伤害 = floor((fallDistance + 1e-6 − SAFE_FALL_DISTANCE) × 倍率 × FALL_DAMAGE_MULTIPLIER)
     * 默认 SAFE_FALL_DISTANCE = 3，且向下取整 —— 所以实际不足 4 格一滴血都不掉，
     * 3~4 格之间放水纯属浪费桶。这里不写死默认值，直接读玩家当前的两个属性
     * （数据包/模组/药水改了判定线也跟得上），再加 0.1 格余量覆盖模拟与浮点误差。
     * 倍率参数只由跳跃提升等降低伤害的效果传入（<1），忽略它只会更保守，不会漏放。
     */
    private boolean willTakeFallDamage(LocalPlayer p, double fallDist) {
        double power = fallDist + FALL_SAFETY_MARGIN + 1e-6
            - p.getAttributeValue(Attributes.SAFE_FALL_DISTANCE);
        double dmg = Math.floor(power * p.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER));
        return dmg > 0;
    }

    /** 解除接管；没在接管时是空操作。 */
    private void endTakeover(Minecraft mc, TakeoverInput ti, String reason) {
        if (!takeover) return;
        takeover = false;
        takeoverTicks = 0;
        ti.takeover = false;
        if ("chat".equals(reason)) {
            mc.gui.getChat().addClientSystemMessage(Component.translatable("message.abcdwater.release"));
        }
        System.out.println("[ABCDwater] Takeover released: " + reason);
    }
}
