package com.ae2rsbridge.cell;

import appeng.api.storage.cells.ICellHandler;
import appeng.api.storage.cells.ISaveProvider;
import appeng.api.storage.cells.StorageCell;
import com.ae2rsbridge.item.RSNetworkStorageCellItem;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 {@link RSNetworkStorageCellItem} 注册到 AE2 的存储单元体系，
 * 使 AE2 在 ME 驱动器中把它当作原生存储单元处理（单向桥接：仅 AE 网络访问 RS 网络）。
 */
public class RSNetworkCellHandler implements ICellHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(RSNetworkCellHandler.class);

    @Override
    public boolean isCell(ItemStack is) {
        return is != null && is.getItem() instanceof RSNetworkStorageCellItem;
    }

    @Override
    public StorageCell getCellInventory(ItemStack is, @Nullable ISaveProvider host) {
        // 未绑定的单元完全惰性：不注册为存储源，绝不干扰 AE 网络。
        // 注意：本方法在客户端渲染线程也会被高频调用（物品在手/GUI 渲染），故用 debug 避免刷屏。
        if (RSNetworkStorageCellItem.getBoundRsBlock(is) == null) {
            LOGGER.debug("[rs2ae_cell] getCellInventory: 单元未绑定，返回 null（不接入网格）");
            return null;
        }
        LOGGER.debug("[rs2ae_cell] getCellInventory: 已绑定单元，创建 RS 网络存储（host={}）",
                host != null ? host.getClass().getSimpleName() : "null");
        return new RSNetworkCellInventory(is, host);
    }

    // 过滤策略由物品自身携带（RSNetworkStorageCellItem.getFilter()），
    // RSNetworkCellInventory 构造时从中读取，无需此处额外处理。
}
