package dev.mcagent;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

final class TaskScreen extends Screen {
    @FunctionalInterface
    interface Action {
        void run(TaskView task, String action, String text);
    }

    private enum Filter {
        ALL("全部"),
        ACTIVE("进行中"),
        PENDING("待处理"),
        ENDED("已结束");

        private final String label;

        Filter(String label) {
            this.label = label;
        }
    }

    private record TextLine(FormattedCharSequence text) {}
    private record Draft(int revision, String text) {}

    private static final int OUTER_GAP = 6;
    private static final int PANEL_GAP = 6;
    private static final int BUTTON_HEIGHT = 20;
    private static final int LIST_ROW_HEIGHT = 40;
    private static final int SCROLL_STEP = 28;

    private final Supplier<List<TaskView>> taskSource;
    private final Action action;
    private final Map<Filter, Button> filterButtons = new EnumMap<>(Filter.class);
    private final Map<UUID, Draft> drafts = new HashMap<>();

    private List<TaskView> tasks = List.of();
    private List<TaskView> visibleTasks = List.of();
    private Filter filter = Filter.ALL;
    private UUID selectedId;
    private TaskView displayedTask;
    private int listScroll;
    private int detailScroll;
    private int detailContentHeight;
    private int listViewportHeight;
    private String notice = "";
    private int noticeColor = 0xffaaaaaa;
    private UUID boundDraftId;
    private int boundDraftRevision = -1;

    private int contentTop;
    private int contentBottom;
    private int listX;
    private int listY;
    private int listWidth;
    private int detailX;
    private int detailY;
    private int detailWidth;
    private int detailBodyTop;
    private int detailBodyBottom;
    private int detailBodyX;
    private int detailBodyWidth;

    private Button settingsButton;
    private Button primaryButton;
    private Button finishButton;
    private Button laterButton;
    private Button cancelButton;
    private EditBox reviseBox;
    private Button reviseButton;

    TaskScreen(Supplier<List<TaskView>> tasks, Action action) {
        this(tasks, action, null);
    }

    TaskScreen(Supplier<List<TaskView>> tasks, Action action, UUID initialTaskId) {
        super(Component.literal("AI 建造 · 任务管理"));
        this.taskSource = tasks;
        this.action = action;
        this.selectedId = initialTaskId;
    }

    @Override
    protected void init() {
        settingsButton = addButton("模型设置", this::openSettings,
                "配置模型接口。密钥只保存在本机。");

        for (Filter value : Filter.values()) {
            Button button = addButton(value.label, () -> {
                filter = value;
                listScroll = 0;
                detailScroll = 0;
                refresh();
            }, filterDescription(value));
            filterButtons.put(value, button);
        }

        primaryButton = addButton("批准验收", this::primary, "批准后将调用模型检查实际施工，返工需另行批准。");
        finishButton = addButton("直接完工", this::finish, "跳过当前验收或返工审批并结束任务。");
        laterButton = addButton("稍后处理", this::onClose, "关闭界面，保留待审批任务。");
        cancelButton = addButton("取消任务", this::cancel, "取消当前活动的生成或施工任务。");

        reviseBox = addRenderableWidget(new EditBox(font, 0, 0, 100, BUTTON_HEIGHT,
                Component.literal("修改意见")));
        reviseBox.setMaxLength(512);
        reviseBox.setHint(Component.literal("修改意见（可选）"));
        reviseBox.setResponder(value -> {
            if (boundDraftId != null) {
                drafts.put(boundDraftId, new Draft(boundDraftRevision, value));
            }
        });
        reviseButton = addButton("提交意见", this::submitRevision, "提交非空修改意见并等待验收。");

        layout();
        refresh();
        syncControls(selected());
    }

    private Button addButton(String label, Runnable press, String tooltip) {
        return addRenderableWidget(Button.builder(Component.literal(label), ignored -> press.run())
                .tooltip(Tooltip.create(Component.literal(tooltip)))
                .bounds(0, 0, 50, BUTTON_HEIGHT)
                .build());
    }

