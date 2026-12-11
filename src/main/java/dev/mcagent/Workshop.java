package dev.mcagent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

// Accessed only on the logical server thread. Jobs are isolated by player, task id, phase and revision.
final class Workshop {
    private static final int MAX_JOBS_PER_PLAYER = 8;
    private static final int PLAN_TIMEOUT_TICKS = BuildMessage.GENERATION_SECONDS * 20;
    private static final int REVIEW_TIMEOUT_TICKS = BuildMessage.GENERATION_SECONDS * 20;
    private static final int MAX_REPORT_CHARS = 10000;
    private static final Gson JSON = new GsonBuilder()
            .disableHtmlEscaping()
            .setStrictness(Strictness.STRICT)
            .create();

    private enum Phase {
        BUILDING,
        AWAIT_REVIEW,
        REVIEWING,
        AWAIT_REWORK,
        REWORKING,
        DONE,
        CANCELLED,
        FAILED;

        String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final class Job {
        final UUID id;
        final UUID playerId;
        final ServerLevel level;
        final BlockPos origin;
        final boolean pool;
        ServerPlayer owner;
        Phase phase = Phase.BUILDING;
        int revision = 1;
        Blueprint blueprint;
        Site originalBounds;
        List<Builder> crew = new ArrayList<>();
        Map<BlockPos, BuildPlan.Material> expected = Map.of();
        List<String> workers = List.of();
        int total;
        int skipped;
        int added;
        int replaced;
        int removed;
        List<String> errors = new ArrayList<>();
        String summary = "正在生成施工方案…";
        String report = "";
        String previousRejection = "";
        long planDeadline;
        long reviewDeadline;
        long lastStateTick;
        BuildPlan pendingRework;
        Map<BlockPos, BuildPlan.Material> pendingExpected = Map.of();

        Job(UUID id, ServerPlayer owner, boolean pool) {
            this.id = id;
            this.pool = pool;
            this.playerId = owner.getUUID();
            this.owner = owner;
            this.level = owner.level();
            this.origin = owner.blockPosition();
            planDeadline = level.getGameTime() + PLAN_TIMEOUT_TICKS;
        }

        BuildPlan prepare(Blueprint blueprint, Site restriction) {
            var plan = BuildPlan.prepare(level, origin, blueprint, restriction);
            if (pool) plan.checkPool(level, origin);
            return plan;
        }

        int remaining() {
            return crew.stream().mapToInt(Builder::remaining).sum();
        }

        int currentSkipped() {
            return skipped + crew.stream().mapToInt(Builder::skipped).sum();
        }

        boolean active() {
            return !crew.isEmpty() && (phase == Phase.BUILDING || phase == Phase.REWORKING);
        }

        void discard() {
            crew.forEach(Builder::discard);
            crew.clear();
            pendingRework = null;
            pendingExpected = Map.of();
        }
    }

    private final MinecraftServer server;
    private final Map<UUID, LinkedHashMap<UUID, Job>> jobs = new HashMap<>();
    private boolean paused;

    Workshop(MinecraftServer server) {
        this.server = server;
    }

    private boolean allowed(ServerPlayer player) {
        return server.isSingleplayerOwner(player.nameAndId())
                || Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(player.createCommandSourceStack());
    }

    private static void tell(ServerPlayer player, String message) {
        player.sendSystemMessage(Component.literal("[AI 建造] " + message));
    }

    private LinkedHashMap<UUID, Job> owned(ServerPlayer player) {
        return jobs.computeIfAbsent(player.getUUID(), ignored -> new LinkedHashMap<>());
    }

    private Job find(ServerPlayer player, UUID id) {
        var owned = jobs.get(player.getUUID());
        return owned == null ? null : owned.get(id);
    }

    private List<Job> jobsOf(UUID playerId) {
        var owned = jobs.get(playerId);
        return owned == null ? List.of() : new ArrayList<>(owned.values());
    }

    private void put(Job job) {
        jobs.computeIfAbsent(job.playerId, ignored -> new LinkedHashMap<>()).put(job.id, job);
    }

