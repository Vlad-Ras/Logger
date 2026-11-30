package com.roften.avilixlogger.client;

import com.roften.avilixlogger.client.gui.LogViewerClientHooks;
import com.roften.avilixlogger.client.gui.LogViewerKeybinds;
import com.roften.avilixlogger.client.gui.RollbackPreviewRenderer;
import com.roften.avilixlogger.compat.backpacked.BackpackEvents;
import com.roften.avilixlogger.compat.backpacked.BackpackSupport;

import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.ItemTooltipEvent;

/**
 * Client-only bootstrap.
 *
 * We register runtime listeners explicitly instead of using @EventBusSubscriber(bus=...),
 * because the 'bus' parameter is deprecated in the user's NeoForge version and emits warnings.
 */
@OnlyIn(Dist.CLIENT)
public final class ClientBootstrap {
    private ClientBootstrap() {}

    public static void init(IEventBus modBus) {
        // Keybinds
        modBus.addListener(LogViewerKeybinds::registerKeyMappings);

        // Runtime (game) bus listeners
        NeoForge.EVENT_BUS.addListener(LogViewerClientHooks::onLogin);
        NeoForge.EVENT_BUS.addListener(LogViewerClientHooks::onLogout);
        NeoForge.EVENT_BUS.addListener(LogViewerKeybinds::onClientTick);
        NeoForge.EVENT_BUS.addListener(RollbackPreviewRenderer::onRenderLevel);
        if (BackpackSupport.available()) {
            NeoForge.EVENT_BUS.addListener(ItemTooltipEvent.class, event -> {
                if (Minecraft.getInstance().getSingleplayerServer() == null) BackpackEvents.tooltip(event);
            });
        }
    }
}
