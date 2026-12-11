package dev.mcagent;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/** All mutations run on the game thread, including completions from the model. */
final class ClientTask {
    private record State(String phase, int revision, String summary, String report,
                         List<String> workers, int total, int remaining, int skipped) {}

    private static final Gson JSON = new Gson();
    private static final int MAX_CONFLICT_CORRECTIONS = 2;
    private static final Set<String> PHASES = Set.of("building", "await_review", "reviewing",
            "await_rework", "reworking", "done", "cancelled", "failed");

    final UUID id = UUID.randomUUID();
    final String prompt;
    private ApiSettings settings;
    private ModelSession session;
    private Thread generation;
    private ModelReply reply;
    private String phase = "planning";
    private String summary = "正在获取施工位置…";
    private int revision;
    private String report = "";
    private List<String> workers = List.of();
    private int total;
    private int remaining;
    private int skipped;
    private int calls;
    private int tokens;
    private List<String> history = List.of();
    private int approvedReview = -1;
    private String feedback = "";
    private boolean submitted;
    private boolean generalCorrectionUsed;
    private int conflictCorrections;

    ClientTask(String prompt, ApiSettings settings) {
        this.prompt = prompt;
        this.settings = settings;
    }

    boolean finished() {
        return phase.equals("done") || phase.equals("cancelled") || phase.equals("failed");
    }

    boolean pending() {
        return phase.equals("await_correction") || awaitingApproval();
    }

    boolean awaitingApproval() {
        return phase.equals("await_review") || phase.equals("await_rework");
    }

    String progress() {
        return reply == null ? summary : reply.progress();
    }

    boolean generating() {
        return reply != null;
    }

    TaskView view() {
        return new TaskView(id, prompt, phase, revision, progress(), report, workers, total, remaining, skipped,
                session == null ? calls : session.calls(), session == null ? tokens : session.tokens(),
                session == null ? history : session.history());
    }

    void send(String action, String data) {
        ClientPacketDistributor.sendToServer(new BuildMessage(action, id, data));
    }

    void decide(TaskView shown, String action, String text) {
        if (finished() || !id.equals(shown.id()) || !phase.equals(shown.phase()) || revision != shown.revision()) return;
        switch (action) {
            case "cancel" -> {
                send("cancel", "");
                end("cancelled", "已取消任务，已完成的施工保留。");
                return;
            }
            case "correct" -> {
                if (!phase.equals("await_correction")) return;
                correctOverlap(report);
                return;
            }
            case "review" -> {
                if (!phase.equals("await_review") || approvedReview >= 0) return;
                approvedReview = revision;
            }
            case "rework" -> {
                if (!phase.equals("await_rework")) return;
            }
            case "revise" -> {
                if (!phase.equals("await_rework") || text.isBlank()) return;
                feedback = text.strip();
            }
            case "finish" -> {
                if (!awaitingApproval()) return;
            }
            default -> { return; }
        }
        send(action, Integer.toString(revision));
    }

    void start(String terrain, BlockCatalog catalog) {
        if (session != null || !phase.equals("planning")) return;
        session = new ModelSession(settings, prompt, terrain, catalog);
        settings = null;
        generate("", null);
    }

    void receive(BuildMessage message) {
        switch (message.action()) {
            case "state" -> update(JSON.fromJson(message.data(), State.class));
            case "inspect" -> {
                // A server packet alone must never trigger a billable review.
                if (approvedReview != revision || reply != null || session == null ||
                        !(phase.equals("await_review") || phase.equals("reviewing"))) return;
                var inspection = JsonParser.parseString(message.data()).getAsJsonObject();
                if (inspection.get("revision").getAsInt() != approvedReview) return;
                approvedReview = -1;
                generate("", message.data());
            }
            case "invalid" -> {
                if (!submitted || !phase.equals("planning")) return;
                submitted = false;
                handleRejection(message.data());
            }
            case "end" -> end("failed", message.data().isBlank() ? "任务已终止。" : message.data());
        }
    }

