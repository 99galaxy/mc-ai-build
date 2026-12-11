package dev.mcagent;

import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;

@Mod("mcagent")
public final class McAgent {
    static final Logger LOG = LogUtils.getLogger();
    private Workshop workshop;

    public McAgent(IEventBus modBus) {
        modBus.addListener(this::network);
        NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) -> workshop = new Workshop(event.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post event) -> {
            if (workshop != null) workshop.tick();
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> {
            if (workshop != null) workshop.close();
            workshop = null;
        });
    }

    private void network(RegisterPayloadHandlersEvent event) {
        event.registrar("3").playBidirectional(BuildMessage.TYPE, BuildMessage.CODEC, (message, context) -> {
            if (workshop != null && context.player() instanceof ServerPlayer player) workshop.handle(player, message);
        });
    }
}
