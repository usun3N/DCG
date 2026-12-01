package io.github.usun3n.dcm.client;

import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineLabel;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

/**
 * Asks the player, once, to accept the Minecraft EULA for the background worker, which is a
 * Minecraft dedicated server (spec §3.3). Nothing is installed or written before "I agree".
 */
public final class WorkerConsentScreen extends Screen {
    private static final String EULA_URL = "https://aka.ms/MinecraftEULA";

    @Nullable
    private final Screen parent;
    private final BooleanConsumer result;
    private MultiLineLabel text = MultiLineLabel.EMPTY;

    public WorkerConsentScreen(@Nullable Screen parent, BooleanConsumer result) {
        super(Component.literal("Distributed Chunk Generation"));
        this.parent = parent;
        this.result = result;
    }

    @Override
    protected void init() {
        text = MultiLineLabel.create(font, Component.literal(
                "This server asks players to help generate terrain. To do that, DCM runs a Minecraft "
                        + "dedicated server in the background on this PC while you play (it downloads the Forge "
                        + "server and Minecraft server files once, about 100 MB, and uses up to the configured memory).\n\n"
                        + "Running a Minecraft server requires accepting the Minecraft End User License Agreement ("
                        + EULA_URL + ").\n\n"
                        + "Do you agree to the Minecraft EULA and want to run the worker? You can turn it off at any "
                        + "time in config/dcm-client.toml (worker.enabled)."), width - 60);
        int y = height - 60;
        addRenderableWidget(Button.builder(Component.literal("Open EULA"), b -> Util.getPlatform().openUri(EULA_URL))
                .bounds(width / 2 - 155, y - 26, 310, 20).build());
        addRenderableWidget(Button.builder(Component.literal("I agree, run the worker"), b -> close(true))
                .bounds(width / 2 - 155, y, 150, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Not now"), b -> close(false))
                .bounds(width / 2 + 5, y, 150, 20).build());
    }

    private void close(boolean agreed) {
        minecraft.setScreen(parent);
        result.accept(agreed);
    }

    @Override
    public void onClose() {
        close(false);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        renderBackground(g);
        g.drawCenteredString(font, title, width / 2, 20, 0xFFFFFF);
        text.renderCentered(g, width / 2, 45, 10, 0xDDDDDD);
        super.render(g, mouseX, mouseY, partialTick);
    }
}