    private void handleRejection(String reason) {
        if (reason.startsWith(BuildMessage.WORKER_OVERLAP)) {
            reason = reason.substring(BuildMessage.WORKER_OVERLAP.length());
        } else if (!reason.startsWith("多个工匠同时操作相对位置 ")) {
            if (generalCorrectionUsed) {
                fail(reason);
                return;
            }
            generalCorrectionUsed = true;
            BuildClient.notice(this, "施工方案未通过校验，正在让模型修正。");
            generate(reason + "\n请核对方块目录、材料和施工范围。", null);
            return;
        }

        if (conflictCorrections < MAX_CONFLICT_CORRECTIONS) {
            conflictCorrections++;
            BuildClient.notice(this, "工匠分工有重叠，已退回模型修正（"
                    + conflictCorrections + "/" + MAX_CONFLICT_CORRECTIONS + "）。");
            correctOverlap(reason);
            return;
        }
        phase = "await_correction";
        report = reason;
        summary = "分工仍有冲突。点「退回给模型」再修正一次。";
        BuildClient.notice(this, summary);
    }

    private void correctOverlap(String reason) {
        phase = "planning";
        report = "";
        String strategy = conflictCorrections == 1
                ? "例如两名工匠上下分层，下层到 y=4 结束，上层应从 y=5 开始。"
                : "上次修正后仍有冲突，请重新分工。未指定人数时优先合并为一名工匠。指定人数时按互不相交的楼层或区域分工。";
        generate("工匠分工冲突，上一版未施工。\n" + reason + "\n" + strategy + """

                from 和 to 两端都包含在范围内。请逐一检查所有工匠的 place 和 break 范围，包括边、角和楼层交界。
                相同材料或 replace:true 也不能让不同工匠修改同一格。保留原任务的建筑、材料和玩家指定的人数。
                """, null);
    }

    private void generate(String correction, String inspection) {
        var request = new ModelReply();
        reply = request;
        int version = revision;
        BiConsumer<String, String> callback = (plan, error) -> Minecraft.getInstance().execute(() -> {
            if (reply != request || revision != version) return;
            reply = null;
            generation = null;
            deliver(inspection != null, plan, error);
        });
        generation = inspection == null ? session.build(request, correction, callback)
                : session.review(request, inspection, feedback, callback);
    }

    private void deliver(boolean review, String plan, String error) {
        if (error == null && review) {
            try {
                var result = JsonParser.parseString(plan).getAsJsonObject();
                result.addProperty("revision", revision);
                plan = result.toString();
            } catch (RuntimeException ex) {
                error = "模型返回的验收报告格式无效。";
            }
        }
        if (error == null && (plan == null || plan.length() > BuildMessage.MAX_LENGTH)) {
            error = "模型回复过长或为空，请简化需求。";
        }
        if (error != null) {
            if (review) {
                BuildClient.notice(this, error);
                send("review_fail", Integer.toString(revision));
            } else {
                fail(error);
            }
            return;
        }
        submitted = true;
        summary = review ? "正在校验验收报告…" : "正在校验施工方案…";
        send(review ? "report" : "plan", plan);
    }

    private void update(State state) {
        if (!PHASES.contains(state.phase()) || state.revision() < revision) return;
        boolean changed = !phase.equals(state.phase()) || state.revision() != revision;
        if (revision != state.revision() || !state.phase().equals("reviewing")) {
            approvedReview = -1;
            stopGeneration();
        }
        revision = state.revision();
        if (state.workers() != null) workers = List.copyOf(state.workers());
        total = state.total();
        remaining = state.remaining();
        skipped = state.skipped();
        report = state.report() == null ? "" : state.report();
        summary = state.summary() == null ? "" : state.summary();
        phase = state.phase();
        if (finished()) end(phase, summary);
        else if (changed) BuildClient.notice(this, summary);
    }

    void fail(String reason) {
        send("abort", "");
        end("failed", reason);
    }

    private void end(String result, String reason) {
        phase = result;
        summary = reason;
        stopGeneration();
        settings = null;
        if (session != null) {
            calls = session.calls();
            tokens = session.tokens();
            history = session.history();
            session = null;
        }
        BuildClient.notice(this, reason);
    }

    void stopGeneration() {
        if (generation != null) generation.interrupt();
        generation = null;
        reply = null;
    }
}
