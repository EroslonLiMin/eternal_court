package cn.eternalcourt.gateclient;

import com.google.gson.JsonObject;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

final class VaultScreen extends HandledScreen<GenericContainerScreenHandler> {
    private static final int STORAGE_SLOTS = 54;
    private static final int MAIN_SLOTS_END = 81;
    private static final int PAGE_GROUP = 20;
    private static final int CENTER = 69;
    private static final int RIGHT = 244;
    private static final int PANEL_WIDTH = 170;
    private static final int SLOT_PITCH = 18;
    private static final int INK = 0xffeeeeee;

    private final VaultClient.StateReader stateReader = new VaultClient.StateReader();
    private final Map<Integer, Entry> entries = new LinkedHashMap<>();
    private final Set<Integer> selection = new LinkedHashSet<>();
    private final Map<String, Boolean> textures = new LinkedHashMap<>();
    private JsonObject state = new JsonObject();
    private TextFieldWidget query;
    private String draft = "";
    private String submitted = "";
    private String mode = "";
    private boolean renaming;
    private boolean locking;
    private int pageGroup;
    private int revision = -1;
    private int searchDelay;
    private int initialWait;

    VaultScreen(GenericContainerScreenHandler handler, PlayerInventory inventory, Text title) {
        super(handler, inventory, title);
        backgroundWidth = 308;
        backgroundHeight = 239;
        // GenericContainerScreenHandler tracks contents by raw index. These are its same
        // inventories and indices, with the coordinates and visibility of the vault layout.
        for (int raw = 0; raw < handler.slots.size(); raw++) {
            Slot original = handler.getSlot(raw);
            Slot placed = new VaultSlot(original, raw);
            placed.id = original.id;
            handler.slots.set(raw, placed);
        }
    }

    @Override
    protected void init() {
        super.init();
        textures.clear();
        for (String panel : new String[]{"search", "storage", "inventory", "mode", "pages", "category"}) {
            textures.put(panel, client.getResourceManager().getResource(texture(panel)).isPresent());
        }
        rebuildWidgets(false);
    }

    void acceptStateChunk(byte[] chunk) {
        try {
            JsonObject update = stateReader.accept(chunk);
            if (update == null) return;
            int nextRevision = update.get("viewRevision").getAsInt();
            boolean hadFocus = query != null && query.isFocused();
            if (nextRevision != revision) selection.clear();
            revision = nextRevision;
            state = update;
            mode = state.get("viewMode").getAsString();
            if (!normal()) locking = false;
            if (rules()) {
                renaming = false;
                searchDelay = 0;
            }
            int page = number("page");
            if (page <= pageGroup || page > pageGroup + PAGE_GROUP) {
                pageGroup = Math.max(0, (page - 1) / PAGE_GROUP) * PAGE_GROUP;
            }
            entries.clear();
            for (var element : state.getAsJsonArray("entries")) {
                var row = element.getAsJsonArray();
                int index = row.get(0).getAsInt();
                if (index < 0 || index >= STORAGE_SLOTS) continue;
                try {
                    ItemStack icon = ItemStack.fromNbt(StringNbtReader.parse(row.get(1).getAsString()));
                    entries.put(index, new Entry(icon, row.get(2).getAsString()));
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ignored) {
                    // A malformed display icon must not corrupt the rest of the view.
                }
            }
            rebuildWidgets(hadFocus);
        } catch (RuntimeException e) {
            EternalCourtGateClient.LOGGER.warn("Invalid warehouse screen state", e);
        }
    }

    private boolean normal() {
        return mode.equals("NORMAL");
    }

    private boolean rules() {
        return mode.equals("BLACKLIST") || mode.equals("WHITELIST");
    }

    private boolean ready() {
        return revision >= 0;
    }

    private boolean flag(String key) {
        return state.has(key) && state.get(key).getAsBoolean();
    }

    private int number(String key) {
        return state.has(key) ? state.get(key).getAsInt() : 0;
    }

    private String text(String key) {
        return state.has(key) ? state.get(key).getAsString() : "";
    }

    private static int slotX(int raw) {
        return CENTER + 4 + raw % 9 * SLOT_PITCH;
    }

    private static int slotY(int raw) {
        if (raw < STORAGE_SLOTS) return 32 + raw / 9 * SLOT_PITCH;
        if (raw < MAIN_SLOTS_END) return 166 + (raw - STORAGE_SLOTS) / 9 * SLOT_PITCH;
        return 220;
    }

