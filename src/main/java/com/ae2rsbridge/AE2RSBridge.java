package com.ae2rsbridge;

import appeng.api.storage.StorageCells;
import com.ae2rsbridge.cell.RSNetworkCellHandler;
import com.ae2rsbridge.cell.RSNetworkCellInventory;
import com.ae2rsbridge.item.RSNetworkStorageCellItem;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * RS Network Cell（1.20.1 Forge 版）—— 把 Refined Storage 1.x 网络以 AE2 原生存储单元形式暴露给 AE2 网格。
 * <b>单向桥接</b>：只有 AE 网络能读取并在 RS 网络中存入物品 / 流体；RS 网络无法反向访问 AE 网络。
 * 玩家潜行右键 RS 线缆/控制器绑定，放入 ME 驱动器即可让 AE2 终端浏览并修改该 RS 网络。
 */
@Mod(AE2RSBridge.MODID)
public class AE2RSBridge {

    public static final String MODID = "rs2ae_cell";

    private static final Logger LOGGER = LoggerFactory.getLogger(AE2RSBridge.class);

    public static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, MODID);

    public static final DeferredRegister<CreativeModeTab> CREATIVE_MODE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, MODID);

    public static final RegistryObject<Item> RS_NETWORK_CELL_ITEM =
            ITEMS.register("rs_network_cell",
                    () -> new RSNetworkStorageCellItem(new Item.Properties().stacksTo(1)));

    public static final RegistryObject<CreativeModeTab> CREATIVE_TAB =
            CREATIVE_MODE_TABS.register(MODID, () -> CreativeModeTab.builder()
                    .title(Component.translatable("itemGroup.rs2ae_cell"))
                    .icon(() -> new ItemStack(RS_NETWORK_CELL_ITEM.get()))
                    .displayItems((params, output) -> output.accept(new ItemStack(RS_NETWORK_CELL_ITEM.get())))
                    .build());

    public AE2RSBridge() {
        LOGGER.info("[rs2ae_cell] RS Network Cell mod constructing (Refined Storage -> AE2 native cell).");
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        ITEMS.register(modEventBus);
        CREATIVE_MODE_TABS.register(modEventBus);
        modEventBus.addListener(this::commonSetup);
        // 服务端每刻轮询待解析的 RS 网络单元，使挂载时 RS 未就绪的单元能在 RS 上线后自愈。
        MinecraftForge.EVENT_BUS.addListener(this::onServerTick);
    }

    private void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            RSNetworkCellInventory.tickPending(server);
        }
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            StorageCells.addCellHandler(new RSNetworkCellHandler());
            LOGGER.info("[rs2ae_cell] registered RSNetworkCellHandler with AE2 StorageCells.");
        });
    }
}