    private void remove(Job job) {
        job.discard();
        var owned = jobs.get(job.playerId);
        if (owned == null) return;
        owned.remove(job.id);
        if (owned.isEmpty()) jobs.remove(job.playerId);
    }

    private boolean hasActiveJob(UUID playerId) {
        return jobsOf(playerId).stream().anyMatch(Job::active);
    }

    private void sendState(Job job) {
        var data = new JsonObject();
        data.addProperty("phase", job.phase.wireName());
        data.addProperty("revision", job.revision);
        data.addProperty("summary", cut(job.summary, 2000));
        if (!job.report.isBlank()) data.addProperty("report", cut(job.report, 12000));
        if (!job.crew.isEmpty()) job.workers = job.crew.stream().map(Builder::progress).toList();
        data.add("workers", JSON.toJsonTree(job.workers));
        data.addProperty("total", job.total);
        data.addProperty("remaining", job.active() ? job.remaining() : 0);
        data.addProperty("skipped", job.currentSkipped());
        job.lastStateTick = job.level.getGameTime();
        PacketDistributor.sendToPlayer(job.owner, new BuildMessage("state", job.id, JSON.toJson(data)));
    }

    private void sendInvalid(Job job, String error) {
        PacketDistributor.sendToPlayer(job.owner, new BuildMessage("invalid", job.id, cut(error, 16000)));
    }

    private void reject(ServerPlayer player, UUID id, String reason) {
        PacketDistributor.sendToPlayer(player, new BuildMessage("end", id, cut(reason, 16000)));
    }

    private void terminate(Job job, Phase phase, String summary, String report) {
        job.phase = phase;
        job.summary = summary;
        job.report = report == null ? "" : cut(report, MAX_REPORT_CHARS);
        remove(job);
        sendState(job);
    }

    private void fail(Job job, String reason) {
        terminate(job, Phase.FAILED, reason, reason);
    }

    void handle(ServerPlayer player, BuildMessage message) {
        var stale = jobsOf(player.getUUID()).stream().filter(job -> job.owner != player).toList();
        stale.forEach(this::remove);
        String action = message.action();
        if (action.equals("cancel") || action.equals("abort")) {
            var job = find(player, message.id());
            if (job != null) {
                terminate(job, Phase.CANCELLED, "已取消施工。", "");
                startPending(player.getUUID());
            }
            return;
        }
        if (!allowed(player)) {
            String reason = "仅限单人房主或拥有游戏管理员权限的玩家。";
            if (action.equals("begin")) reject(player, message.id(), reason);
            else tell(player, reason);
            return;
        }

        switch (action) {
            case "status" -> status(player, message);
            case "stop" -> stop(player);
            case "resume" -> resume(player);
            case "begin" -> begin(player, message);
            case "plan" -> plan(player, message);
            case "review" -> review(player, message);
            case "report" -> report(player, message);
            case "rework" -> rework(player, message);
            case "revise" -> revise(player, message);
            case "review_fail" -> reviewFail(player, message);
            case "finish" -> finish(player, message);
            default -> reject(player, message.id(), "未知操作 " + action + "。");
        }
    }

    private void status(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job != null) {
            sendState(job);
            return;
        }
        int count = jobsOf(player.getUUID()).size();
        tell(player, paused ? "已停工。" : count == 0 ? "当前没有任务。" : "当前有 " + count + " 项任务。");
    }

    private void stop(ServerPlayer player) {
        paused = true;
        for (var playerId : new ArrayList<>(jobs.keySet())) {
            for (var job : jobsOf(playerId)) {
                terminate(job, Phase.CANCELLED, "管理员已全局停工，任务取消。", "");
            }
        }
        jobs.clear();
        tell(player, "已停止所有施工，使用 /aibuild resume 恢复。");
    }

    private void resume(ServerPlayer player) {
        paused = false;
        tell(player, "已恢复施工。");
    }

    private void begin(ServerPlayer player, BuildMessage message) {
        if (paused) {
            reject(player, message.id(), "已全局停工，请先恢复施工。");
            return;
        }
        var owned = owned(player);
        if (owned.containsKey(message.id())) return;
        if (owned.size() >= MAX_JOBS_PER_PLAYER) {
            reject(player, message.id(), "待处理任务已达 8 项，请先完成、返工或取消一项。");
            return;
        }
        var job = new Job(message.id(), player, message.data().equals("pool"));
        put(job);
        PacketDistributor.sendToPlayer(player, new BuildMessage("ready", job.id, Site.describe(player)));
    }