    private int pageRows() {
        return (Math.max(0, Math.min(PAGE_GROUP, number("maxPages") - pageGroup)) + 3) / 4;
    }

    private int categoryCount() {
        return ready() ? state.getAsJsonArray("categoryLabels").size() + 1 : 0;
    }

    private void rebuildWidgets(boolean focusSearch) {
        clearChildren();
        query = null;
        button("×", CENTER + 152, 21, 15, 10, this::close);
        if (!ready()) return;

        button("仓库", 4, 24, 56, 14, () -> {
            clearSearch();
            VaultClient.send(rules() ? "RETURN_VAULT" : "RETURN_NORMAL");
        }).active = !normal();
        button("黑名单", 4, 41, 56, 14, () -> openRules("OPEN_BLACKLIST")).active = !mode.equals("BLACKLIST");
        button("白名单", 4, 58, 56, 14, () -> openRules("OPEN_WHITELIST")).active = !mode.equals("WHITELIST");
        if (!rules()) {
            addSearch(focusSearch);
            addPages();
            addCategories();
            button("‹", CENTER + 129, 140, 17, 11, () -> VaultClient.send("PREV_PAGE")).active = flag("canPrev");
            button("›", CENTER + 148, 140, 17, 11, () -> VaultClient.send("NEXT_PAGE")).active = flag("canNext");
        }
        if (normal()) {
            button("整理", CENTER + 3, 140, 25, 11, () -> VaultClient.send("SORT"));
            button("存入", CENTER + 30, 140, 25, 11, () -> VaultClient.send("DEPOSIT_ALL"));
            button("堆叠", CENTER + 57, 140, 25, 11, () -> VaultClient.send("DEPOSIT_MATCH"));
            button(locking ? "完成" : "保护", CENTER + 84, 140, 27, 11, () -> {
                locking = !locking;
                rebuildWidgets(false);
            });
        } else if (rules()) {
            button("清空规则", CENTER + 4, 140, 45, 11, () -> VaultClient.send("CLEAR_FILTER"));
        }
    }

    private void openRules(String action) {
        searchDelay = 0;
        VaultClient.send(action);
    }

    private void addSearch(boolean focusSearch) {
        query = new TextFieldWidget(textRenderer, x + CENTER + 3, y + 2, 106, 12, Text.literal("搜索"));
        query.setMaxLength(36);
        query.setPlaceholder(Text.literal(renaming ? "输入页名" : "搜索所有页"));
        query.setText(draft);
        query.setChangedListener(value -> {
            draft = value;
            if (!renaming) searchDelay = 6;
        });
        addDrawableChild(query);
        if (focusSearch) {
            setFocused(query);
            query.setFocused(true);
        }
        button(renaming ? "保存" : "搜索", CENTER + 111, 2, 26, 12, this::submitSearch);
        button(normal() ? (renaming ? "取消" : "改名") : "清除", CENTER + 139, 2, 27, 12, () -> {
            if (normal()) {
                renaming = !renaming;
                draft = renaming ? text("pageTitle") : "";
                searchDelay = 0;
                rebuildWidgets(renaming);
            } else {
                clearSearch();
                VaultClient.send("RETURN_NORMAL");
            }
        });
    }

    private void clearSearch() {
        renaming = false;
        draft = "";
        submitted = "";
        searchDelay = 0;
        if (query != null) query.setText("");
    }

    private void submitSearch() {
        searchDelay = 0;
        if (rules()) return;
        if (renaming) {
            VaultClient.send("RENAME_PAGE", Integer.toString(number("page")), draft);
            clearSearch();
            rebuildWidgets(false);
        } else if (!draft.equals(submitted)) {
            submitted = draft;
            VaultClient.send("SEARCH", draft);
        }
    }

    private void addPages() {
        int max = number("maxPages");
        int last = Math.min(max, pageGroup + PAGE_GROUP);
        for (int page = pageGroup + 1; page <= last; page++) {
            final int target = page;
            int index = page - pageGroup - 1;
            var widget = button(Integer.toString(page), 3 + index % 4 * 15, 99 + index / 4 * 15, 13, 13, () -> {
                clearSearch();
                VaultClient.send("PAGE", Integer.toString(target));
            });
            widget.active = page <= number("unlockedPages") && (!normal() || page != number("page"));
        }
        int footer = 99 + pageRows() * 15;
        if (pageGroup > 0) button("‹", 3, footer, 28, 12, () -> showPageGroup(pageGroup - PAGE_GROUP));
        if (last < max) button("›", 33, footer, 28, 12, () -> showPageGroup(pageGroup + PAGE_GROUP));
    }

