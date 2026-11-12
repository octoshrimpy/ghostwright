package dev.ghostwright;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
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
            .map(info -> info.getProfile().name()).filter(name -> !name.equals(mc.getUser().getName())).sorted().toList();
        int buttonWidth = Math.min(200, width - 24), left = (width - buttonWidth) / 2, rows = Math.max(1, (height - 110) / 22);
        page = Math.clamp(page, 0, Math.max(0, (names.size() - 1) / rows));
        for (int index = page * rows; index < Math.min(names.size(), (page + 1) * rows); index++) {
            String name = names.get(index);
            addRenderableWidget(Button.builder(Component.literal(name), button -> { Link.invite(name); onClose(); })
                .bounds(left, 48 + (index - page * rows) * 22, buttonWidth, 20).build());
        }
        int bottomRowY = height - 52;
        addRenderableWidget(Button.builder(Component.literal("<"), button -> { page--; rebuildWidgets(); })
            .bounds(left, bottomRowY, 30, 20).build()).active = page > 0;
        addRenderableWidget(Button.builder(Component.literal(">"), button -> { page++; rebuildWidgets(); })
            .bounds(left + buttonWidth - 30, bottomRowY, 30, 20).build()).active = (page + 1) * rows < names.size();
        addRenderableWidget(Button.builder(Component.translatable("ghostwright.coop.leave"), button -> Session.closeAll())
            .bounds(left + 34, bottomRowY, buttonWidth - 68, 20).build()).active = !Session.ALL.isEmpty();
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), button -> onClose())
            .bounds(width / 2 - 75, height - 28, 150, 20).build());
        if (names.isEmpty()) addRenderableWidget(Button.builder(Component.translatable("ghostwright.coop.none"), button -> {})
            .bounds(left, 48, buttonWidth, 20).build()).active = false;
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
