package dev.mcagent;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

final class ApiScreen extends Screen {
    private final Screen parent;
    private EditBox base;
    private EditBox model;
    private EditBox key;
    private Button test;
    private Thread checking;
    private boolean showKey;
    private String status = "";
    private int statusColor;
    private int left;
    private int top;
    private int formWidth;

    ApiScreen(Screen parent) {
        super(Component.literal("AI 建造 · 模型设置"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        var values = base == null ? ApiSettings.load() : values();
        formWidth = Math.min(320, width - 36);
        left = (width - formWidth) / 2;
        top = Math.max(4, (height - 202) / 2);

        base = field("API 地址", 38, formWidth, 512, values.base());
        base.setHint(Component.literal("https://api.example.com/v1"));
        model = field("模型名称", 75, formWidth, 160, values.model());
        model.setHint(Component.literal("服务商提供的模型 ID"));
        key = field("API 密钥", 112, formWidth - 52, 2048, values.key());
        key.setHint(Component.literal("本地模型可留空"));
        key.addFormatter((text, offset) -> showKey ? null
                : FormattedCharSequence.forward("*".repeat(text.length()), Style.EMPTY));
        addRenderableWidget(Button.builder(visibility(), button -> {
            showKey = !showKey;
            button.setMessage(visibility());
        }).bounds(left + formWidth - 48, top + 112, 48, 20).build());

        int cell = (formWidth - 8) / 3;
        test = addRenderableWidget(Button.builder(Component.literal("测试连接"), button -> testConnection())
                .bounds(left, top + 164, cell, 20).build());
        test.active = checking == null;
        addRenderableWidget(Button.builder(Component.literal("保存"), button -> save())
                .bounds(left + cell + 4, top + 164, cell, 20).build());
        addRenderableWidget(Button.builder(Component.literal("取消"), button -> onClose())
                .bounds(left + 2 * cell + 8, top + 164, formWidth - 2 * cell - 8, 20).build());
        setInitialFocus(base);
    }

    private EditBox field(String label, int y, int width, int limit, String text) {
        var field = new EditBox(font, left, top + y, width, 20, Component.literal(label)) {
            @Override protected MutableComponent createNarrationMessage() {
                return Component.literal(label);
            }
        };
        field.setMaxLength(limit);
        field.setValue(text);
        field.setResponder(value -> {
            stopTest();
            status = "";
        });
        return addRenderableWidget(field);
    }

    private Component visibility() { return Component.literal(showKey ? "隐藏" : "显示"); }

    private ApiSettings values() {
        return new ApiSettings(base.getValue().strip(), model.getValue().strip(), key.getValue().strip());
    }

    private void stopTest() {
        if (checking != null) checking.interrupt();
        checking = null;
        if (test != null) test.active = true;
    }

    private void testConnection() {
        try {
            status = "正在连接…";
            statusColor = 0xffffdb86;
            test.active = false;
            checking = ModelApi.request(values(), null, "", new ModelReply(), (answer, error) -> {
                Thread request = Thread.currentThread();
                screenExecutor.execute(() -> {
                    if (request != checking) return;
                    stopTest();
                    if (error != null) fail(error);
                    else {
                        status = "连接成功，模型已响应。";
                        statusColor = 0xff8bec97;
                    }
                });
            });
        } catch (IllegalArgumentException ex) {
            stopTest();
            fail(ex.getMessage());
        }
    }

    private void save() {
        try {
            values().save();
            onClose();
        } catch (IllegalArgumentException ex) {
            fail(ex.getMessage());
        } catch (java.io.IOException ex) {
            fail("无法写入设置，请检查游戏目录权限。");
        }
    }

    private void fail(String message) {
        status = message;
        statusColor = 0xffff8989;
    }

    @Override public void removed() {
        stopTest();
        super.removed();
    }

    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.centeredText(font, title, width / 2, top, 0xffffffff);
        graphics.text(font, "API 地址  ·  OpenAI 兼容", left, top + 25, 0xffeeeeee);
        graphics.text(font, "模型名称", left, top + 62, 0xffeeeeee);
        graphics.text(font, "API 密钥  ·  仅存于本机", left, top + 99, 0xffeeeeee);
        graphics.centeredText(font, font.plainSubstrByWidth(status, formWidth), width / 2, top + 142, statusColor);
        graphics.centeredText(font, "聊天输入 /aibuild <建造或拆除需求>", width / 2, top + 193, 0xffcccccc);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }
}