    private void showPageGroup(int offset) {
        pageGroup = offset;
        rebuildWidgets(false);
    }

    private void addCategories() {
        button("全部", RIGHT + 4, 36, 56, 13, () -> openCategory("all")).active = !normal();
        var labels = state.getAsJsonArray("categoryLabels");
        var unlocked = state.getAsJsonObject("catUnlockedMap");
        for (int i = 0; i < labels.size(); i++) {
            var row = labels.get(i).getAsJsonArray();
            String id = row.get(0).getAsString();
            String name = textRenderer.trimToWidth(row.get(1).getAsString(), 50);
            var widget = button(name, RIGHT + 4, 51 + i * 15, 56, 13, () -> openCategory(id));
            widget.active = unlocked.has(id) && unlocked.get(id).getAsBoolean() && !id.equals(text("activeCategory"));
        }
    }

    private void openCategory(String id) {
        clearSearch();
        VaultClient.send("CATEGORY", id);
    }

    private ButtonWidget button(String label, int px, int py, int w, int h, Runnable action) {
        return addDrawableChild(ButtonWidget.builder(Text.literal(label), button -> action.run())
                .dimensions(x + px, y + py, w, h).build());
    }

    @Override
    protected void handledScreenTick() {
        if (!ready() && ++initialWait == 12) VaultClient.send("SYNC");
        if (query != null) query.tick();
        if (searchDelay > 0 && --searchDelay == 0) submitSearch();
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (query != null && query.isFocused() && keyCode != GLFW.GLFW_KEY_ESCAPE) {
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                submitSearch();
                setFocused(null);
            } else {
                query.keyPressed(keyCode, scanCode, modifiers);
            }
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context);
        super.render(context, mouseX, mouseY, delta);
        drawMouseoverTooltip(context, mouseX, mouseY);
        if (!normal() && handler.getCursorStack().isEmpty()) {
            int raw = pointedSlot(mouseX, mouseY);
            Entry entry = entries.get(raw);
            if (entry != null) {
                var tooltip = new ArrayList<>(getTooltipFromItem(entry.icon()));
                tooltip.add(Text.literal(rules() ? "点击移除规则" : "来源 · 第 " + entry.caption() + " 页"));
                context.drawTooltip(textRenderer, tooltip, entry.icon().getTooltipData(), mouseX, mouseY);
            }
        }
    }

    @Override
    protected void drawBackground(DrawContext context, float delta, int mouseX, int mouseY) {
        panel(context, "storage", CENTER, 19, PANEL_WIDTH, 134);
        panel(context, "inventory", CENTER, 155, PANEL_WIDTH, 84);
        label(context, ready() ? text("pageTitle") : "正在读取仓库…", CENTER + 4, 21, 144);
        label(context, rules() ? "点击背包物品添加规则" : "背包", CENTER + 4, 157, 162);
        if (ready()) {
            panel(context, "mode", 0, 19, 64, 57);
            if (!rules()) {
                panel(context, "search", CENTER, 0, PANEL_WIDTH, 16);
                panel(context, "pages", 0, 84, 64, 19 + pageRows() * 15 + (number("maxPages") > 20 ? 12 : 0));
                panel(context, "category", RIGHT, 19, 64, 20 + categoryCount() * 15);
                label(context, "仓库页", 4, 87, 52);
                label(context, "分类", RIGHT + 4, 23, 52);
            }
        }

        for (int raw = 0; raw < handler.slots.size(); raw++) {
            if (raw < STORAGE_SLOTS && !normal()) continue;
            int tint = locked(raw) ? 0xff615645 : 0xff3e4145;
            cell(context, raw, tint);
        }
        int pointed = entries.isEmpty() ? -1 : pointedSlot(mouseX, mouseY);
        for (var entry : entries.entrySet()) {
            int raw = entry.getKey();
            int tint = raw == pointed || selection.contains(raw) ? 0xff596678 : 0xff484e56;
            cell(context, raw, tint);
            var stack = entry.getValue().icon();
            int left = x + slotX(raw);
            int top = y + slotY(raw);
            context.drawItem(stack, left, top);
            context.drawItemInSlot(textRenderer, stack, left, top);
        }
        if (flag("searchEmpty")) label(context, "没有匹配的物品", CENTER + 43, 82, 101);
    }

    @Override
    protected void drawForeground(DrawContext context, int mouseX, int mouseY) {
        // Labels are part of the separate panels.
    }

    private boolean locked(int raw) {
        if (raw < STORAGE_SLOTS || raw >= MAIN_SLOTS_END || !state.has("lockedContainerMap")) return false;
        return state.getAsJsonObject("lockedContainerMap").has(Integer.toString(raw));
    }

    private void label(DrawContext context, String value, int px, int py, int width) {
        context.drawText(textRenderer, textRenderer.trimToWidth(value, width), x + px, y + py, INK, false);
    }

    private static Identifier texture(String panel) {
        return new Identifier("eternalcourt_gate", "textures/gui/vault/" + panel + ".png");
    }

    private void panel(DrawContext context, String name, int px, int py, int w, int h) {
        int left = x + px;
        int top = y + py;
        if (Boolean.TRUE.equals(textures.get(name))) {
            context.drawTexture(texture(name), left, top, 0, 0, w, h, w, h);
        } else {
            context.fill(left, top, left + w, top + h, 0xff737b84);
            context.fill(left + 1, top + 1, left + w - 1, top + h - 1, 0xff222428);
        }
    }

    private void cell(DrawContext context, int raw, int color) {
        int left = x + slotX(raw);
        int top = y + slotY(raw);
        context.fill(left, top, left + 16, top + 16, color);
    }

    private int pointedSlot(double mouseX, double mouseY) {
        for (Slot slot : handler.slots) {
            if (isPointWithinBounds(slot.x, slot.y, 16, 16, mouseX, mouseY)) return slot.id;
        }
        return -1;
    }

    private boolean isViewAction(int raw) {
        if (raw < 0 || !ready() || normal()) return false;
        if (raw < STORAGE_SLOTS) return entries.containsKey(raw);
        return rules() || (mode.equals("CATEGORY") && hasShiftDown());
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int raw = pointedSlot(mouseX, mouseY);
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && isViewAction(raw)) {
            if (!handler.getCursorStack().isEmpty()) return true;
            if (hasShiftDown()) selection.add(raw);
            else VaultClient.send("VIEW_CLICK", Integer.toString(revision), Integer.toString(raw));
            return true;
        }
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && locking && raw >= STORAGE_SLOTS && raw < MAIN_SLOTS_END) {
            VaultClient.send("TOGGLE_LOCK_SLOT", Integer.toString(raw));
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && !selection.isEmpty()) {
            int raw = pointedSlot(mouseX, mouseY);
            if (isViewAction(raw) && (raw < STORAGE_SLOTS) == (selection.iterator().next() < STORAGE_SLOTS)) {
                selection.add(raw);
            }
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && !selection.isEmpty()) {
            String slots = selection.stream().map(String::valueOf).collect(Collectors.joining(","));
            selection.clear();
            VaultClient.send("VIEW_SHIFT", Integer.toString(revision), slots);
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    protected void onMouseClick(Slot slot, int slotId, int button, SlotActionType action) {
        if (rules() || !ready()) return;
        if (!normal() && (action == SlotActionType.QUICK_MOVE || action == SlotActionType.PICKUP_ALL)) return;
        if (slot instanceof VaultSlot placed && !placed.canInteract()) return;
        super.onMouseClick(slot, slotId, button, action);
    }

    private record Entry(ItemStack icon, String caption) {}

    private final class VaultSlot extends Slot {
        private final int raw;

        private VaultSlot(Slot original, int raw) {
            super(original.inventory, original.getIndex(), slotX(raw), slotY(raw));
            this.raw = raw;
        }

        @Override
        public boolean isEnabled() {
            return raw >= STORAGE_SLOTS || normal();
        }

        private boolean canInteract() {
            return isEnabled() && ready() && !rules()
                    && !(locking && raw >= STORAGE_SLOTS && raw < MAIN_SLOTS_END);
        }

        @Override
        public boolean canTakeItems(PlayerEntity player) {
            return canInteract() && super.canTakeItems(player);
        }

        @Override
        public boolean canInsert(ItemStack stack) {
            return canInteract() && super.canInsert(stack);
        }
    }
}
