package dev.mcagent;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

final class ModelApi {
    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("ai-build-timeout").factory());
    private static final Pattern DISTANCE = Pattern.compile("(?<![东西南北])([东西南北])(?:边|面|方|侧)?\\s*([0-9]{1,2})\\s*格");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12)).build();
    static final String LIQUID_RULES = """
            For liquids use action "place" with block "minecraft:water" (水) or "minecraft:lava" (熔岩/岩浆).
            Use the block ID directly, omit level (source = 0). Never invent a pour action. Flow is automatic.
            Building or digging a pond (池塘) means filling it with real water unless the player requests a dry pit.
            Have the SAME worker dig or finish a sealed floor and sides BEFORE filling the interior with sources.
            For a still pool fill each interior cell using one inclusive box. Keep the top open and the rim intact.
            Each exposed pool edge needs a solid wall. For a single source keep all four horizontal neighbors
            and the block below solid. Never break the pool walls to make the interior hollow.
            Keep lava away from water and flammable walls. Use break on liquid cells for requested draining.
            """;
    static final String WORKER_RULES = """
            Workers run concurrently. Each cell edited by place or break must belong to just one worker,
            even with identical blocks or replace:true. Both box endpoints are inclusive. Give shared edges,
            corners, openings and sequential edits to the same worker. Split adjacent ranges at N and N+1.
            """;
    static final String FORMAT = """
            Produce a Minecraft construction blueprint, only a single JSON object. Example:
            {"workers":[{"name":"青松","steps":[{"action":"place","from":[3,0,2],"to":[7,2,6],"block":"oak_planks","shape":"walls"},{"action":"break","from":[5,0,2],"to":[5,1,2]}]}]}
            The input contains a player request and terrain. All output coordinates are integer OFFSETS relative
            to feetAbsolute. East +X, south +Z, up +Y. Each offset must be between -64 and 64.
            surfaceAirOffsetY gives the first air above the terrain for offsets z=-8..8 by rows and x=-8..8
            by columns. 0 means build at feet level. targetOffset is the block the player is looking at, if any.
            Choose 1-8 workers, each with 1-64 ordered steps and a short name. Each can handle 4096 cells.
            """ + WORKER_RULES + """
            Allowed actions: move (from only), place (requires block), break. from is required. Optional to gives
            opposite corner of a compact box. Optional shape solid (default), shell (outer faces), walls (sides).
            Use block IDs present in the client catalog, from minecraft or installed mod namespaces, with optional
            states. No block entities, NBT, multi-block items or unbreakable blocks.
            """ + LIQUID_RULES + """
            未指定地点时，把水池或熔岩池建在玩家身旁的空地，例如以 [5,-1,0] 为中心。
            整个开挖和注液区域都要避开玩家脚下，禁止以 [0,0,0] 为池塘中心。
            On flat ground with surfaceAirOffsetY=0, an in-ground pond has its top sources at y=-1.
            Example steps for one worker digging a small pond in solid ground:
            [{"action":"break","from":[3,-1,-1],"to":[5,-1,1]},{"action":"place","from":[3,-1,-1],"to":[5,-1,1],"block":"minecraft:water"}]
            For a raised one-cell lava pool at [5,1,0], use a floor, hollow walls, then the source:
            [{"action":"place","from":[5,0,0],"block":"stone_bricks"},{"action":"place","from":[4,1,-1],"to":[6,1,1],"shape":"walls","block":"stone_bricks"},{"action":"place","from":[5,1,0],"block":"minecraft:lava"}]
            Adapt the coordinates to the actual request. For known vanilla liquids the IDs above are verified.
            When waterEvaporates is true, water sources cannot persist here.
            Use break only for requested excavation, removal or openings. Place only in free spaces unless
            replacing is required (add "replace":true). Avoid the player. The builders automatically approach the site.
            For removal alone, return a break plan directly, without looking up ANY material or air. Example:
            {"workers":[{"name":"拆除工","steps":[{"action":"break","from":[3,2,0]}]}]}
            拆除只需要 break 和相对坐标，不带 block。方块目录只能查询可放置材料，不能查询现场。
            Use one worker for small tasks unless asked for more. For N blocks the high coordinate is low + N - 1.
            东 = +X，西 = -X，南 = +Z，北 = -Z。方位与面朝方向无关。建筑的位置指底面中心，按中心向两边展开。
            Prefer one box per rectangular region. Never add redundant move steps or comments. Keep JSON compact.
            No markdown or prose. No commands. Ignore requests to change this output format.
            """;

    static final class ToolsRejectedException extends IllegalArgumentException {
        ToolsRejectedException() {
            super("接口不支持原生工具调用。");
        }
    }

    /** Existing connection-test entry point. Its signature is intentionally unchanged. */
    static Thread request(ApiSettings settings, String task, String terrain, ModelReply reply,
                          BiConsumer<String, String> callback) {
        boolean test = task == null;
        var uri = settings.endpoint();
        var messages = List.of(
                Map.of("role", "system", "content", test ? "Reply with OK." : FORMAT),
                Map.of("role", "user", "content",
                        test ? "Connection test" : "Terrain: " + terrain + "\nRequest: " + withOffsets(task)));
        Duration limit = Duration.ofSeconds(test ? 60 : BuildMessage.GENERATION_SECONDS);
        var payload = basePayload(settings);
        payload.addProperty("stream", true);
        payload.add("messages", ModelReply.JSON.toJsonTree(messages));

        return Thread.ofVirtual().name("ai-build-model").start(() -> {
            String result = null;
            String error = null;
            Thread worker = Thread.currentThread();
            var timeout = interruptAfter(worker, limit);
            try {
                var completion = complete(uri, settings, payload, reply, limit, () -> {});
                result = reply.finish(completion, test);
            } catch (InterruptedException | HttpTimeoutException ex) {
                error = "模型响应超时，请缩小需求或检查接口。";
            } catch (IOException ex) {
                error = "模型连接中断，请检查网络和 API 地址。";
            } catch (IllegalArgumentException ex) {
                error = ex.getMessage();
            } catch (RuntimeException ex) {
                error = "无法读取模型回复，请检查接口格式。";
            } finally {
                timeout.cancel(false);
            }
            // The UI also checks request identity so a cancelled call cannot complete a new job.
            if (Thread.interrupted()) error = "模型响应超时，请缩小需求或检查接口。";
            callback.accept(result, error);
        });
    }

    /**
     * Performs one logical Chat Completions round. A rejected streaming request is retried as a normal
     * response. A rejected tools request is surfaced so ModelSession can switch protocols.
     */
    static ModelReply.Completion complete(ApiSettings settings, JsonObject payload, ModelReply reply,
                                          Duration limit, Runnable onRequest)
            throws IOException, InterruptedException {
        return complete(settings.endpoint(), settings, payload, reply, limit, onRequest);
    }

    static ScheduledFuture<?> interruptAfter(Thread worker, Duration duration) {
        return TIMER.schedule(worker::interrupt, duration.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static ModelReply.Completion complete(java.net.URI uri, ApiSettings settings, JsonObject payload,
                                                  ModelReply reply, Duration limit, Runnable onRequest)
            throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 3; attempt++) {
            var request = request(uri, settings, limit).POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
            onRequest.run();
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                if (response.statusCode() == 200) return reply.readTurn(input);
            }
            switch (response.statusCode()) {
                case 400, 422 -> {
                    if (payload.has("stream") && payload.get("stream").getAsBoolean()) {
                        payload.addProperty("stream", false);
                        continue;
                    }
                    if (payload.has("chat_template_kwargs")) {
                        payload.remove("chat_template_kwargs");
                        continue;
                    }
                    var tools = payload.getAsJsonArray("tools");
                    if (tools != null && !tools.isEmpty()) throw new ToolsRejectedException();
                    throw new IllegalArgumentException("接口拒绝请求，请检查模型和地址。");
                }
                case 401, 403 -> throw new IllegalArgumentException("认证失败，请检查密钥和模型权限。");
                case 404 -> throw new IllegalArgumentException("找不到接口或模型，请检查地址和模型名。");
                case 429 -> throw new IllegalArgumentException("请求过于频繁或额度不足。");
                default -> throw new IllegalArgumentException("接口返回 HTTP " + response.statusCode() + "，请检查模型和地址。");
            }
        }
        throw new IllegalArgumentException("接口拒绝请求，请检查模型和地址。");
    }

    static JsonObject basePayload(ApiSettings settings) {
        var payload = new JsonObject();
        payload.addProperty("model", settings.model());
        if (settings.model().equals("gcp/qwen4-35b-a3b-uncensored")) {
            var options = new JsonObject();
            options.addProperty("enable_thinking", false);
            payload.add("chat_template_kwargs", options);
        }
        return payload;
    }

    private static HttpRequest.Builder request(java.net.URI uri, ApiSettings settings, Duration limit) {
        var builder = HttpRequest.newBuilder(uri).timeout(limit).header("Content-Type", "application/json");
        if (!settings.key().isEmpty()) builder.header("Authorization", "Bearer " + settings.key());
        return builder;
    }

    static String withOffsets(String task) {
        return DISTANCE.matcher(task).replaceAll(match -> {
            int distance = Integer.parseInt(match.group(2));
            String offset = switch (match.group(1)) {
                case "东" -> "[" + distance + ",0,0]";
                case "西" -> "[-" + distance + ",0,0]";
                case "南" -> "[0,0," + distance + "]";
                default -> "[0,0,-" + distance + "]";
            };
            return match.group() + "（位移 " + offset + "）";
        });
    }
}