    private void layout() {
        int gap = width < 340 ? 4 : 6;
        int settingsWidth = width < 360 ? 54 : 62;
        settingsButton.setRectangle(settingsWidth, 18, width - OUTER_GAP - settingsWidth, 3);

        int filterWidth = (width - 2 * OUTER_GAP - 3 * gap) / 4;
        int x = OUTER_GAP;
        for (Filter value : Filter.values()) {
            filterButtons.get(value).setRectangle(filterWidth, 18, x, 25);
            x += filterWidth + gap;
        }

        contentTop = 57;
        contentBottom = height - OUTER_GAP;
        listX = OUTER_GAP;
        listY = contentTop;
        listWidth = Math.min(140, Math.max(104, (width - 2 * OUTER_GAP) / 3));
        int listHeight = Math.max(80, contentBottom - listY);
        listViewportHeight = Math.max(1, listHeight - 28);
        detailX = listX + listWidth + PANEL_GAP;
        detailY = contentTop;
        detailWidth = Math.max(120, width - OUTER_GAP - detailX);
        detailBodyX = detailX + 7;
        detailBodyWidth = Math.max(60, detailWidth - 14);
    }

    private void refresh() {
        tasks = taskSource.get();
        visibleTasks = tasks.stream().filter(task -> matches(filter, task)).toList();
        TaskView selected = resolveSelection();

        listScroll = clamp(listScroll, 0,
                Math.max(0, visibleTasks.size() * LIST_ROW_HEIGHT - listViewportHeight));
        updateFilterLabels();
        syncSelected(selected);
    }

    private void updateFilterLabels() {
        for (Filter value : Filter.values()) {
            long count = tasks.stream().filter(task -> matches(value, task)).count();
            var label = Component.literal(value.label + " " + count);
            if (filter == value) label.withStyle(ChatFormatting.YELLOW);
            filterButtons.get(value).setMessage(label);
        }
    }

    private void syncSelected(TaskView selected) {
        UUID id = selected == null ? null : selected.id();
        int revision = selected == null ? -1 : selected.revision();
        if (id == null || !id.equals(boundDraftId) || revision != boundDraftRevision) {
            saveBoundDraft();
            boundDraftId = id;
            boundDraftRevision = revision;
            Draft draft = id == null ? null : drafts.get(id);
            reviseBox.setValue(draft != null && draft.revision() == revision ? draft.text() : "");
            detailScroll = 0;
        }
    }

    private void syncControls(TaskView selected) {
        String phase = phase(selected);
        boolean correction = phase.equals("await_correction");
        boolean review = phase.equals("await_review");
        boolean rework = phase.equals("await_rework");
        boolean active = isActive(phase);

        primaryButton.visible = review || rework || correction;
        finishButton.visible = review || rework;
        laterButton.visible = review || rework;
        cancelButton.visible = active;
        reviseBox.visible = rework;
        reviseBox.active = rework;
        reviseButton.visible = rework;

        primaryButton.setMessage(Component.literal(correction ? "退回给模型" : rework ? "批准返工" : "批准验收"));
        finishButton.setMessage(Component.literal(rework ? "拒绝返工" : "直接完工"));
        primaryButton.setTooltip(Tooltip.create(Component.literal(switch (phase) {
            case "await_correction" -> "把上一版方案和冲突详情发给模型修正一次。通过校验后开始施工。";
            case "await_rework" -> "批准本版返工，工匠将按修改清单继续施工。";
            default -> "批准后将调用模型检查实际施工。返工需另行批准。";
        })));

        int bodyBottom;
        if (rework) {
            int editY = contentBottom - 66;
            int inputWidth = Math.max(60, detailWidth - 52);
            reviseBox.setRectangle(inputWidth, BUTTON_HEIGHT, detailX, editY);
            reviseButton.setRectangle(detailWidth - inputWidth - 4, BUTTON_HEIGHT,
                    detailX + inputWidth + 4, editY);
            placePair(primaryButton, finishButton, contentBottom - 43);
            placePair(laterButton, cancelButton, contentBottom - 20);
            bodyBottom = editY - 4;
        } else if (review) {
            placePair(primaryButton, finishButton, contentBottom - 43);
            placePair(laterButton, cancelButton, contentBottom - 20);
            bodyBottom = contentBottom - 47;
        } else if (correction) {
            placePair(primaryButton, cancelButton, contentBottom - 20);
            bodyBottom = contentBottom - 24;
        } else if (active) {
            cancelButton.setRectangle(detailWidth, BUTTON_HEIGHT, detailX, contentBottom - 20);
            bodyBottom = contentBottom - 24;
        } else {
            bodyBottom = contentBottom - 4;
        }

        detailBodyTop = detailY + 26;
        detailBodyBottom = Math.max(detailBodyTop + 20, bodyBottom);
    }

