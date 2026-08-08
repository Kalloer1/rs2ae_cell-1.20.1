package com.ae2rsbridge.bridge;

import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fluids.FluidStack;

/**
 * AE2 的 {@link AEKey}（{@link AEItemKey}/{@link AEFluidKey}）与 Refined Storage 1.x 的
 * {@link ItemStack}/{@link FluidStack} 之间的转换工具类。
 * <p>
 * RS1 直接以原版 {@link ItemStack}/{@link FluidStack} 表示资源（与 RS2 的 ResourceKey/ItemResource 不同），
 * 因此这里产出的都是「模板栈」（数量 1），实际数量由调用方的 size 参数决定。
 */
public final class KeyConverter {

    private KeyConverter() {
    }

    // ===== 物品转换 =====

    /** 将 AE2 物品键转为 RS1 物品模板栈（数量 1）。 */
    public static ItemStack toRSItemStack(AEItemKey key) {
        return key == null ? ItemStack.EMPTY : key.toStack(1);
    }

    /** 将 RS1 物品栈转为 AE2 物品键。 */
    public static AEItemKey toAEItemKey(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return AEItemKey.of(stack);
    }

    // ===== 流体转换 =====

    /** 将 AE2 流体键转为 RS1 流体模板栈（数量 1）。 */
    public static FluidStack toRSFluidStack(AEFluidKey key) {
        return key == null ? FluidStack.EMPTY : key.toStack(1);
    }

    /** 将 RS1 流体栈转为 AE2 流体键。 */
    public static AEFluidKey toAEFluidKey(FluidStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return AEFluidKey.of(stack);
    }

    // ===== 类型判断 =====

    public static boolean isItem(AEKey key) {
        return key instanceof AEItemKey;
    }

    public static boolean isFluid(AEKey key) {
        return key instanceof AEFluidKey;
    }
}
