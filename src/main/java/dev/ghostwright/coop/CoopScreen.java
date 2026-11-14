package dev.ghostwright.coop;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Pick an online player to invite into a ghost co-op link; shows who is already linked. */
public final class CoopScreen extends Screen {
    private static final int MAX_BUTTON_WIDTH = 200;
    private static final int SIDE_MARGIN = 12;
    private static final int BUTTON_HEIGHT = 20;
    private static final int ROW_SPACING = 22;
    private static final int FIRST_ROW_Y = 48;
    private static final int RESERVED_VERTICAL_SPACE = 110; // title, hint, paging row and done button
    private static final int PAGE_BUTTON_WIDTH = 30;
    private static final int PAGE_BUTTON_GAP = 4;
    private static final int DONE_BUTTON_WIDTH = 150;
    private static final int TITLE_Y = 12;
    private static final int HINT_Y = 26;
    private static final int PAGING_ROW_OFFSET_FROM_BOTTOM = 52;
    private static final int DONE_OFFSET_FROM_BOTTOM = 28;
    private static final int LINKED_LABEL_OFFSET_FROM_BOTTOM = 66;
    private static final int COLOR_TITLE = 0xFFFFFFFF;
    private static final int COLOR_HINT = 0xFFAAAAAA;
    private static final int COLOR_LINKED = 0xFF55FF55;

    private final Screen parent;
    private int page;

    public CoopScreen(Screen parent) {
        super(Component.translatable("ghostwright.coop.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        Minecraft minecraft = Minecraft.getInstance();
        List<String> names = minecraft.getConnection() == null ? List.of() : minecraft.getConnection().getOnlinePlayers().stream()
            .map(info -> info.getProfile().name()).filter(name -> !name.equals(minecraft.getUser().getName())).sorted().toList();
        int buttonWidth = Math.min(MAX_BUTTON_WIDTH, width - 2 * SIDE_MARGIN);
        int left = (width - buttonWidth) / 2;
        int rows = Math.max(1, (height - RESERVED_VERTICAL_SPACE) / ROW_SPACING);
        page = Math.clamp(page, 0, Math.max(0, (names.size() - 1) / rows));
        for (int index = page * rows; index < Math.min(names.size(), (page + 1) * rows); index++) {
            String name = names.get(index);
            addRenderableWidget(Button.builder(Component.literal(name), button -> { Link.invite(name); onClose(); })
                .bounds(left, FIRST_ROW_Y + (index - page * rows) * ROW_SPACING, buttonWidth, BUTTON_HEIGHT).build());
        }
        int pagingRowY = height - PAGING_ROW_OFFSET_FROM_BOTTOM;
        addRenderableWidget(Button.builder(Component.literal("<"), button -> { page--; rebuildWidgets(); })
            .bounds(left, pagingRowY, PAGE_BUTTON_WIDTH, BUTTON_HEIGHT).build()).active = page > 0;
        addRenderableWidget(Button.builder(Component.literal(">"), button -> { page++; rebuildWidgets(); })
            .bounds(left + buttonWidth - PAGE_BUTTON_WIDTH, pagingRowY, PAGE_BUTTON_WIDTH, BUTTON_HEIGHT).build()).active = (page + 1) * rows < names.size();
        int leaveInset = PAGE_BUTTON_WIDTH + PAGE_BUTTON_GAP;
        addRenderableWidget(Button.builder(Component.translatable("ghostwright.coop.leave"), button -> Session.closeAll())
            .bounds(left + leaveInset, pagingRowY, buttonWidth - 2 * leaveInset, BUTTON_HEIGHT).build()).active = !Session.ALL.isEmpty();
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), button -> onClose())
            .bounds(width / 2 - DONE_BUTTON_WIDTH / 2, height - DONE_OFFSET_FROM_BOTTOM, DONE_BUTTON_WIDTH, BUTTON_HEIGHT).build());
        if (names.isEmpty()) addRenderableWidget(Button.builder(Component.translatable("ghostwright.coop.none"), button -> {})
            .bounds(left, FIRST_ROW_Y, buttonWidth, BUTTON_HEIGHT).build()).active = false;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        graphics.centeredText(font, title, width / 2, TITLE_Y, COLOR_TITLE);
        graphics.centeredText(font, Component.translatable("ghostwright.coop.hint"), width / 2, HINT_Y, COLOR_HINT);
        if (!Session.ALL.isEmpty()) graphics.centeredText(font, Component.translatable("ghostwright.coop.linked",
            String.join(", ", Session.ALL.stream().map(Session::name).toList())), width / 2, height - LINKED_LABEL_OFFSET_FROM_BOTTOM, COLOR_LINKED);
    }

    @Override
    public void onClose() {
        minecraft.setScreenAndShow(parent);
    }
}