    private void placePair(Button left, Button right, int y) {
        int leftWidth = (detailWidth - 4) / 2;
        left.setRectangle(leftWidth, BUTTON_HEIGHT, detailX, y);
        right.setRectangle(detailWidth - leftWidth - 4, BUTTON_HEIGHT, detailX + leftWidth + 4, y);
    }

    private TaskView selected() {
        if (selectedId != null) {
            for (TaskView task : visibleTasks) {
                if (selectedId.equals(task.id())) return task;
            }
        }
        return null;
    }

    private TaskView resolveSelection() {
        TaskView selected = selected();
        if (selected != null) return selected;
        if (visibleTasks.isEmpty()) {
            selectedId = null;
            return null;
        }
        selectedId = visibleTasks.getFirst().id();
        return visibleTasks.getFirst();
    }

    private void primary() {
        TaskView task = displayedTask;
        if (task == null) return;
        if (phase(task).equals("await_review")) {
            submit(task, "review", "");
        } else if (phase(task).equals("await_rework")) {
            submit(task, "rework", "");
        } else if (phase(task).equals("await_correction")) {
            submit(task, "correct", "");
        }
    }

    private void finish() {
        TaskView task = displayedTask;
        if (task == null) return;
        String phase = phase(task);
        if (phase.equals("await_review") || phase.equals("await_rework")) {
            submit(task, "finish", "");
        }
    }

    private void cancel() {
        TaskView task = displayedTask;
        if (task != null && isActive(phase(task))) submit(task, "cancel", "");
    }

    private void submitRevision() {
        TaskView task = displayedTask;
        if (task == null || !phase(task).equals("await_rework")) return;
        String text = reviseBox.getValue().strip();
        if (text.isEmpty()) {
            setNotice("请先填写非空的修改意见。", 0xffffb45f);
            reviseBox.setFocused(true);
            return;
        }
        submit(task, "revise", text);
        drafts.remove(task.id());
        reviseBox.setValue("");
    }

    private void submit(TaskView task, String actionName, String text) {
        action.run(task, actionName, text);
        setNotice(switch (actionName) {
            case "correct" -> "已把方案和冲突详情退回给模型。";
            case "review" -> "验收已提交，等待任务状态更新。";
            case "rework" -> "本版返工已批准，等待任务状态更新。";
            case "finish" -> "完工指令已提交，等待任务状态更新。";
            case "revise" -> "修改意见已提交，任务将回到待验收。";
            case "cancel" -> "取消指令已提交。";
            default -> "操作已提交。";
        }, 0xff9fd69f);
    }

    private void openSettings() {
        saveBoundDraft();
        minecraft.gui.setScreen(new ApiScreen(this));
    }

    @Override
    public void onClose() {
        saveBoundDraft();
        minecraft.gui.setScreen(null);
    }

    private void saveBoundDraft() {
        if (boundDraftId != null && reviseBox != null) {
            drafts.put(boundDraftId, new Draft(boundDraftRevision, reviseBox.getValue()));
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) return true;
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) return false;

