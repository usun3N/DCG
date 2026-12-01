package io.github.usun3n.dcg.client;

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
        super(Component.translatable("screen.dcg.consent.title"));
        this.parent = parent;
        this.result = result;
    }

    @Override
    protected void init() {
        text = MultiLineLabel.create(font, Component.translatable("screen.dcg.consent.body", EULA_URL), width - 60);
        int y = height - 60;
        addRenderableWidget(Button.builder(Component.translatable("screen.dcg.consent.open_eula"), b -> Util.getPlatform().openUri(EULA_URL))
                .bounds(width / 2 - 155, y - 26, 310, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("screen.dcg.consent.agree"), b -> close(true))
                .bounds(width / 2 - 155, y, 150, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("screen.dcg.consent.decline"), b -> close(false))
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