    private void plan(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || job.phase != Phase.BUILDING || job.blueprint != null) return;
        try {
            var blueprint = Blueprint.parse(message.data());
            var prepared = job.prepare(blueprint, null);
            job.blueprint = blueprint;
            job.planDeadline = 0;
            if (hasActiveJob(job.playerId)) {
                job.summary = "方案已校验，等待当前工匠完成后再施工。";
                sendState(job);
                return;
            }
            startInitial(job, prepared);
        } catch (BuildPlan.WorkerConflict ex) {
            // The client can wait for the player to send the rejected plan back for correction.
            job.planDeadline = 0;
            job.summary = "工匠分工有冲突，等待修正方案。";
            sendInvalid(job, BuildMessage.WORKER_OVERLAP + ex.getMessage());
        } catch (IllegalArgumentException ex) {
            job.blueprint = null;
            job.planDeadline = job.level.getGameTime() + PLAN_TIMEOUT_TICKS;
            job.summary = "施工方案未通过校验，等待自动纠错。";
            sendInvalid(job, ex.getMessage());
        } catch (RuntimeException ex) {
            McAgent.LOG.warn("Failed to prepare build plan", ex);
            job.blueprint = null;
            job.planDeadline = job.level.getGameTime() + PLAN_TIMEOUT_TICKS;
            sendInvalid(job, "无法加载施工方案。建议缩小范围并重试。");
        }
    }

    private void startInitial(Job job, BuildPlan plan) {
        job.originalBounds = plan.bounds();
        job.expected = plan.changes();
        job.total = plan.totalSteps();
        beginCrew(job, plan);
        job.phase = Phase.BUILDING;
        job.summary = progressSummary(job, false);
        sendState(job);
    }

    private void beginCrew(Job job, BuildPlan plan) {
        int currentBuilders = jobs.values().stream()
                .flatMap(playerJobs -> playerJobs.values().stream())
                .mapToInt(active -> active.crew.size())
                .sum();
        if (currentBuilders + plan.workers().size() > 8) {
            throw new IllegalArgumentException("全服施工角色已达 8 名上限。建议等待其它施工结束或减少工匠。");
        }
        var created = new ArrayList<Builder>();
        try {
            for (var worker : plan.workers()) {
                var builder = new Builder(job.level, worker.name(), job.origin, worker.steps(),
                        job.pool ? plan.changes() : Map.of());
                if (!job.level.addFreshEntity(builder)) {
                    throw new IllegalArgumentException("无法生成施工角色。建议减少工匠数量或稍后重试。");
                }
                created.add(builder);
            }
            job.crew = created;
        } catch (RuntimeException ex) {
            created.forEach(Builder::discard);
            throw ex;
        }
    }

    private void startPending(UUID playerId) {
        if (paused || hasActiveJob(playerId)) return;
        var current = server.getPlayerList().getPlayer(playerId);
        if (current == null || !allowed(current)) return;
        for (var job : jobsOf(playerId)) {
            if (job.phase != Phase.BUILDING || job.blueprint == null || !job.crew.isEmpty()) continue;
            try {
                var plan = job.prepare(job.blueprint, null);
                startInitial(job, plan);
            } catch (IllegalArgumentException ex) {
                job.blueprint = null;
                job.planDeadline = job.level.getGameTime() + PLAN_TIMEOUT_TICKS;
                fail(job, "排队期间施工条件已变化。" + ex.getMessage());
            } catch (RuntimeException ex) {
                McAgent.LOG.warn("Failed to start queued build", ex);
                fail(job, "启动排队施工失败。");
            }
            return;
        }
    }

    private void review(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || job.phase != Phase.AWAIT_REVIEW) return;
        Integer revision = decimalRevision(message.data());
        if (revision == null || revision != job.revision) return;

        job.phase = Phase.REVIEWING;
        job.reviewDeadline = job.level.getGameTime() + REVIEW_TIMEOUT_TICKS;
        job.summary = "正在生成实际方块验收数据…";
        sendState(job);
        try {
            String inspection = Inspection.inspect(job.level, job.origin, job.expected,
                    job.revision, job.currentSkipped(), job.errors, job.previousRejection);
            PacketDistributor.sendToPlayer(player, new BuildMessage("inspect", job.id, inspection));
        } catch (RuntimeException ex) {
            McAgent.LOG.warn("Failed to inspect build", ex);
            returnToReview(job, "读取实际方块失败，已退回验收。", "建议缩小施工范围并重新批准验收。");
        }
    }

    private void report(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || job.phase != Phase.REVIEWING) return;
        ReviewReport review;
        try {
            review = parseReport(message.data());
        } catch (IllegalArgumentException ex) {
            returnToReview(job, "验收报告无效，已退回验收。", ex.getMessage());
            return;
        }
        if (review.revision() != job.revision) return;

        if (review.reworkPlan() == null) {
            terminate(job, Phase.DONE, "验收通过，施工已完成。",
                    join(job.report, review.report()));
            startPending(job.playerId);
            return;
        }

        try {
            var restriction = job.originalBounds.expanded(8);
            var rework = job.prepare(review.reworkPlan(), restriction);
            job.report = reworkDescription(review, rework);
            job.previousRejection = "";
            job.pendingRework = rework;
            job.pendingExpected = rework.expectedFinal(job.expected);
            job.phase = Phase.AWAIT_REWORK;
            job.reviewDeadline = 0;
            job.revision++;
            job.summary = "验收模型建议返工，等待玩家批准。";
            sendState(job);
        } catch (IllegalArgumentException ex) {
            job.previousRejection = cut(ex.getMessage(), ex instanceof BuildPlan.WorkerConflict ? 2048 : 512);
            McAgent.LOG.info("Rejected rework for task {} revision {}: {}", job.id, job.revision, job.previousRejection);
            if (ex instanceof BuildPlan.WorkerConflict) {
                returnToReview(job, "返工分工有冲突。再次批准验收时会把冲突详情发给模型。", job.previousRejection);
            } else {
                returnToReview(job, "返工方案被退回。" + job.previousRejection + " 再次批准验收时会把原因发给模型。", "");
            }
        } catch (RuntimeException ex) {
            McAgent.LOG.warn("Failed to validate rework", ex);
            returnToReview(job, "返工方案读取失败，已退回验收。", "建议重新批准验收并缩小返工范围。");
        }
    }

    private void rework(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || job.phase != Phase.AWAIT_REWORK || job.pendingRework == null) return;
        Integer revision = decimalRevision(message.data());
        if (revision == null || revision != job.revision) return;
        try {
            if (hasActiveJob(job.playerId)) {
                job.summary = "工匠正在执行其他任务，请在施工结束后再批准返工。";
                sendState(job);
                return;
            }
            job.phase = Phase.REWORKING;
            job.reviewDeadline = 0;
            job.total = job.pendingRework.totalSteps();
            job.skipped = 0;
            job.errors.clear();
            job.summary = "正在按玩家批准的返工清单修改…";
            beginCrew(job, job.pendingRework);
            sendState(job);
        } catch (RuntimeException ex) {
            McAgent.LOG.warn("Failed to start approved rework", ex);
            fail(job, "无法启动已批准的返工。");
        }
    }

    private void revise(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || job.phase != Phase.AWAIT_REWORK) return;
        Integer revision = decimalRevision(message.data());
        if (revision == null || revision != job.revision) return;
        job.report = countsText(job.added, job.replaced, job.removed, job.currentSkipped());
        returnToReview(job, "已废弃返工建议，请重新批准验收。",
                "返工方案已废弃。可批准新的验收，让模型结合修改意见重新检查。");
    }

    private void reviewFail(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || job.phase != Phase.REVIEWING) return;
        Integer revision = decimalRevision(message.data());
        if (revision == null || revision != job.revision) return;
        returnToReview(job, "验收请求失败，请重新批准验收。", "本次验收未完成。");
    }

    private void finish(ServerPlayer player, BuildMessage message) {
        var job = find(player, message.id());
        if (job == null || (job.phase != Phase.AWAIT_REVIEW && job.phase != Phase.AWAIT_REWORK)) return;
        Integer revision = decimalRevision(message.data());
        if (revision == null || revision != job.revision) return;
        String result = job.phase == Phase.AWAIT_REWORK
                ? "玩家拒绝返工，任务直接完工。"
                : "玩家直接批准完工。";
        terminate(job, Phase.DONE, result,
                join(job.report, countsText(job.added, job.replaced, job.removed, job.currentSkipped())));
        startPending(job.playerId);
    }

    private void returnToReview(Job job, String summary, String report) {
        job.crew.forEach(Builder::discard);
        job.crew.clear();
        job.pendingRework = null;
        job.pendingExpected = Map.of();
        job.phase = Phase.AWAIT_REVIEW;
        job.revision++;
        job.reviewDeadline = 0;
        job.summary = summary;
        job.report = join(job.report, report);
        sendState(job);
    }

    private static ReviewReport parseReport(String data) {
        JsonElement root;
        try {
            root = JsonParser.parseString(data);
        } catch (JsonParseException | IllegalStateException ex) {
            throw new IllegalArgumentException("验收报告不是合法 JSON。建议检查 revision、report 和 workers。");
        }
        if (!root.isJsonObject()) {
            throw new IllegalArgumentException("验收报告必须是 JSON 对象。建议检查 revision、report 和 workers。");
        }
        var object = root.getAsJsonObject();
        var revisionValue = object.get("revision");
        if (revisionValue == null || !revisionValue.isJsonPrimitive()
                || !revisionValue.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("验收报告缺少数字 revision。建议回传当前验收版本。");
        }
        int revision;
        try {
            revision = revisionValue.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new IllegalArgumentException("验收报告 revision 不是整数。建议回传十进制整数版本。");
        }
        var reportValue = object.get("report");
        if (reportValue == null || !reportValue.isJsonPrimitive() || !reportValue.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("验收报告缺少可读 report。建议填写中文验收结果与返工说明。");
        }
        String report = reportValue.getAsString();
        if (report.length() > MAX_REPORT_CHARS) {
            throw new IllegalArgumentException("验收报告过长。建议压缩为不超过 " + MAX_REPORT_CHARS + " 字的清单。");
        }
        var workersValue = object.get("workers");
        if (workersValue == null || !workersValue.isJsonArray()) {
            throw new IllegalArgumentException("验收报告缺少 workers 数组。空数组表示无需返工。");
        }
        JsonArray workers = workersValue.getAsJsonArray();
        Blueprint rework = workers.isEmpty() ? null : new Blueprint(Blueprint.parseWorkers(workers));
        return new ReviewReport(revision, report, rework);
    }

    private record ReviewReport(int revision, String report, Blueprint reworkPlan) {}

    private static Integer decimalRevision(String value) {
        if (value == null || value.isEmpty() || value.length() > 10
                || !value.chars().allMatch(Character::isDigit)) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String progressSummary(Job job, boolean rework) {
        int remaining = job.remaining();
        int skippedNow = job.currentSkipped();
        String action = rework ? "返工" : "施工";
        return action + "进度 " + Math.max(0, job.total - remaining) + "/" + job.total
                + "，剩余 " + remaining + (skippedNow > 0 ? "，已跳过 " + skippedNow : "");
    }

    private static String reworkDescription(ReviewReport review, BuildPlan plan) {
        var counts = plan.counts();
        String detail = review.report().strip() + "\n\n新增 " + counts.added() + " · 替换 " + counts.replaced()
                + " · 拆除 " + counts.removed() + "（相对施工起点）\n"
                + String.join("\n", review.reworkPlan().describe());
        if (cut(detail, MAX_REPORT_CHARS).length() != detail.length()) {
            throw new IllegalArgumentException("返工清单过长，无法完整展示。请缩小返工范围。");
        }
        return detail;
    }
    private static String countsText(int added, int replaced, int removed, int skipped) {
        return "施工统计：新增 " + added + "，替换 " + replaced + "，拆除 " + removed + "，跳过 " + skipped + "。";
    }

    private static String join(String first, String second) {
        if (first == null || first.isBlank()) return second == null ? "" : second;
        if (second == null || second.isBlank()) return first;
        return cut(first.strip() + "\n" + second.strip(), MAX_REPORT_CHARS);
    }

    private static String cut(String value, int maxUtf8Bytes) {
        if (value == null) return "";
        int bytes = 0;
        int index = 0;
        while (index < value.length()) {
            int codePoint = value.codePointAt(index);
            int width = codePoint <= 0x7F ? 1 : codePoint <= 0x7FF ? 2 : codePoint <= 0xFFFF ? 3 : 4;
            if (bytes + width > maxUtf8Bytes) break;
            bytes += width;
            index += Character.charCount(codePoint);
        }
        return index == value.length() ? value : value.substring(0, index);
    }

    void tick() {
        for (var playerId : new ArrayList<>(jobs.keySet())) {
            var current = server.getPlayerList().getPlayer(playerId);
            if (current == null) {
                jobsOf(playerId).forEach(this::remove);
                continue;
            }
            var stale = jobsOf(playerId).stream().filter(job -> job.owner != current).toList();
            if (!stale.isEmpty()) {
                stale.forEach(this::remove);
                continue;
            }
            if (!allowed(current)) {
                for (var job : jobsOf(playerId)) fail(job, "权限已变化，任务停止。");
                continue;
            }

            for (var job : jobsOf(playerId)) {
                if (current.level() != job.level) {
                    fail(job, "玩家已切换维度，任务停止。");
                    continue;
                }
                long now = job.level.getGameTime();
                if (job.phase == Phase.BUILDING && job.blueprint == null
                        && job.planDeadline > 0 && now >= job.planDeadline) {
                    fail(job, "等待施工方案超时，任务已清理。");
                    continue;
                }
                if (job.phase == Phase.REVIEWING && now >= job.reviewDeadline) {
                    returnToReview(job, "验收模型响应超时，已退回验收。",
                            "验收超时结束；可重新批准验收，等待期间不会自动通过。");
                    continue;
                }
                if (!job.active()) continue;
                if (paused) continue;
                if (job.crew.stream().anyMatch(builder -> builder.isRemoved() || !builder.isAlive())) {
                    fail(job, "工匠角色丢失或区块卸载，任务已停止。");
                    continue;
                }

                // The level broadcasts the last block updates on the tick after our edits.
                if (job.remaining() == 0) {
                    completeActive(job);
                    continue;
                }
                job.crew.forEach(Builder::work);
                if (now >= job.lastStateTick + 20) {
                    job.summary = progressSummary(job, job.phase == Phase.REWORKING);
                    sendState(job);
                }
            }
            startPending(playerId);
        }
    }

    private void completeActive(Job job) {
        boolean rework = job.phase == Phase.REWORKING;
        job.skipped += job.crew.stream().mapToInt(Builder::skipped).sum();
        job.workers = job.crew.stream().map(Builder::progress).toList();
        for (var builder : job.crew) {
            var counts = builder.counts();
            job.added += counts.added();
            job.replaced += counts.replaced();
            job.removed += counts.removed();
            for (var error : builder.errors()) {
                if (job.errors.size() < 32) job.errors.add(error);
            }
        }
        job.crew.forEach(Builder::discard);
        job.crew.clear();

        if (rework) {
            job.expected = job.pendingExpected;
            job.pendingRework = null;
            job.pendingExpected = Map.of();
            job.revision++;
        }
        job.phase = Phase.AWAIT_REVIEW;
        job.summary = (rework ? "返工" : "首次施工") + "完成，等待玩家批准验收。";
        job.report = countsText(job.added, job.replaced, job.removed, job.skipped);
        if (!job.errors.isEmpty()) job.report += "\n跳过原因：" + job.errors.getFirst();
        sendState(job);
    }

    void close() {
        for (var playerJobs : jobs.values()) {
            for (var job : playerJobs.values()) job.discard();
        }
        jobs.clear();
    }
}
