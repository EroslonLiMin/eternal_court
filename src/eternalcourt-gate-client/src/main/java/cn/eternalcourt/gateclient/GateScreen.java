package cn.eternalcourt.gateclient;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.multiplayer.MultiplayerScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.CheckboxWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class GateScreen extends Screen {
    private final String serverKey;
    private final String username;
    private final boolean registered;
    private final String serverLastZone;
    private final String publicKeyBase64;
    private final String nonce;

    private GateTheme theme;
    private List<ZoneEntry> zones;
    private String selectedZoneId = "";
    private boolean dropdownOpen = false;
    private boolean showPassword = false;
    private boolean submitting = false;

    private TextFieldWidget passwordField;
    private TextFieldWidget confirmField;
    private CheckboxWidget rememberBox;
    private ButtonWidget togglePwdBtn;
    private ButtonWidget submitBtn;
    private ButtonWidget disconnectBtn;

    private String statusMessage = "";
    private int statusMessageColor = 0xFF6666;

    // Layout coordinates
    private int panelX, panelY, panelW, panelH;
    private int dropX, dropY, dropW, dropH;

    public GateScreen(String serverKey, String username, boolean registered, String lastZone,
                      String publicKeyBase64, String nonce, List<ZoneEntry> initialZones) {
        super(Text.literal("永续王庭 · 登录与选区"));
        this.serverKey = serverKey;
        this.username = username;
        this.registered = registered;
        this.serverLastZone = lastZone == null ? "" : lastZone;
        this.publicKeyBase64 = publicKeyBase64;
        this.nonce = nonce;
        this.zones = new ArrayList<>(initialZones);
    }

    @Override
    protected void init() {
        this.theme = GateTheme.load(MinecraftClient.getInstance());
        this.panelW = theme.panelWidth;
        this.panelH = registered ? theme.panelHeight : theme.panelHeightRegister;
        this.panelX = (this.width - panelW) / 2;
        this.panelY = (this.height - panelH) / 2;

        int innerX = panelX + 24;
        int innerW = panelW - 48;

        // Preserve any already-typed password across window resizes
        String prevPwd = passwordField != null ? passwordField.getText() : null;
        String prevConfirm = confirmField != null ? confirmField.getText() : null;
        boolean prevRemember = rememberBox != null && rememberBox.isChecked();

        Optional<CredentialStore.SavedCredential> saved = Optional.empty();
        if (prevPwd == null) {
            saved = CredentialStore.load(serverKey, username);
            if (saved.isPresent()) {
                prevPwd = saved.get().password();
                prevRemember = true;
            }
        }

        // Resolve initial zone selection (saved local > server lastZone > first available)
        if (selectedZoneId.isEmpty()) {
            String pref = saved.map(CredentialStore.SavedCredential::lastZoneId)
                    .filter(s -> !s.isEmpty())
                    .orElse(serverLastZone);
            pickInitialZone(pref);
        } else {
            ensureValidSelection();
        }

        int y = panelY + 86; // Account readonly box is drawn at panelY + 56

        // Password input
        int pwdW = innerW - 42;
        passwordField = new TextFieldWidget(textRenderer, innerX, y, pwdW, 20, Text.literal("密码"));
        passwordField.setMaxLength(64);
        passwordField.setPlaceholder(Text.literal(registered ? "请输入登录密码" : "请设置登录密码 (至少4位)"));
        passwordField.setRenderTextProvider((str, firstIndex) -> {
            if (showPassword) return OrderedText.styledForwardsVisitedString(str, Style.EMPTY);
            return OrderedText.styledForwardsVisitedString("•".repeat(str.length()), Style.EMPTY);
        });
        if (prevPwd != null) {
            passwordField.setText(prevPwd);
        }
        addDrawableChild(passwordField);

        togglePwdBtn = ButtonWidget.builder(Text.literal(showPassword ? "隐藏" : "显示"), btn -> {
            showPassword = !showPassword;
            btn.setMessage(Text.literal(showPassword ? "隐藏" : "显示"));
        }).dimensions(innerX + pwdW + 4, y, 38, 20).build();
        addDrawableChild(togglePwdBtn);

        y += 28;
        if (!registered) {
            confirmField = new TextFieldWidget(textRenderer, innerX, y, innerW, 20, Text.literal("确认密码"));
            confirmField.setMaxLength(64);
            confirmField.setPlaceholder(Text.literal("请再次输入确认密码"));
            confirmField.setRenderTextProvider((str, firstIndex) -> {
                if (showPassword) return OrderedText.styledForwardsVisitedString(str, Style.EMPTY);
                return OrderedText.styledForwardsVisitedString("•".repeat(str.length()), Style.EMPTY);
            });
            if (prevConfirm != null) {
                confirmField.setText(prevConfirm);
            }
            addDrawableChild(confirmField);
            y += 28;
        } else {
            confirmField = null;
        }

        // Zone dropdown geometry (custom rendered widget so popup renders on top)
        dropX = innerX;
        dropY = y + 12;
        dropW = innerW;
        dropH = 22;

        // Remember password checkbox
        int remY = dropY + dropH + 10;
        rememberBox = new CheckboxWidget(innerX, remY, innerW, 20, Text.literal("记住密码（下次进入免输入）"), prevRemember);
        addDrawableChild(rememberBox);

        // Submit + Disconnect buttons
        int btnY = remY + 28;
        int submitW = innerW - 64;
        submitBtn = ButtonWidget.builder(Text.literal(registered ? "确认进入" : "注册并进入"), btn -> attemptSubmit())
                .dimensions(innerX, btnY, submitW, 22).build();
        addDrawableChild(submitBtn);

        disconnectBtn = ButtonWidget.builder(Text.literal("断开"), btn -> disconnectToMenu())
                .dimensions(innerX + submitW + 6, btnY, 58, 22).build();
        addDrawableChild(disconnectBtn);

        updateSubmitButtonState();
        setInitialFocus(passwordField);
    }

    public void updateZones(List<ZoneEntry> updated) {
        this.zones = new ArrayList<>(updated);
        ensureValidSelection();
        updateSubmitButtonState();
    }

    public void handleAuthResult(boolean ok, String message, List<ZoneEntry> updatedZones) {
        this.submitting = false;
        if (updatedZones != null && !updatedZones.isEmpty()) {
            this.zones = new ArrayList<>(updatedZones);
            ensureValidSelection();
        }
        if (ok) {
            this.statusMessage = message;
            this.statusMessageColor = 0x55FF55;
            if (rememberBox != null && rememberBox.isChecked()) {
                CredentialStore.save(serverKey, username, passwordField.getText(), selectedZoneId);
            } else {
                CredentialStore.clear(serverKey, username);
            }
        } else {
            this.statusMessage = message;
            this.statusMessageColor = 0xFF5555;
        }
        updateSubmitButtonState();
    }

    private void pickInitialZone(String preferredId) {
        if (preferredId != null && !preferredId.isEmpty()) {
            for (ZoneEntry z : zones) {
                if (z.id().equals(preferredId) && z.selectable()) {
                    selectedZoneId = z.id();
                    return;
                }
            }
        }
        for (ZoneEntry z : zones) {
            if (z.selectable()) {
                selectedZoneId = z.id();
                return;
            }
        }
        selectedZoneId = zones.isEmpty() ? "" : zones.get(0).id();
    }

    private void ensureValidSelection() {
        ZoneEntry cur = getSelectedZone();
        if (cur != null && cur.selectable()) return;
        for (ZoneEntry z : zones) {
            if (z.selectable()) {
                selectedZoneId = z.id();
                return;
            }
        }
    }

    private ZoneEntry getSelectedZone() {
        for (ZoneEntry z : zones) {
            if (z.id().equals(selectedZoneId)) return z;
        }
        return null;
    }

    private void updateSubmitButtonState() {
        if (submitBtn == null) return;
        ZoneEntry sel = getSelectedZone();
        boolean canEnter = sel != null && sel.selectable();
        submitBtn.active = !submitting && canEnter;
        if (submitting) {
            submitBtn.setMessage(Text.literal("正在验证..."));
        } else if (!canEnter) {
            submitBtn.setMessage(Text.literal("暂无可进入分区"));
        } else {
            submitBtn.setMessage(Text.literal(registered ? "确认进入" : "注册并进入"));
        }
    }

    private void attemptSubmit() {
        if (submitting) return;
        dropdownOpen = false;
        String pwd = passwordField.getText();
        if (pwd == null || pwd.length() < 4) {
            statusMessage = "密码长度至少需要 4 位。";
            statusMessageColor = 0xFF5555;
            return;
        }
        if (!registered) {
            String confirm = confirmField != null ? confirmField.getText() : "";
            if (!pwd.equals(confirm)) {
                statusMessage = "两次输入的密码不一致，请核对。";
                statusMessageColor = 0xFF5555;
                return;
            }
        }
        ZoneEntry sel = getSelectedZone();
        if (sel == null || !sel.selectable()) {
            statusMessage = "当前选择的分区已爆满或维护中，请更换分区。";
            statusMessageColor = 0xFF5555;
            return;
        }

        try {
            submitting = true;
            statusMessage = "正在安全验证并连接 " + sel.name() + "...";
            statusMessageColor = 0xFFE066;
            updateSubmitButtonState();

            String encrypted = ClientCrypto.encryptLoginPayload(publicKeyBase64, nonce, pwd);
            EternalCourtGateClient.sendSubmitPacket(sel.id(), encrypted);
        } catch (Exception e) {
            submitting = false;
            statusMessage = "加密异常: " + e.getMessage();
            statusMessageColor = 0xFF5555;
            updateSubmitButtonState();
        }
    }

    private void disconnectToMenu() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world != null) {
            mc.world.disconnect();
        }
        mc.disconnect(new MultiplayerScreen(new TitleScreen()));
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
            attemptSubmit();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            // Check expanded dropdown items first (topmost z-order)
            if (dropdownOpen) {
                int itemH = 22;
                for (int i = 0; i < zones.size(); i++) {
                    int iy = dropY + dropH + i * itemH;
                    if (mouseX >= dropX && mouseX <= dropX + dropW && mouseY >= iy && mouseY <= iy + itemH) {
                        ZoneEntry clicked = zones.get(i);
                        if (clicked.selectable()) {
                            selectedZoneId = clicked.id();
                            statusMessage = "";
                            dropdownOpen = false;
                            updateSubmitButtonState();
                        } else {
                            statusMessage = clicked.name() + " 当前[" + clicked.label() + "]，无法进入！";
                            statusMessageColor = 0xFF5555;
                        }
                        return true;
                    }
                }
                // Clicking outside closes dropdown
                dropdownOpen = false;
                if (mouseX >= dropX && mouseX <= dropX + dropW && mouseY >= dropY && mouseY <= dropY + dropH) {
                    return true;
                }
            } else if (mouseX >= dropX && mouseX <= dropX + dropW && mouseY >= dropY && mouseY <= dropY + dropH) {
                dropdownOpen = true;
                EternalCourtGateClient.sendSimplePacket("REFRESH");
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
        // 1. Full-screen skinnable background texture (zero world bleed-through)
        ctx.drawTexture(theme.backgroundTexture, 0, 0, 0, 0, this.width, this.height, this.width, this.height);

        // 2. Centered panel texture
        ctx.drawTexture(theme.panelTexture, panelX, panelY, 0, 0, panelW, panelH, panelW, panelH);

        // 3. Logo emblem bar + title/subtitle
        ctx.drawTexture(theme.logoTexture, panelX + (panelW - 220) / 2, panelY + 8, 0, 0, 220, 40, 220, 40);
        ctx.drawCenteredTextWithShadow(textRenderer, theme.title, panelX + panelW / 2, panelY + 14, theme.titleColor);
        String sub = registered ? theme.subtitleLogin : theme.subtitleRegister;
        ctx.drawCenteredTextWithShadow(textRenderer, sub, panelX + panelW / 2, panelY + 30, theme.subtitleColor);

        int innerX = panelX + 24;
        int innerW = panelW - 48;

        // 4. Readonly Account display box
        ctx.drawTextWithShadow(textRenderer, "游戏账号（只读）", innerX, panelY + 46, theme.labelColor);
        ctx.fill(innerX, panelY + 57, innerX + innerW, panelY + 77, theme.readonlyBgColor);
        ctx.drawBorder(innerX, panelY + 57, innerW, 20, theme.inputBorderColor);
        ctx.drawTextWithShadow(textRenderer, username, innerX + 6, panelY + 63, 0xFFFFFF);
        String lockTag = "不可修改";
        int lockW = textRenderer.getWidth(lockTag);
        ctx.drawTextWithShadow(textRenderer, lockTag, innerX + innerW - lockW - 6, panelY + 63, 0x8892A8);

        // 5. Zone selector label + closed dropdown box
        ctx.drawTextWithShadow(textRenderer, "选择进入分区", dropX, dropY - 11, theme.labelColor);
        ctx.fill(dropX, dropY, dropX + dropW, dropY + dropH, theme.inputBgColor);
        ctx.drawBorder(dropX, dropY, dropW, dropH, dropdownOpen ? (0xFF000000 | theme.accentColor) : theme.inputBorderColor);

        ZoneEntry sel = getSelectedZone();
        if (sel != null) {
            ctx.drawTextWithShadow(textRenderer, sel.name(), dropX + 6, dropY + 7, 0xFFFFFF);
            String badge = "[" + sel.label() + "]";
            int bw = textRenderer.getWidth(badge);
            ctx.drawTextWithShadow(textRenderer, badge, dropX + dropW - bw - 18, dropY + 7, theme.getStatusColor(sel.status()));
        } else {
            ctx.drawTextWithShadow(textRenderer, "正在获取分区状态...", dropX + 6, dropY + 7, 0xAAAAAA);
        }
        ctx.drawTextWithShadow(textRenderer, dropdownOpen ? "▲" : "▼", dropX + dropW - 12, dropY + 7, theme.accentColor);

        // 6. Standard widgets (password fields, checkbox, buttons)
        super.render(ctx, mouseX, mouseY, delta);

        // 7. Inline status/error message
        if (!statusMessage.isEmpty()) {
            ctx.drawCenteredTextWithShadow(textRenderer, statusMessage, panelX + panelW / 2, panelY + panelH - 16, statusMessageColor);
        }

        // 8. Expanded dropdown overlay rendered LAST (guaranteed on top of buttons/checkboxes!)
        if (dropdownOpen && !zones.isEmpty()) {
            ctx.getMatrices().push();
            ctx.getMatrices().translate(0, 0, 300);
            int itemH = 22;
            int listH = zones.size() * itemH;
            ctx.fill(dropX, dropY + dropH, dropX + dropW, dropY + dropH + listH, theme.dropdownBgColor);
            ctx.drawBorder(dropX, dropY + dropH, dropW, listH, 0xFF000000 | theme.accentColor);

            for (int i = 0; i < zones.size(); i++) {
                ZoneEntry z = zones.get(i);
                int iy = dropY + dropH + i * itemH;
                boolean hovered = mouseX >= dropX && mouseX <= dropX + dropW && mouseY >= iy && mouseY <= iy + itemH;
                if (hovered && z.selectable()) {
                    ctx.fill(dropX + 1, iy + 1, dropX + dropW - 1, iy + itemH - 1, theme.dropdownHoverColor);
                } else if (!z.selectable()) {
                    ctx.fill(dropX + 1, iy + 1, dropX + dropW - 1, iy + itemH - 1, 0xAA1A1418);
                }
                int nameColor = z.selectable() ? 0xFFFFFF : 0x777777;
                ctx.drawTextWithShadow(textRenderer, z.name(), dropX + 6, iy + 7, nameColor);

                String badge = "[" + z.label() + "]";
                int bw = textRenderer.getWidth(badge);
                ctx.drawTextWithShadow(textRenderer, badge, dropX + dropW - bw - 8, iy + 7, theme.getStatusColor(z.status()));
            }
            ctx.getMatrices().pop();
        }
    }
}