        for (int index = 0; index < visibleTasks.size(); index++) {
            int rowY = listY + 24 + index * LIST_ROW_HEIGHT - listScroll;
            if (event.x() >= listX && event.x() < listX + listWidth
                    && event.y() >= rowY && event.y() < rowY + LIST_ROW_HEIGHT - 2
                    && event.y() >= listY + 24 && event.y() < contentBottom - 4) {
                selectedId = visibleTasks.get(index).id();
                detailScroll = 0;
                refresh();
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (super.mouseScrolled(mouseX, mouseY, horizontal, vertical)) return true;
        int delta = (int) Math.round(-vertical * SCROLL_STEP);
        if (mouseIn(mouseX, mouseY, listX, listY + 20, listWidth, contentBottom - listY - 24)) {
            int maximum = Math.max(0, visibleTasks.size() * LIST_ROW_HEIGHT - listViewportHeight);
            listScroll = clamp(listScroll + delta, 0, maximum);
            return maximum > 0;
        }
        if (mouseIn(mouseX, mouseY, detailBodyX, detailBodyTop, detailBodyWidth,
                detailBodyBottom - detailBodyTop)) {
            int maximum = Math.max(0, detailContentHeight - (detailBodyBottom - detailBodyTop));
            detailScroll = clamp(detailScroll + delta, 0, maximum);
            return maximum > 0;
        }
        return false;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (super.keyPressed(event)) return true;
        if (event.isUp()) {
            moveSelection(-1);
            return true;
        }
        if (event.isDown()) {
            moveSelection(1);
            return true;
        }
        return false;
    }

    private void moveSelection(int direction) {
        if (visibleTasks.isEmpty()) return;
        int current = 0;
        for (int index = 0; index < visibleTasks.size(); index++) {
            if (visibleTasks.get(index).id().equals(selectedId)) {
                current = index;
                break;
            }
        }
        int next = clamp(current + direction, 0, visibleTasks.size() - 1);
        selectedId = visibleTasks.get(next).id();
        int rowTop = next * LIST_ROW_HEIGHT;
        if (rowTop < listScroll) listScroll = rowTop;
        if (rowTop + LIST_ROW_HEIGHT > listScroll + listViewportHeight) {
            listScroll = rowTop + LIST_ROW_HEIGHT - listViewportHeight;
        }
        detailScroll = 0;
        refresh();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        refresh();
        TaskView selected = selected();
        if (displayedTask != null && (selected == null || !selected.id().equals(displayedTask.id())
                || selected.revision() != displayedTask.revision() || !selected.phase().equals(displayedTask.phase()))) {
            notice = "";
        }
        displayedTask = selected;
        syncControls(selected);

        graphics.text(font, title, OUTER_GAP, 8, 0xffffffff);
        String noticeText = font.plainSubstrByWidth(notice, width - 2 * OUTER_GAP);
        if (!noticeText.isEmpty()) {
            graphics.text(font, noticeText, OUTER_GAP, 46, noticeColor);
        }

        drawPanel(graphics, listX, listY, listWidth, contentBottom - listY);
        graphics.text(font, filter.label + " · " + visibleTasks.size(), listX + 6, listY + 6, 0xffd9d9d9);
        drawTaskList(graphics, mouseX, mouseY);

        drawPanel(graphics, detailX, detailY, detailWidth, contentBottom - detailY);
        drawDetail(graphics, selected);

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private void drawPanel(GuiGraphicsExtractor graphics, int x, int y, int width, int height) {
        graphics.fill(x, y, x + width, y + height, 0xd916191d);
        graphics.outline(x, y, width, height, 0xff7c858f);
    }

    private void drawTaskList(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        int viewTop = listY + 24;
        int viewBottom = contentBottom - 4;
        int viewWidth = listWidth - 10;
        if (visibleTasks.isEmpty()) {
            graphics.text(font, "无匹配任务", listX + 6, viewTop + 6, 0xff9b9b9b);
            listScroll = 0;
            return;
        }

        graphics.enableScissor(listX + 2, viewTop, listX + listWidth - 5, viewBottom);
        for (int index = 0; index < visibleTasks.size(); index++) {
            TaskView task = visibleTasks.get(index);
            int rowY = viewTop + index * LIST_ROW_HEIGHT - listScroll;
            if (rowY + LIST_ROW_HEIGHT < viewTop || rowY > viewBottom) continue;
            boolean hovered = mouseIn(mouseX, mouseY, listX, rowY, listWidth,
                    LIST_ROW_HEIGHT - 2);
            boolean selected = task.id().equals(selectedId);
            int statusColor = statusColor(task.phase());
            if (selected) {
                graphics.fill(listX + 2, rowY, listX + listWidth - 4,
                        rowY + LIST_ROW_HEIGHT - 2, 0xff344552);
            } else if (hovered) {
                graphics.fill(listX + 2, rowY, listX + listWidth - 4,
                        rowY + LIST_ROW_HEIGHT - 2, 0xff252d33);
            }
            graphics.fill(listX + 2, rowY + 3, listX + 4,
                    rowY + LIST_ROW_HEIGHT - 5, statusColor);

            String prompt = oneLine(task.prompt());
            if (font.width(prompt) > viewWidth - 8) prompt = font.plainSubstrByWidth(prompt, viewWidth - 8 - font.width("…")) + "…";
            graphics.text(font, prompt,
                    listX + 7, rowY + 4, selected ? 0xffffffff : 0xffe5e5e5);
            String phase = phaseLabel(task.phase()) + " · v" + Math.max(1, task.revision());
            graphics.text(font, font.plainSubstrByWidth(phase, viewWidth - 8),
                    listX + 7, rowY + 15, statusColor);

            int done = Math.max(0, task.total() - task.remaining() - task.skipped());
            int barWidth = Math.max(1, viewWidth - 8);
            graphics.fill(listX + 7, rowY + 30, listX + 7 + barWidth,
                    rowY + 32, 0xff1b1d20);
            if (task.total() > 0) {
                int filled = Math.min(barWidth, Math.round(barWidth * done / (float) task.total()));
                graphics.fill(listX + 7, rowY + 30, listX + 7 + filled,
                        rowY + 32, statusColor);
            }
        }
        graphics.disableScissor();

        int maximum = Math.max(0, visibleTasks.size() * LIST_ROW_HEIGHT - listViewportHeight);
        drawScrollbar(graphics, listX + listWidth - 5, viewTop, viewBottom,
                listScroll, maximum, listViewportHeight);
    }

    private void drawDetail(GuiGraphicsExtractor graphics, TaskView task) {
        if (task == null) {
            graphics.text(font, "暂无任务", detailX + 7, detailY + 7, 0xffaaaaaa);
            graphics.text(font, "聊天输入 /aibuild <需求>",
                    detailX + 7, detailY + 32, 0xff8f8f8f);
            detailContentHeight = 0;
            detailScroll = 0;
            return;
        }

        String id = task.id() == null ? "未知" : task.id().toString().substring(0, 8);
        graphics.text(font, "任务 #" + id + " · v" + Math.max(1, task.revision()),
                detailX + 7, detailY + 5, 0xffffffff);
        String status = phaseLabel(task.phase());
        int statusColor = statusColor(task.phase());
        graphics.text(font, status, detailX + detailWidth - 7 - font.width(status),
                detailY + 5, statusColor);

        List<TextLine> lines = buildDetail(task, detailBodyWidth);
        int lineHeight = font.lineHeight + 1;
        detailContentHeight = lines.size() * lineHeight;
        int viewport = Math.max(1, detailBodyBottom - detailBodyTop);
        detailScroll = clamp(detailScroll, 0, Math.max(0, detailContentHeight - viewport));

        graphics.enableScissor(detailBodyX, detailBodyTop, detailBodyX + detailBodyWidth,
                detailBodyBottom);
        int y = detailBodyTop - detailScroll;
        for (TextLine line : lines) {
            if (y + font.lineHeight >= detailBodyTop && y <= detailBodyBottom) {
                graphics.text(font, line.text(), detailBodyX, y, 0xffe6e6e6);
            }
            y += lineHeight;
        }
        graphics.disableScissor();

        drawScrollbar(graphics, detailX + detailWidth - 5, detailBodyTop, detailBodyBottom,
                detailScroll, Math.max(0, detailContentHeight - viewport), viewport);
    }

    private List<TextLine> buildDetail(TaskView task, int textWidth) {
        List<TextLine> lines = new ArrayList<>();

        int done = Math.max(0, task.total() - task.remaining() - task.skipped());
        String progress = String.format(Locale.ROOT, "总 %d · 完成 %d · 剩余 %d · 跳过 %d",
                task.total(), done, task.remaining(), task.skipped());
        String workers = join(task.workers(), "尚未分配工匠");

        boolean rework = task.phase().equals("await_rework") || task.phase().equals("reworking");
        if (rework) {
            section(lines, "验收报告与返工清单", task.report(), textWidth);
        }

        section(lines, "任务需求", task.prompt(), textWidth);
        String detail = task.total() > 0 ? task.summary() + "\n" + progress + "\n工匠：" + workers : task.summary();
        section(lines, "任务进度", detail, textWidth);
        if (!rework && !task.report().isBlank()) {
            String heading = task.phase().equals("await_correction") ? "工匠分工冲突" : "施工与验收记录";
            section(lines, heading, task.report(), textWidth);
        }

        String usage = String.format(Locale.ROOT, "API 调用 %d 次 · %,d Token", task.calls(), task.tokens());
        section(lines, "模型用量", usage, textWidth);

        List<String> history = safeList(task.history());
        if (history.isEmpty()) {
            section(lines, "任务记录", "暂无记录", textWidth);
        } else {
            addHeading(lines, "任务记录");
            for (int index = 0; index < history.size(); index++) {
                appendParagraph(lines, (index + 1) + ". " + text(history.get(index), ""),
                        textWidth, 8);
            }
        }
        return lines;
    }

    private void section(List<TextLine> lines, String heading, String body, int width) {
        if (!lines.isEmpty()) addBlank(lines);
        addHeading(lines, heading);
        appendParagraph(lines, body, width, 0);
    }

    private void appendParagraph(List<TextLine> lines, String value, int width, int indent) {
        String normalized = value == null ? "" : value.replace("\r", "");
        String[] paragraphs = normalized.split("\n", -1);
        for (String paragraph : paragraphs) {
            if (paragraph.isBlank()) {
                addBlank(lines);
                continue;
            }
            Component component = Component.literal(paragraph);
            for (FormattedCharSequence sequence : font.split(component, Math.max(20, width - indent))) {
                lines.add(new TextLine(sequence));
            }
        }
    }

    private void addHeading(List<TextLine> lines, String value) {
        lines.add(new TextLine(Component.literal(value).withStyle(Style.EMPTY.withBold(true))
                .getVisualOrderText()));
    }

    private void addBlank(List<TextLine> lines) {
        if (!lines.isEmpty()) {
            lines.add(new TextLine(FormattedCharSequence.forward("", Style.EMPTY)));
        }
    }

    private void drawScrollbar(GuiGraphicsExtractor graphics, int x, int top, int bottom,
                               int scroll, int maximum, int viewport) {
        if (maximum <= 0) return;
        int trackHeight = Math.max(1, bottom - top - 2);
        int thumbHeight = Math.max(12, trackHeight * viewport / (viewport + maximum));
        int travel = Math.max(0, trackHeight - thumbHeight);
        int thumbY = top + 1 + travel * scroll / maximum;
        graphics.fill(x, top + 1, x + 2, bottom - 1, 0xff25282c);
        graphics.fill(x, thumbY, x + 2, thumbY + thumbHeight, 0xffaab3bc);
    }

    private void setNotice(String message, int color) {
        notice = message;
        noticeColor = color;
    }

    private boolean matches(Filter filter, TaskView task) {
        String phase = phase(task);
        return switch (filter) {
            case ALL -> true;
            case ACTIVE -> isActive(phase) && !isPending(phase);
            case PENDING -> isPending(phase);
            case ENDED -> !isActive(phase);
        };
    }

    private static boolean isActive(String phase) {
        return switch (phase) {
            case "planning", "await_correction", "building", "await_review", "reviewing",
                    "await_rework", "reworking" -> true;
            default -> false;
        };
    }

    private static boolean isPending(String phase) {
        return phase.equals("await_review") || phase.equals("await_rework") || phase.equals("await_correction");
    }

    private static String phase(TaskView task) {
        return task == null || task.phase() == null ? "" : task.phase();
    }

    private static String phaseLabel(String phase) {
        return switch (phase == null ? "" : phase) {
            case "planning" -> "规划中";
            case "await_correction" -> "待纠错";
            case "building" -> "施工中";
            case "await_review" -> "待验收";
            case "reviewing" -> "验收中";
            case "await_rework" -> "待返工审批";
            case "reworking" -> "返工中";
            case "done" -> "已完成";
            case "cancelled" -> "已取消";
            case "failed" -> "已失败";
            default -> "未知状态";
        };
    }

    private static int statusColor(String phase) {
        return switch (phase == null ? "" : phase) {
            case "planning" -> 0xff8fc7ff;
            case "building", "reworking" -> 0xffffd36e;
            case "await_review" -> 0xffffc247;
            case "reviewing" -> 0xff8edff2;
            case "await_rework", "await_correction" -> 0xffff9f66;
            case "done" -> 0xff82d98d;
            case "failed" -> 0xffff8585;
            default -> 0xffa6a6a6;
        };
    }

    private static String filterDescription(Filter filter) {
        return switch (filter) {
            case ALL -> "显示最新到最旧的全部任务。";
            case ACTIVE -> "显示规划、施工、验收和返工中的任务。";
            case PENDING -> "显示等待玩家处理分工冲突、验收或返工的任务。";
            case ENDED -> "显示已完成、已取消和已失败的任务。";
        };
    }

    private static <T> List<T> safeList(List<T> value) {
        return value == null ? List.of() : value;
    }

    private static String join(List<String> values, String fallback) {
        List<String> safe = safeList(values);
        return safe.isEmpty() ? fallback : String.join("、", safe);
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    private static boolean mouseIn(double mouseX, double mouseY, int x, int y,
                                   int width, int height) {
        return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
