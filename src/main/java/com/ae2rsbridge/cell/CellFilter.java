package com.ae2rsbridge.cell;

import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import net.minecraft.world.item.Item;

/**
 * 单元读写过滤策略。
 * <ul>
 *   <li>{@link #ALL}：读取 RS 全部内容，写入也接受全部物品。</li>
 *   <li>{@link #NON_STACKABLE}：读取仍为 RS 全部内容（不可堆叠磁盘照样能浏览 RS 一切物品），
 *       但<b>写入</b>只接受不可堆叠物品（工具 / 盔甲 / 附魔书等 {@code maxStackSize<=1}）。</li>
 * </ul>
 * 读取永远不受写入限制影响。
 */
public enum CellFilter {
    ALL {
        @Override
        public boolean allowsRead(AEKey key) {
            return true;
        }

        @Override
        public boolean allowsInsert(AEKey key) {
            return true;
        }
    },
    NON_STACKABLE {
        @Override
        public boolean allowsRead(AEKey key) {
            return true;
        }

        @Override
        public boolean allowsInsert(AEKey key) {
            if (key instanceof AEItemKey ik) {
                return ik.getItem().getMaxStackSize() <= 1;
            }
            return false;
        }
    };

    public abstract boolean allowsRead(AEKey key);

    public abstract boolean allowsInsert(AEKey key);
}
