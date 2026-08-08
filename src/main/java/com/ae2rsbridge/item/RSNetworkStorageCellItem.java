package com.ae2rsbridge.item;

import com.ae2rsbridge.cell.CellFilter;
import com.refinedmods.refinedstorage.api.network.node.INetworkNode;
import com.refinedmods.refinedstorage.apiimpl.API;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * RS 网络存储单元物品（<b>单一磁盘</b>，可切换存入模式）。
 * <p>
 * 交互：
 * <ul>
 *   <li><b>潜行 + 右键</b>任意 RS 网络方块（控制器 / 线缆等）→ 绑定到该 RS 网络。</li>
 *   <li><b>对空气右键</b>（不潜行）→ 切换存入模式：全部物品 ↔ 仅不可堆叠物品。</li>
 * </ul>
 * 之后把单元放进 ME 驱动器，AE2 即以原生存储单元形式<b>读取并写入</b>该 RS 网络内容。
 * <p>
 * <b>模式（存入限制，读取永远全部）</b>：
 * <ul>
 *   <li>默认「全部」模式：读取并写入 RS 中的一切物品/流体。</li>
 *   <li>「仅不可堆叠」模式：<b>照样能读取 RS 里的全部物品</b>，但<b>存入</b>时只接受不可堆叠物品
 *       （工具 / 盔甲 / 附魔书等 {@code maxStackSize<=1}）。</li>
 * </ul>
 * 模式与绑定信息存于物品 NBT，随物品栈持久化。
 * <p>
 * <b>单向桥接</b>：仅 AE 网络能访问 RS 网络（读 / 写）。RS 网络无法反向访问 AE 网络。
 * 绑定时会同时记录 RS 方块所在的<b>维度</b>，以便单元在驱动器挂载时正确定位 RS 网络。
 */
public class RSNetworkStorageCellItem extends Item {

    private static final Logger LOGGER = LoggerFactory.getLogger(RSNetworkStorageCellItem.class);
    private static final String BOUND_KEY = "boundRsBlock";
    private static final String BOUND_DIM_KEY = "boundRsDim";
    /** 存入模式标记：true = 仅不可堆叠物品可存入；false / 缺省 = 全部物品可存入。读取永远不受此影响。 */
    private static final String MODE_KEY = "nonStackableMode";
    /** 原版模型 override 谓词 {@code custom_model_data} 读取的 NBT 键。 */
    private static final String CUSTOM_MODEL_DATA_KEY = "CustomModelData";

    public RSNetworkStorageCellItem(Properties properties) {
        super(properties);
    }

    // ---------------------------------------------------------------------
    // 绑定数据（RS 方块坐标 + 维度）
    // ---------------------------------------------------------------------

