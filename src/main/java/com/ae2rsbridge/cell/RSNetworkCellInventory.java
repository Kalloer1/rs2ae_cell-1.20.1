package com.ae2rsbridge.cell;

import appeng.api.config.Actionable;
import appeng.api.networking.IManagedGridNode;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.IStorageProvider;
import appeng.api.storage.cells.CellState;
import appeng.api.storage.cells.ISaveProvider;
import appeng.api.storage.cells.StorageCell;
import appeng.me.helpers.IGridConnectedBlockEntity;
import com.ae2rsbridge.bridge.KeyConverter;
import com.ae2rsbridge.item.RSNetworkStorageCellItem;
import com.refinedmods.refinedstorage.api.network.INetwork;
import com.refinedmods.refinedstorage.api.network.node.INetworkNode;
import com.refinedmods.refinedstorage.api.network.node.INetworkNodeManager;
import com.refinedmods.refinedstorage.api.storage.cache.IStorageCache;
import com.refinedmods.refinedstorage.api.storage.cache.IStorageCacheListener;
import com.refinedmods.refinedstorage.api.util.Action;
import com.refinedmods.refinedstorage.api.util.IComparer;
import com.refinedmods.refinedstorage.api.util.StackListEntry;
import com.refinedmods.refinedstorage.api.util.StackListResult;
import com.refinedmods.refinedstorage.apiimpl.API;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把 RS1（Refined Storage 1.12.x）网络以 AE2 原生存储单元（{@link StorageCell}）形式暴露给 AE2 网格
 * —— <b>单向桥接</b>。
 * <p>
 * <b>方向</b>：只有 <b>AE 网络</b>能访问 RS 网络（读取其物品 / 流体，并向其中存入）。RS 网络<b>无法</b>反向访问 AE。
 * <p>
 * <b>实时刷新</b>：注册 RS1 的 {@link IStorageCacheListener}，RS 内容变动即标脏，由服务端 tick 统一调用
 * {@link IStorageProvider#requestUpdate(IManagedGridNode)} 让 AE2 重新扫描本单元（<b>绝不可</b>在
 * insert/extract/构造中同步调用，否则触发 AE2 重入递归 StackOverflow）。
 * <p>
 * <b>维度无关</b>：AE2 把驱动器包成 {@code ISaveProvider} lambda 传进来，它<b>不含</b>可用的 Level，
 * 因此本类通过绑定坐标 + 维度，在解析时用 {@code MinecraftServer.getLevel(dim)} 取得 Level，
 * 再经 {@code API.instance().getNetworkNodeManager(level).getNode(pos)} 取得 RS 网络节点。
 * <p>
 * <b>健壮性（关键）</b>：任何 RS 侧异常都必须被吞掉并降级为空，<b>绝不能向上抛给 AE2</b>——
 * 否则会让整个网格的 StorageService 崩溃。所有 RS 交互都包在 try/catch 中。
 */
public class RSNetworkCellInventory implements StorageCell {

    private static final Logger LOGGER = LoggerFactory.getLogger(RSNetworkCellInventory.class);

    /**
     * 待解析队列：当 RS 网络暂时不可达（区块未加载 / 控制器未连网 / 维度未加载 / 世界加载时
     * RS 图尚未重建）时，单元放入此队列，由 {@link #tickPending(MinecraftServer)} 在服务端每约 1 秒尝试
     * 重新解析一次。一旦 RS 可达即自动接入并移出队列，玩家无需重新插拔单元。
     */
    private static final Map<RSNetworkCellInventory, Boolean> PENDING = new WeakHashMap<>();
    /**
     * 需要向 AE2 重新推送刷新的单元（RS 变动 / AE2 操作后）。服务端每约 1 秒对其中仍为脏的单元
     * 调用 {@code requestUpdate}，确保终端实时更新。弱引用，单元卸载后自动清理。
     */
    private static final Map<RSNetworkCellInventory, Boolean> NEEDS_NOTIFY = new WeakHashMap<>();
    private static final int RETRY_INTERVAL_TICKS = 20; // ~1s @ 20TPS
    private static int tickCounter = 0;

    /**
     * 同网络单主单元表：避免<b>两个单元绑定同一个 RS 网络</b>时被 AE2 当成两个独立存储源，
     * 从而把同一份 RS 内容重复计入。以 (维度 + 方块坐标) 为键，记录当前<b>唯一生效</b>的主单元（primary）。
     */
    private static final Map<NetworkKey, WeakReference<RSNetworkCellInventory>> PRIMARY =
            new ConcurrentHashMap<>();

    /** 同网络单主表的键：(维度, 方块坐标)。 */
    private static final class NetworkKey {
        final ResourceLocation dim;
        final long pos;

        NetworkKey(ResourceLocation dim, long pos) {
            this.dim = dim;
            this.pos = pos;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof NetworkKey)) {
                return false;
            }
            NetworkKey other = (NetworkKey) o;
            return pos == other.pos && dim.equals(other.dim);
        }

        @Override
        public int hashCode() {
            return 31 * dim.hashCode() + Long.hashCode(pos);
        }

        @Override
        public String toString() {
            return dim + "@" + pos;
        }
    }

    /** 由 {@link com.ae2rsbridge.AE2RSBridge} 在服务端刻事件（{@code ServerTickEvent}）中调用。 */
    public static void tickPending(MinecraftServer server) {
        if (++tickCounter % RETRY_INTERVAL_TICKS != 0) {
            return;
        }
        synchronized (PRIMARY) {
            PRIMARY.entrySet().removeIf(e -> e.getValue().get() == null);
        }
        if (!PENDING.isEmpty()) {
            for (RSNetworkCellInventory cell : new ArrayList<>(PENDING.keySet())) {
                try {
                    cell.resolveNetwork(server);
                } catch (Throwable t) {
                    LOGGER.warn("[rs2ae_cell] tickPending 中 resolveNetwork 异常（已忽略）", t);
                }
            }
        }
        if (!NEEDS_NOTIFY.isEmpty()) {
            for (RSNetworkCellInventory cell : new ArrayList<>(NEEDS_NOTIFY.keySet())) {
                try {
                    if (cell.dirty && cell.gridNode != null) {
                        IStorageProvider.requestUpdate(cell.gridNode);
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[rs2ae_cell] tickPending 中 requestUpdate 异常（已忽略）", t);
                }
                if (!cell.dirty) {
                    NEEDS_NOTIFY.remove(cell);
                }
            }
        }
    }

    private void registerPending() {
        if (!PENDING.containsKey(this)) {
            PENDING.put(this, Boolean.TRUE);
            LOGGER.info("[rs2ae_cell] 单元已加入待解析队列（RS 未就绪 / 待抢占同网络主单元），服务端将每秒重试");
        }
    }

    private void tryClaim() {
        if (bound == null || dimLoc == null) {
            return;
        }
        NetworkKey key = new NetworkKey(dimLoc, bound.asLong());
        synchronized (PRIMARY) {
            WeakReference<RSNetworkCellInventory> ref = PRIMARY.get(key);
            RSNetworkCellInventory prim = (ref == null) ? null : ref.get();
            if (prim == null) {
                PRIMARY.put(key, new WeakReference<>(this));
                this.isPrimary = true;
                this.isInert = false;
            } else if (prim == this) {
                this.isPrimary = true;
                this.isInert = false;
            } else {
                this.isPrimary = false;
                this.isInert = true;
                LOGGER.warn("[rs2ae_cell] 单元绑定的 RS 网络 {} 已被另一个单元占用"
                        + "（同一 RS 网络只能有一个单元生效，防重复计入）；本单元进入闲置状态", key);
            }
        }
    }

    private void releaseClaim() {
        if (bound == null || dimLoc == null) {
            return;
        }
        NetworkKey key = new NetworkKey(dimLoc, bound.asLong());
        synchronized (PRIMARY) {
            WeakReference<RSNetworkCellInventory> ref = PRIMARY.get(key);
            if (ref != null && ref.get() == this) {
                PRIMARY.remove(key);
            }
        }
    }

    @Nullable private final ISaveProvider host;
    @Nullable private final ResourceLocation dimLoc;
    @Nullable private final BlockPos bound;
    @Nullable private ServerLevel level;
    @Nullable private INetworkNode node;
    @Nullable private INetwork network;
    @Nullable private IStorageCache<ItemStack> itemCache;
    @Nullable private IStorageCache<FluidStack> fluidCache;
    @Nullable private IStorageCacheListener<ItemStack> itemListener;
    @Nullable private IStorageCacheListener<FluidStack> fluidListener;
    @Nullable private IManagedGridNode gridNode;
    @Nullable private KeyCounter cache;
    private final CellFilter filter;
    private boolean dirty = true;

    /** host==null：手持预览 / ME IO 端口等场景，不参与同网络主单元抢占。 */
    private final boolean isPreview;
    private boolean isPrimary = false;
    private boolean isInert = false;

    public RSNetworkCellInventory(ItemStack is, @Nullable ISaveProvider host) {
        this.host = host;
        this.bound = RSNetworkStorageCellItem.getBoundRsBlock(is);
        this.dimLoc = RSNetworkStorageCellItem.getBoundDimension(is);
        this.filter = (is.getItem() instanceof RSNetworkStorageCellItem)
                ? RSNetworkStorageCellItem.getFilter(is) : CellFilter.ALL;
        this.gridNode = extractGridNode(host);
        this.isPreview = (host == null);
        if (!isPreview) {
            tryClaim();
        }
        LOGGER.debug("[rs2ae_cell] cell constructed; bound={}, dim={}, host={}, gridNode={}, primary={}, inert={}, preview={}",
                bound, dimLoc, host != null ? host.getClass().getSimpleName() : "null",
                gridNode != null ? "ok" : "null", isPrimary, isInert, isPreview);
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            resolveNetwork(server);
        }
        if (isInert || network == null) {
            registerPending();
        }
    }

    @Nullable
    private static IManagedGridNode extractGridNode(@Nullable ISaveProvider host) {
        if (host == null) {
            return null;
        }
        try {
            for (Field f : host.getClass().getDeclaredFields()) {
                if (IGridConnectedBlockEntity.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object captured = f.get(host);
                    if (captured instanceof IGridConnectedBlockEntity) {
                        return ((IGridConnectedBlockEntity) captured).getMainNode();
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] 无法从 host 反射出驱动器网格节点（推刷新将降级为挂载/操作时触发）", t);
        }
        return null;
    }

    private void resolveNetwork(@Nullable MinecraftServer server) {
        try {
            if (!isPreview) {
                tryClaim();
            }
            if (isInert) {
                registerPending();
                return;
            }
            if (bound == null) {
                LOGGER.warn("[rs2ae_cell] resolveNetwork: 未绑定 RS 网络方块，无法解析");
                return;
            }
            if (dimLoc == null) {
                LOGGER.warn("[rs2ae_cell] resolveNetwork: 绑定数据缺少维度（旧版单元？请重新潜行右键 RS 方块绑定）");
                return;
            }
            if (server == null) {
                server = ServerLifecycleHooks.getCurrentServer();
            }
            if (server == null) {
                LOGGER.warn("[rs2ae_cell] resolveNetwork: 取不到 MinecraftServer（未在服务端线程？）");
                return;
            }
            ServerLevel lvl = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimLoc));
            if (lvl == null) {
                LOGGER.warn("[rs2ae_cell] resolveNetwork: 找不到维度 {} 的 ServerLevel（维度尚未加载？）", dimLoc);
                registerPending();
                return;
            }
            this.level = lvl;
            INetworkNodeManager mgr = API.instance().getNetworkNodeManager(lvl);
            INetworkNode nnode = mgr.getNode(bound);
            if (nnode == null) {
                LOGGER.warn("[rs2ae_cell] resolveNetwork: 坐标 {} 处不是 RS 网络节点（请绑定 RS 线缆/控制器）", bound);
                registerPending();
                return;
            }
            INetwork net = nnode.getNetwork();
            if (net == null) {
                if (this.network != null) {
                    detach();
                    NEEDS_NOTIFY.put(this, Boolean.TRUE);
                }
                registerPending();
                LOGGER.warn("[rs2ae_cell] resolveNetwork: RS 节点 {} 尚未连入网络（控制器未连接？），将定时重试", bound);
                return;
            }
            if (net == this.network) {
                return;
            }
            if (this.network != null) {
                detach();
            }
            this.node = nnode;
            this.network = net;
            this.itemCache = net.getItemStorageCache();
            this.fluidCache = net.getFluidStorageCache();
            PENDING.remove(this);
            int size = (this.itemCache != null ? this.itemCache.getList().size() : 0)
                    + (this.fluidCache != null ? this.fluidCache.getList().size() : 0);
            LOGGER.info("[rs2ae_cell] resolveNetwork: 成功解析 RS 网络 @{} (itemCache={}, fluidCache={}, 资源种类数={})",
                    bound, itemCache != null, fluidCache != null, size);
            registerListener();
            markDirtyAndNotify();
        } catch (Throwable t) {
            LOGGER.error("[rs2ae_cell] resolveNetwork 失败；单元暂时不生效", t);
            this.network = null;
            this.itemCache = null;
            this.fluidCache = null;
        }
    }

    private void registerListener() {
        final IStorageCache<ItemStack> ic = this.itemCache;
        final IStorageCache<FluidStack> fc = this.fluidCache;
        if (ic == null && fc == null) {
            return;
        }
        final WeakReference<RSNetworkCellInventory> selfRef = new WeakReference<>(this);
        IStorageCacheListener<ItemStack> il = new IStorageCacheListener<ItemStack>() {
            @Override public void onAttached() { }
            @Override public void onInvalidated() { notifySelf(selfRef); }
            @Override public void onChanged(StackListResult<ItemStack> delta) { notifySelf(selfRef); }
            @Override public void onChangedBulk(List<StackListResult<ItemStack>> deltas) { notifySelf(selfRef); }
        };
        IStorageCacheListener<FluidStack> fl = new IStorageCacheListener<FluidStack>() {
            @Override public void onAttached() { }
            @Override public void onInvalidated() { notifySelf(selfRef); }
            @Override public void onChanged(StackListResult<FluidStack> delta) { notifySelf(selfRef); }
            @Override public void onChangedBulk(List<StackListResult<FluidStack>> deltas) { notifySelf(selfRef); }
        };
        this.itemListener = il;
        this.fluidListener = fl;
        try {
            if (ic != null) {
                ic.addListener(il);
            }
            if (fc != null) {
                fc.addListener(fl);
            }
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] 注册 RS 缓存监听失败（刷新降级为定时轮询）", t);
        }
    }

    private static void notifySelf(WeakReference<RSNetworkCellInventory> ref) {
        RSNetworkCellInventory self = ref.get();
        if (self == null) {
            return;
        }
        self.markDirtyAndNotify();
    }

    private void markDirtyAndNotify() {
        this.dirty = true;
        NEEDS_NOTIFY.put(this, Boolean.TRUE);
    }

    /** 取得当前 RS 网络引用（按需重新解析 / 刷新），网络变更时自动迁移监听器。 */
    @Nullable
    private INetwork ensureNetwork() {
        if (network == null) {
            MinecraftServer srv = ServerLifecycleHooks.getCurrentServer();
            if (srv != null) {
                resolveNetwork(srv);
            }
        } else {
            refreshRefs();
        }
        return network;
    }

    /** 若底层网络对象被 RS 替换，重新取得缓存并迁移监听器。 */
    private void refreshRefs() {
        if (node == null) {
            return;
        }
        INetwork n = node.getNetwork();
        if (n != this.network) {
            detachListeners();
            this.network = n;
            if (n != null) {
                this.itemCache = n.getItemStorageCache();
                this.fluidCache = n.getFluidStorageCache();
                registerListener();
            } else {
                this.itemCache = null;
                this.fluidCache = null;
            }
        }
    }

    private void rebuild() {
        try {
            INetwork n = ensureNetwork();
            cache = new KeyCounter();
            if (n == null) {
                dirty = true;
                return;
            }
            try {
                addItemsToCache(n.getItemStorageCache());
                addFluidsToCache(n.getFluidStorageCache());
            } catch (Throwable cme) {
                LOGGER.warn("[rs2ae_cell] rebuild 遍历 RS 缓存异常，用最新状态重试一次", cme);
                INetwork n2 = ensureNetwork();
                cache = new KeyCounter();
                if (n2 != null) {
                    try {
                        addItemsToCache(n2.getItemStorageCache());
                        addFluidsToCache(n2.getFluidStorageCache());
                    } catch (Throwable ignore) {
                        LOGGER.warn("[rs2ae_cell] rebuild 二次遍历仍失败，本次降级为空");
                        cache = new KeyCounter();
                    }
                }
            }
            dirty = false;
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("[rs2ae_cell] rebuild 完成：暴露给 AE 的资源种类数={}", cache.size());
            }
        } catch (Throwable t) {
            LOGGER.error("[rs2ae_cell] rebuild 失败；单元降级为空直到 RS 恢复", t);
            cache = new KeyCounter();
            dirty = true;
        }
    }

    private void addItemsToCache(@Nullable IStorageCache<ItemStack> storageCache) {
        if (storageCache == null) {
            return;
        }
        for (StackListEntry<ItemStack> entry : new ArrayList<>(storageCache.getList().getStacks())) {
            try {
                ItemStack stack = entry.getStack();
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                AEKey aeKey = KeyConverter.toAEItemKey(stack);
                if (aeKey != null && filter.allowsRead(aeKey)) {
                    this.cache.add(aeKey, stack.getCount());
                }
            } catch (RuntimeException e) {
                LOGGER.warn("[rs2ae_cell] rebuild 时跳过某条 RS 物品", e);
            }
        }
    }

    private void addFluidsToCache(@Nullable IStorageCache<FluidStack> storageCache) {
        if (storageCache == null) {
            return;
        }
        for (StackListEntry<FluidStack> entry : new ArrayList<>(storageCache.getList().getStacks())) {
            try {
                FluidStack stack = entry.getStack();
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                AEKey aeKey = KeyConverter.toAEFluidKey(stack);
                if (aeKey != null && filter.allowsRead(aeKey)) {
                    this.cache.add(aeKey, stack.getAmount());
                }
            } catch (RuntimeException e) {
                LOGGER.warn("[rs2ae_cell] rebuild 时跳过某条 RS 流体", e);
            }
        }
    }

    @Override
    public void getAvailableStacks(KeyCounter out) {
        if (out == null || isInert) {
            return;
        }
        try {
            if (dirty || cache == null) {
                rebuild();
            }
            if (cache != null) {
                out.addAll(cache);
            }
        } catch (Throwable t) {
            LOGGER.error("[rs2ae_cell] getAvailableStacks 失败；降级为空", t);
        }
    }

    // ------------------------------------------------------------------
    // 写入 / 读出：均按「实测库存 delta」上报，杜绝 RS 内部异常导致的账目不平。
    // ------------------------------------------------------------------

    @Override
    public long insert(AEKey key, long amount, Actionable mode, IActionSource source) {
        if (isInert || amount <= 0 || key == null || !filter.allowsInsert(key)) {
            return 0;
        }
        try {
            if (key instanceof AEItemKey) {
                return insertItem((AEItemKey) key, amount, mode);
            }
            if (key instanceof AEFluidKey) {
                return insertFluid((AEFluidKey) key, amount, mode);
            }
        } catch (Throwable t) {
            LOGGER.error("[rs2ae_cell] insert 失败；返回 0", t);
        }
        return 0;
    }

    private long insertItem(AEItemKey key, long amount, Actionable mode) {
        ItemStack template = KeyConverter.toRSItemStack(key);
        if (template.isEmpty()) {
            return 0;
        }
        int size = (int) Math.min(amount, Integer.MAX_VALUE);
        INetwork n = ensureNetwork();
        if (n == null) {
            return 0;
        }
        ItemStack simRem = n.insertItem(template, size, Action.SIMULATE);
        long sim = size - (simRem == null ? 0 : simRem.getCount());
        if (sim <= 0) {
            return 0;
        }
        if (mode != Actionable.MODULATE) {
            return sim;
        }
        long before = countItem(n, template);
        try {
            n.insertItem(template, (int) sim, Action.PERFORM);
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] insert(EXECUTE) 触发 RS 内部异常；改按实测库存变化量上报（不丢不重）", t);
        }
        INetwork n2 = ensureNetwork();
        long after = (n2 == null) ? before : countItem(n2, template);
        long actual = clamp(after - before, size);
        if (actual > 0) {
            markDirtyAndNotify();
        }
        return actual;
    }

    private long insertFluid(AEFluidKey key, long amount, Actionable mode) {
        FluidStack template = KeyConverter.toRSFluidStack(key);
        if (template.isEmpty()) {
            return 0;
        }
        int size = (int) Math.min(amount, Integer.MAX_VALUE);
        INetwork n = ensureNetwork();
        if (n == null) {
            return 0;
        }
        FluidStack simRem = n.insertFluid(template, size, Action.SIMULATE);
        long sim = size - (simRem == null ? 0 : simRem.getAmount());
        if (sim <= 0) {
            return 0;
        }
        if (mode != Actionable.MODULATE) {
            return sim;
        }
        long before = countFluid(n, template);
        try {
            n.insertFluid(template, (int) sim, Action.PERFORM);
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] insertFluid(EXECUTE) 触发 RS 内部异常；改按实测库存变化量上报", t);
        }
        INetwork n2 = ensureNetwork();
        long after = (n2 == null) ? before : countFluid(n2, template);
        long actual = clamp(after - before, size);
        if (actual > 0) {
            markDirtyAndNotify();
        }
        return actual;
    }

    @Override
    public long extract(AEKey key, long amount, Actionable mode, IActionSource source) {
        if (isInert || amount <= 0 || key == null || !filter.allowsRead(key)) {
            return 0;
        }
        try {
            if (key instanceof AEItemKey) {
                return extractItem((AEItemKey) key, amount, mode);
            }
            if (key instanceof AEFluidKey) {
                return extractFluid((AEFluidKey) key, amount, mode);
            }
        } catch (Throwable t) {
            LOGGER.error("[rs2ae_cell] extract 失败；返回 0", t);
        }
        return 0;
    }

    private long extractItem(AEItemKey key, long amount, Actionable mode) {
        ItemStack template = KeyConverter.toRSItemStack(key);
        if (template.isEmpty()) {
            return 0;
        }
        int size = (int) Math.min(amount, Integer.MAX_VALUE);
        INetwork n = ensureNetwork();
        if (n == null) {
            return 0;
        }
        if (mode != Actionable.MODULATE) {
            ItemStack ext = n.extractItem(template, size, IComparer.COMPARE_NBT, Action.SIMULATE);
            return ext == null ? 0 : ext.getCount();
        }
        long before = countItem(n, template);
        int want = (int) Math.min((long) size, before);
        if (want <= 0) {
            return 0;
        }
        try {
            n.extractItem(template, want, IComparer.COMPARE_NBT, Action.PERFORM);
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] extract(EXECUTE) 触发 RS 内部异常；改按实测库存变化量上报（不丢不重）", t);
        }
        INetwork n2 = ensureNetwork();
        long after = (n2 == null) ? before : countItem(n2, template);
        long actual = clamp(before - after, want);
        if (actual > 0) {
            markDirtyAndNotify();
        }
        return actual;
    }

    private long extractFluid(AEFluidKey key, long amount, Actionable mode) {
        FluidStack template = KeyConverter.toRSFluidStack(key);
        if (template.isEmpty()) {
            return 0;
        }
        int size = (int) Math.min(amount, Integer.MAX_VALUE);
        INetwork n = ensureNetwork();
        if (n == null) {
            return 0;
        }
        if (mode != Actionable.MODULATE) {
            FluidStack ext = n.extractFluid(template, size, IComparer.COMPARE_NBT, Action.SIMULATE);
            return ext == null ? 0 : ext.getAmount();
        }
        long before = countFluid(n, template);
        int want = (int) Math.min((long) size, before);
        if (want <= 0) {
            return 0;
        }
        try {
            n.extractFluid(template, want, IComparer.COMPARE_NBT, Action.PERFORM);
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] extractFluid(EXECUTE) 触发 RS 内部异常；改按实测库存变化量上报", t);
        }
        INetwork n2 = ensureNetwork();
        long after = (n2 == null) ? before : countFluid(n2, template);
        long actual = clamp(before - after, want);
        if (actual > 0) {
            markDirtyAndNotify();
        }
        return actual;
    }

    private static long clamp(long value, long max) {
        if (value < 0) {
            return 0;
        }
        return Math.min(value, max);
    }

    private static long countItem(INetwork n, ItemStack template) {
        IStorageCache<ItemStack> c = n.getItemStorageCache();
        return (c == null) ? 0 : c.getList().getCount(template, IComparer.COMPARE_NBT);
    }

    private static long countFluid(INetwork n, FluidStack template) {
        IStorageCache<FluidStack> c = n.getFluidStorageCache();
        return (c == null) ? 0 : c.getList().getCount(template, IComparer.COMPARE_NBT);
    }

    @Override
    public Component getDescription() {
        if (isInert) {
            return Component.literal("RS Network Cell (闲置: 同网络已被占用)");
        }
        return Component.literal("RS Network Cell (" + filter.name().toLowerCase() + ")");
    }

    @Override
    public CellState getStatus() {
        if (isInert || bound == null || network == null) {
            return CellState.EMPTY;
        }
        if (cache == null || cache.isEmpty()) {
            return CellState.EMPTY;
        }
        return CellState.NOT_EMPTY;
    }

    @Override
    public double getIdleDrain() {
        return 0.0;
    }

    @Override
    public void persist() {
        try {
            detachListeners();
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] persist 移除监听失败（已忽略）", t);
        }
        if (isPrimary) {
            releaseClaim();
            isPrimary = false;
        }
    }

    public void detach() {
        try {
            detachListeners();
        } catch (Throwable t) {
            LOGGER.warn("[rs2ae_cell] detach 移除监听失败（已忽略）", t);
        }
        this.node = null;
        this.network = null;
        this.itemCache = null;
        this.fluidCache = null;
    }

    private void detachListeners() {
        if (itemCache != null && itemListener != null) {
            try {
                itemCache.removeListener(itemListener);
            } catch (Throwable ignore) {
                // 旧缓存可能正在被回收，忽略
            }
        }
        if (fluidCache != null && fluidListener != null) {
            try {
                fluidCache.removeListener(fluidListener);
            } catch (Throwable ignore) {
                // 同上
            }
        }
        this.itemListener = null;
        this.fluidListener = null;
    }
}
