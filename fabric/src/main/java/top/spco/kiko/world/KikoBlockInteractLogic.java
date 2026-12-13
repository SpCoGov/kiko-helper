package top.spco.kiko.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 世界方块交互参数解析、牛耕式（Boustrophedon）三维区域展开、目标面碰撞点求解与快捷栏自动调配纯逻辑实现。
 */
public sealed class KikoBlockInteractLogic permits KikoBlockInteract.Logic {
    protected KikoBlockInteractLogic() {}

    /**
     * 解析并校验世界方块交互请求参数。
     */
    public static KikoBlockInteract.Spec parse(JsonObject args) {
        if (args == null) return KikoBlockInteract.Spec.fail("参数不能为空。");
        String dimension = KikoWorldJson.stringArg(args, "dimension", "");
        String targetMode = KikoWorldJson.stringArg(args, "target_mode", "");
        String faceRaw = KikoWorldJson.stringArg(args, "face", "");
        String handModeRaw = KikoWorldJson.stringArg(args, "hand_mode", "");
        String itemRaw = KikoWorldJson.stringArg(args, "item", "");
        String buttonRaw = KikoWorldJson.stringArg(args, "button", "");
        String pressModeRaw = KikoWorldJson.stringArg(args, "press_mode", "");
        String stopOnRaw = KikoWorldJson.stringArg(args, "stop_on", "");

        KikoBlockInteract.Button button = switch (buttonRaw) {
            case "left" -> KikoBlockInteract.Button.LEFT;
            case "right" -> KikoBlockInteract.Button.RIGHT;
            default -> null;
        };
        if (button == null) return KikoBlockInteract.Spec.fail("button 必须为 left 或 right。");

        KikoBlockInteract.PressMode pressMode = switch (pressModeRaw) {
            case "click" -> KikoBlockInteract.PressMode.CLICK;
            case "hold" -> KikoBlockInteract.PressMode.HOLD;
            default -> null;
        };
        if (pressMode == null) return KikoBlockInteract.Spec.fail("press_mode 必须为 click 或 hold。");

        KikoBlockInteract.StopOn stopOn = switch (stopOnRaw) {
            case "none" -> KikoBlockInteract.StopOn.NONE;
            case "state_change" -> KikoBlockInteract.StopOn.STATE_CHANGE;
            case "block_change" -> KikoBlockInteract.StopOn.BLOCK_CHANGE;
            default -> null;
        };
        if (stopOn == null) return KikoBlockInteract.Spec.fail("stop_on 必须为 none、state_change 或 block_change。");

        Direction explicitFace;
        if ("auto".equals(faceRaw)) {
            explicitFace = null;
        } else {
            explicitFace = switch (faceRaw) {
                case "up" -> Direction.UP;
                case "down" -> Direction.DOWN;
                case "north" -> Direction.NORTH;
                case "south" -> Direction.SOUTH;
                case "east" -> Direction.EAST;
                case "west" -> Direction.WEST;
                default -> null;
            };
            if (explicitFace == null) {
                return KikoBlockInteract.Spec.fail("face 必须为 auto、up、down、north、south、east 或 west。");
            }
        }

        KikoBlockInteract.HandMode handMode = switch (handModeRaw) {
            case "item" -> KikoBlockInteract.HandMode.ITEM;
            case "slot" -> KikoBlockInteract.HandMode.SLOT;
            default -> null;
        };
        if (handMode == null) return KikoBlockInteract.Spec.fail("hand_mode 必须为 item 或 slot。");

        Identifier itemId = null;
        int hotbarSlot = 0;
        if (handMode == KikoBlockInteract.HandMode.ITEM) {
            if (!itemRaw.isEmpty() && !"minecraft:air".equals(itemRaw) && !"air".equals(itemRaw)) {
                itemId = Identifier.tryParse(itemRaw);
                if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) {
                    return KikoBlockInteract.Spec.fail("未知物品 ID：" + itemRaw);
                }
            }
        } else {
            Integer slotVal = KikoWorldJson.intArg(args, "hotbar_slot");
            if (slotVal == null || slotVal < 0 || slotVal >= KikoBlockInteract.HOTBAR_SIZE) {
                return KikoBlockInteract.Spec.fail("hotbar_slot 必须在 0 到 8 之间。");
            }
            hotbarSlot = slotVal;
        }

