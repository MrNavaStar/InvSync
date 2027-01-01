package mrnavastar.invsync.mixin;

import com.mojang.datafixers.DataFixer;
import mrnavastar.invsync.interfaces.IServerStatHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.stat.ServerStatHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ServerStatHandler.class)
public abstract class ServerStatHandlerMixin implements IServerStatHandler {

    @Shadow protected abstract String asString();

    @Shadow public abstract void parse(DataFixer dataFixer, String json);

    @Shadow @Final private MinecraftServer server;

    @Override
    public void writeStatData(String statData) {
        if (statData == null || server == null) return;

        if (!server.isOnThread()) {
            if (server.isRunning() && !server.isStopped()) {
                server.execute(() -> writeStatData(statData));
            }
            return;
        }

        parse(server.getDataFixer(), statData);
    }

    @Override
    public String readStatData() {
        if (server != null && !server.isOnThread() && server.isRunning() && !server.isStopped()) {
            return server.submit(this::readStatData).join();
        }

        return asString();
    }
}