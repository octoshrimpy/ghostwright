package dev.ghostwright;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.Component;

/** Pick an online player to invite into a ghost co-op link; shows who is already linked. */
final class CoopScreen extends Screen {
    private final Screen parent;
    private int page;

    CoopScreen(Screen parent) {
        super(Component.translatable("ghostwright.coop.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        Minecraft mc = Minecraft.getInstance();
        List<String> names = mc.getConnection() == null ? List.of() : mc.getConnection().getOnlinePlayers().stream()
            .map(p -> p.getProfile().name()).filter(n -> !n.equals(mc.getUser().getName())).sorted().toList();
        int w = Math.min(200, width - 24), x = (width - w) / 2, rows = Math.max(1, (height - 110) / 22);
        page = Math.clamp(page, 0, Math.max(0, (names.size() - 1) / rows));
        for (int i = page * rows; i < Math.min(names.size(), (page + 1) * rows); i++) {
            String n = names.get(i);
            addRenderableWidget(Button.builder(Component.literal(n), b -> { Link.invite(n); onClose(); })
                .bounds(x, 48 + (i - page * rows) * 22, w, 20).build());
        }
        int y = height - 52;
        addRenderableWidget(Button.builder(Component.literal("<"), b -> { page--; rebuildWidgets(); })
            .bounds(x, y, 30, 20).build()).active = page > 0;
        addRenderableWidget(Button.builder(Component.literal(">"), b -> { page++; rebuildWidgets(); })
            .bounds(x + w - 30, y, 30, 20).build()).active = (page + 1) * rows < names.size();
        addRenderableWidget(Button.builder(Component.translatable("ghostwright.coop.leave"), b -> Session.closeAll())
            .bounds(x + 34, y, w - 68, 20).build()).active = !Session.ALL.isEmpty();
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose())
            .bounds(width / 2 - 75, height - 28, 150, 20).build());
        if (names.isEmpty()) addRenderableWidget(Button.builder(Component.translatable("ghostwright.coop.none"), b -> {})
            .bounds(x, 48, w, 20).build()).active = false;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        graphics.centeredText(font, title, width / 2, 12, 0xFFFFFFFF);
        graphics.centeredText(font, Component.translatable("ghostwright.coop.hint"), width / 2, 26, 0xFFAAAAAA);
        if (!Session.ALL.isEmpty()) graphics.centeredText(font, Component.translatable("ghostwright.coop.linked",
            String.join(", ", Session.ALL.stream().map(Session::name).toList())), width / 2, height - 66, 0xFF55FF55);
    }

    @Override
    public void onClose() {
        minecraft.setScreenAndShow(parent);
    }
}