        Integer clicksVal = KikoWorldJson.intArg(args, "clicks");
        Integer intervalVal = KikoWorldJson.intArg(args, "interval_ticks");
        Integer holdVal = KikoWorldJson.intArg(args, "hold_ticks");
        if (clicksVal == null || clicksVal < 0 || clicksVal > KikoBlockInteract.MAX_CLICKS) {
            return KikoBlockInteract.Spec.fail("clicks 必须在 0 到 " + KikoBlockInteract.MAX_CLICKS + " 之间。");
        }
        if (intervalVal == null || intervalVal < 0 || intervalVal > KikoBlockInteract.MAX_INTERVAL_TICKS) {
            return KikoBlockInteract.Spec.fail("interval_ticks 必须在 0 到 " + KikoBlockInteract.MAX_INTERVAL_TICKS + " 之间。");
        }
        if (holdVal == null || holdVal < 0 || holdVal > KikoBlockInteract.MAX_HOLD_TICKS) {
            return KikoBlockInteract.Spec.fail("hold_ticks 必须在 0 到 " + KikoBlockInteract.MAX_HOLD_TICKS + " 之间。");
        }

        if (pressMode == KikoBlockInteract.PressMode.CLICK && stopOn == KikoBlockInteract.StopOn.NONE && clicksVal < 1) {
            return KikoBlockInteract.Spec.fail("点按模式且 stop_on 为 none 时，clicks 必须至少为 1。");
        }
        if (pressMode == KikoBlockInteract.PressMode.HOLD && stopOn == KikoBlockInteract.StopOn.NONE && holdVal < 1) {
            return KikoBlockInteract.Spec.fail("长按模式且 stop_on 为 none 时，hold_ticks 必须至少为 1。");
        }