    @Nullable
    public static BlockPos getBoundRsBlock(@Nullable ItemStack stack) {
        if (stack == null) {
            return null;
        }
        CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains(BOUND_KEY)) {
            return null;
        }
        return BlockPos.of(tag.getLong(BOUND_KEY));
    }

    /** 绑定 RS 方块所在的维度（以 ResourceLocation 字符串形式存储，解析时还原）。 */
    @Nullable
    public static ResourceLocation getBoundDimension(@Nullable ItemStack stack) {
        if (stack == null) {
            return null;
        }
        CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains(BOUND_DIM_KEY)) {
            return null;
        }
        return ResourceLocation.tryParse(tag.getString(BOUND_DIM_KEY));
    }

    public static void setBoundRsBlock(ItemStack stack, BlockPos pos, ResourceLocation dim) {
        CompoundTag tag = stack.getOrCreateTag();
        tag.putLong(BOUND_KEY, pos.asLong());
        tag.putString(BOUND_DIM_KEY, dim.toString());
    }

    public static boolean hasBinding(ItemStack stack) {
        return getBoundRsBlock(stack) != null;
    }

    // ---------------------------------------------------------------------
    // 存入模式（全部 / 仅不可堆叠）—— 读取永远全部
    // ---------------------------------------------------------------------

    /** 当前是否为「仅不可堆叠可存入」模式。false / 缺省 = 全部物品可存入。 */
    public static boolean isNonStackableMode(@Nullable ItemStack stack) {
        if (stack == null) {
            return false;
        }
        CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean(MODE_KEY);
    }

    public static void setNonStackableMode(ItemStack stack, boolean value) {
        CompoundTag tag = stack.getOrCreateTag();
        tag.putBoolean(MODE_KEY, value);
        // 两种模式各用一张贴图，通过原版 custom_model_data override 切换。
        if (value) {
            tag.putInt(CUSTOM_MODEL_DATA_KEY, 1);
        } else {
            tag.remove(CUSTOM_MODEL_DATA_KEY);
        }
    }

    /**
     * 该物品栈当前的读写过滤策略：
     * 「仅不可堆叠」模式 → {@link CellFilter#NON_STACKABLE}（读全部、仅不可堆叠可写）；
     * 否则 → {@link CellFilter#ALL}（读写全部）。
     */
    public static CellFilter getFilter(ItemStack stack) {
        return isNonStackableMode(stack) ? CellFilter.NON_STACKABLE : CellFilter.ALL;
    }

    // ---------------------------------------------------------------------
    // 交互
    // ---------------------------------------------------------------------

    @Override
    public InteractionResult useOn(UseOnContext context) {
        Level level = context.getLevel();
        if (level.isClientSide() || !(level instanceof ServerLevel)) {
            return InteractionResult.PASS;
        }
        Player player = context.getPlayer();
        if (player == null || !player.isShiftKeyDown()) {
            return InteractionResult.PASS;
        }
        BlockPos clicked = context.getClickedPos();
        // RS1 中「是不是 RS 网络方块」= 该坐标在网络节点注册表里存在节点。
        INetworkNode node;
        try {
            node = API.instance().getNetworkNodeManager((ServerLevel) level).getNode(clicked);
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] 查询 RS 网络节点失败", t);
            return InteractionResult.PASS;
        }
        if (node == null) {
            return InteractionResult.PASS;
        }
        ItemStack held = context.getItemInHand();
        // 记录方块坐标 + 所在维度，供单元在驱动器挂载时（跨维度）正确定位 RS 网络。
        setBoundRsBlock(held, clicked, level.dimension().location());
        player.sendSystemMessage(Component.literal(
                "[RS Network Cell] 已绑定到 RS 网络方块 " + clicked.toShortString()
                        + " @ " + level.dimension().location()));
        LOGGER.info("[rs2ae_cell] cell bound to RS network block at {} (dim={})",
                clicked, level.dimension().location());
        return InteractionResult.SUCCESS;
    }

    /** 对空气右键（不潜行）切换存入模式：全部物品 ↔ 仅不可堆叠物品。 */
    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        // 潜行留给绑定 RS 方块（useOn），此处只处理非潜行右键切换模式。
        if (player.isShiftKeyDown()) {
            return InteractionResultHolder.pass(stack);
        }
        if (!level.isClientSide()) {
            boolean now = !isNonStackableMode(stack);
            setNonStackableMode(stack, now);
            player.sendSystemMessage(Component.literal(
                            "[RS Network Cell] 存入模式已切换为："
                                    + (now ? "仅不可堆叠物品（读取仍为全部）" : "全部物品"))
                    .withStyle(now ? ChatFormatting.GOLD : ChatFormatting.GREEN));
            LOGGER.info("[rs2ae_cell] 存入模式切换：nonStackableMode={}", now);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    @Override
    public void appendHoverText(ItemStack stack, @Nullable Level level, List<Component> tooltip,
            TooltipFlag flag) {
        BlockPos bound = getBoundRsBlock(stack);
        boolean nonStackable = isNonStackableMode(stack);
        if (nonStackable) {
            tooltip.add(Component.literal("存入模式：仅不可堆叠物品（读取仍为 RS 全部物品）")
                    .withStyle(ChatFormatting.GOLD));
        } else {
            tooltip.add(Component.literal("存入模式：全部物品（读写 RS 全部内容）")
                    .withStyle(ChatFormatting.GREEN));
        }
        tooltip.add(Component.literal("右键(不潜行)切换存入模式")
                .withStyle(ChatFormatting.DARK_GRAY));
        if (bound == null) {
            tooltip.add(Component.literal("未绑定 RS 网络 — 潜行右键 RS 线缆/控制器进行绑定")
                    .withStyle(ChatFormatting.GRAY));
        } else {
            tooltip.add(Component.literal("已绑定 RS 网络方块: " + bound.toShortString())
                    .withStyle(ChatFormatting.AQUA));
            tooltip.add(Component.literal("放入 ME 驱动器即可让 AE2 读取并写入 RS（单向桥接：仅 AE 访问 RS）")
                    .withStyle(ChatFormatting.DARK_GRAY));
        }
        tooltip.add(Component.literal("提示：同一 RS 网络只需放入一个单元；若多个绑同一网络，仅第一个生效")
                .withStyle(ChatFormatting.GRAY));
    }
}