        List<BlockPos> targets;
        if ("list".equals(targetMode)) {
            if (!args.has("positions") || !args.get("positions").isJsonArray()) {
                return KikoBlockInteract.Spec.fail("target_mode 为 list 时必须提供 positions 坐标列表。");
            }
            JsonArray arr = args.getAsJsonArray("positions");
            if (arr.isEmpty()) return KikoBlockInteract.Spec.fail("positions 列表不能为空。");
            if (arr.size() > KikoBlockInteract.MAX_TARGETS) {
                return KikoBlockInteract.Spec.fail("单次最多交互 " + KikoBlockInteract.MAX_TARGETS + " 个方块，当前提供了 " + arr.size() + " 个。");
            }
            targets = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                JsonElement elem = arr.get(i);
                if (!(elem instanceof JsonObject obj)) {
                    return KikoBlockInteract.Spec.fail("positions 第 " + (i + 1) + " 项必须为包含 x、y、z 的对象。");
                }
                Integer x = KikoWorldJson.intArg(obj, "x");
                Integer y = KikoWorldJson.intArg(obj, "y");
                Integer z = KikoWorldJson.intArg(obj, "z");
                if (x == null || y == null || z == null) {
                    return KikoBlockInteract.Spec.fail("positions 第 " + (i + 1) + " 项坐标必须为整数。");
                }
                targets.add(new BlockPos(x, y, z));
            }
        } else if ("box".equals(targetMode)) {
            Integer x1 = KikoWorldJson.intArg(args, "x1"), y1 = KikoWorldJson.intArg(args, "y1"), z1 = KikoWorldJson.intArg(args, "z1");
            Integer x2 = KikoWorldJson.intArg(args, "x2"), y2 = KikoWorldJson.intArg(args, "y2"), z2 = KikoWorldJson.intArg(args, "z2");
            if (x1 == null || y1 == null || z1 == null || x2 == null || y2 == null || z2 == null) {
                return KikoBlockInteract.Spec.fail("target_mode 为 box 时必须提供整数坐标 x1、y1、z1、x2、y2、z2。");
            }
            int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
            int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
            int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
            long dx = (long) maxX - minX + 1L;
            long dy = (long) maxY - minY + 1L;
            long dz = (long) maxZ - minZ + 1L;
            if (dx > KikoBlockInteract.MAX_TARGETS || dy > KikoBlockInteract.MAX_TARGETS
                || dz > KikoBlockInteract.MAX_TARGETS || dx * dy * dz > KikoBlockInteract.MAX_TARGETS) {
                return KikoBlockInteract.Spec.fail("矩形范围体积超过单次上限 " + KikoBlockInteract.MAX_TARGETS + " 格，请缩小范围或分批操作。");
            }
            targets = expandBox(minX, minY, minZ, maxX, maxY, maxZ, button == KikoBlockInteract.Button.LEFT);
        } else {
            return KikoBlockInteract.Spec.fail("target_mode 必须为 list 或 box。");
        }

        boolean sneak = KikoWorldJson.boolArg(args, "sneak", false);
        int effectiveInterval = Math.max(1, intervalVal);
        return new KikoBlockInteract.Spec(dimension, List.copyOf(targets), explicitFace, handMode, itemId, hotbarSlot,
            button, pressMode, clicksVal, effectiveInterval, holdVal, stopOn, sneak, null);
    }

    /**
     * 按蛇形往返（Boustrophedon）顺序展开包含边界的三维盒以减少来回走动：
     * 左键挖掘从上往下逐层清理，右键放置/含水/耕地从下往上逐层推进。
     */
    public static List<BlockPos> expandBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, boolean topDown) {
        int count = (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
        var list = new ArrayList<BlockPos>(count);
        int yStart = topDown ? maxY : minY;
        int yStep = topDown ? -1 : 1;
        int yLayers = maxY - minY + 1;
        for (int ly = 0; ly < yLayers; ly++) {
            int y = yStart + ly * yStep;
            boolean reverseZ = (ly & 1) == 1;
            int zCount = maxZ - minZ + 1;
            for (int lz = 0; lz < zCount; lz++) {
                int z = reverseZ ? (maxZ - lz) : (minZ + lz);
                boolean reverseX = ((ly + lz) & 1) == 1;
                int xCount = maxX - minX + 1;
                for (int lx = 0; lx < xCount; lx++) {
                    int x = reverseX ? (maxX - lx) : (minX + lx);
                    list.add(new BlockPos(x, y, z));
                }
            }
        }
        return list;
    }

    /**
     * 解析实际点击面：当 {@code explicitFace} 为 {@code null}（{@code auto}）时自动选取朝向眼部坐标的方块面。
     */
    public static Direction resolveFace(Direction explicitFace, Vec3 eyePos, BlockPos blockPos) {
        if (explicitFace != null) return explicitFace;
        double dx = eyePos.x - (blockPos.getX() + 0.5);
        double dy = eyePos.y - (blockPos.getY() + 0.5);
        double dz = eyePos.z - (blockPos.getZ() + 0.5);
        double ax = Math.abs(dx);
        double ay = Math.abs(dy);
        double az = Math.abs(dz);
        if (ax >= ay && ax >= az) return dx >= 0.0 ? Direction.EAST : Direction.WEST;
        if (az >= ay) return dz >= 0.0 ? Direction.SOUTH : Direction.NORTH;
        return dy >= 0.0 ? Direction.UP : Direction.DOWN;
    }

    /**
     * 根据方块局部外形包围盒计算目标面的中心点击坐标。
     */
    public static Vec3 faceHitPoint(BlockPos pos, Direction face, AABB localBounds) {
        AABB b = localBounds != null ? localBounds : new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);
        double cx = (b.minX + b.maxX) * 0.5;
        double cy = (b.minY + b.maxY) * 0.5;
        double cz = (b.minZ + b.maxZ) * 0.5;
        double x = switch (face) {
            case WEST -> b.minX;
            case EAST -> b.maxX;
            default -> cx;
        };
        double y = switch (face) {
            case DOWN -> b.minY;
            case UP -> b.maxY;
            default -> cy;
        };
        double z = switch (face) {
            case NORTH -> b.minZ;
            case SOUTH -> b.maxZ;
            default -> cz;
        };
        return new Vec3(pos.getX() + x, pos.getY() + y, pos.getZ() + z);
    }

    public static Vec3 faceHitPoint(BlockPos pos, Direction face) {
        return faceHitPoint(pos, face, null);
    }

    public static boolean isWithinReach(Vec3 eyePos, Vec3 hitPoint) {
        return eyePos != null && hitPoint != null
            && eyePos.distanceToSqr(hitPoint) <= KikoBlockInteract.INTERACT_RADIUS * KikoBlockInteract.INTERACT_RADIUS;
    }

    /**
     * 确保快捷栏持有并选中请求的物品、空手或固定槽位（必要时从主背包 {@code 9..storageSlots-1} 调入，绝不改动护甲或副手）。
     */
    public static KikoBlockInteract.HandResult ensureHeldItem(Container inv, int storageSlots, int currentSelected,
                                                              KikoBlockInteract.HandMode handMode,
                                                              Identifier itemId, int fixedHotbarSlot) {
        int limit = Math.min(Math.max(0, storageSlots), inv.getContainerSize());
        int hotbarLimit = Math.min(KikoBlockInteract.HOTBAR_SIZE, limit);
        int cur = Math.clamp(currentSelected, 0, Math.max(0, hotbarLimit - 1));

        if (handMode == KikoBlockInteract.HandMode.SLOT) {
            if (fixedHotbarSlot < 0 || fixedHotbarSlot >= hotbarLimit) {
                return KikoBlockInteract.HandResult.fail("快捷栏槽位越界：" + fixedHotbarSlot);
            }
            return KikoBlockInteract.HandResult.ok(fixedHotbarSlot, fixedHotbarSlot != cur, false);
        }

        // 空手模式
        if (itemId == null) {
            if (inv.getItem(cur).isEmpty()) {
                return KikoBlockInteract.HandResult.ok(cur, false, false);
            }
            for (int s = 0; s < hotbarLimit; s++) {
                if (inv.getItem(s).isEmpty()) {
                    return KikoBlockInteract.HandResult.ok(s, s != cur, false);
                }
            }
            for (int m = hotbarLimit; m < limit; m++) {
                if (inv.getItem(m).isEmpty()) {
                    ItemStack moved = inv.getItem(cur).copy();
                    inv.setItem(m, moved);
                    inv.setItem(cur, ItemStack.EMPTY);
                    inv.setChanged();
                    return KikoBlockInteract.HandResult.ok(cur, false, true);
                }
            }
            return KikoBlockInteract.HandResult.fail("背包与快捷栏均已满，无法腾出空手槽位。");
        }

        // 指定物品模式
        if (matchesItem(inv.getItem(cur), itemId)) {
            return KikoBlockInteract.HandResult.ok(cur, false, false);
        }
        for (int s = 0; s < hotbarLimit; s++) {
            if (matchesItem(inv.getItem(s), itemId)) {
                return KikoBlockInteract.HandResult.ok(s, s != cur, false);
            }
        }
        for (int m = hotbarLimit; m < limit; m++) {
            if (matchesItem(inv.getItem(m), itemId)) {
                int dst = cur;
                for (int s = 0; s < hotbarLimit; s++) {
                    if (inv.getItem(s).isEmpty()) {
                        dst = s;
                        break;
                    }
                }
                ItemStack fromBag = inv.getItem(m).copy();
                ItemStack displaced = inv.getItem(dst).copy();
                inv.setItem(dst, fromBag);
                inv.setItem(m, displaced);
                inv.setChanged();
                return KikoBlockInteract.HandResult.ok(dst, dst != cur, true);
            }
        }
        return KikoBlockInteract.HandResult.fail("背包和快捷栏中已没有物品：" + itemId);
    }

    private static boolean matchesItem(ItemStack stack, Identifier itemId) {
        return stack != null && !stack.isEmpty()
            && BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(itemId);
    }
}
