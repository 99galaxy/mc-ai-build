package dev.mcagent;

import com.google.gson.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** One cumulative progress indicator and the parsed result of a Chat Completions round. */
final class ModelReply {
    static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    static final int MAX_TEXT = 512 * 1024;
    private static final int MAX_TOOL_CALLS = 16;

    record ToolCall(String id, String name, String arguments) {}
    record Completion(String content, List<ToolCall> toolCalls, int tokens) {}

    private final long started = System.nanoTime();
    private volatile int received;
    private volatile int thinking;
    private volatile int written;
    private volatile int toolParts;

    String progress() {
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);
        String state = "等待模型响应";
        if (received > 0) state = "已连接，等待正文";
        if (thinking > 0) state = "模型推理中 · " + thinking + " 字符";
        if (toolParts > 0) state = "模型请求工具 · " + toolParts + " 段";
        if (written > 0) state = "接收模型输出 · " + written + " 字符";
        return state + " · " + seconds + " 秒";
    }

    /** Reads one response. A session may call this once for each model round. */
    Completion readTurn(InputStream input) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        var turn = new Turn();
        boolean completed = false;
        boolean sawEvent = false;
        String line;
        while ((line = reader.readLine()) != null) {
            received++;
            if (line.startsWith("\uFEFF")) line = line.substring(1);
            line = line.strip();
            if (line.isEmpty() || line.startsWith(":") || line.startsWith("event:")
                    || line.startsWith("id:") || line.startsWith("retry:")) continue;
            if (line.startsWith("data:")) {
                String data = line.substring(5).strip();
                if (data.isEmpty()) continue;
                sawEvent = true;
                if (data.equals("[DONE]")) {
                    completed = true;
                    break;
                }
                completed |= accept(parse(data), turn);
                continue;
            }
            if (!sawEvent && line.startsWith("{")) {
                // Some compatible gateways ignore stream=true and send one ordinary JSON body.
                var body = new StringBuilder(line);
                while ((line = reader.readLine()) != null) {
                    received++;
                    body.append('\n').append(line);
                    if (body.length() > MAX_TEXT) throw tooLong();
                }
                // Non-streaming providers may omit finish_reason on a complete message.
                accept(parse(body.toString()), turn);
                completed = true;
                break;
            }
            throw new IllegalArgumentException("接口未返回聊天数据，请检查 API 地址。");
        }
        if (!completed) throw new IllegalArgumentException("回复在结束前中断，未执行，请重试。");
        return turn.finish();
    }

    /** Validates and normalizes a connection result or the legacy single-turn build result. */
    String finish(Completion completion, boolean test) {
        String text = stripReasoning(completion.content());
        if (text.isEmpty()) {
            if (!completion.toolCalls().isEmpty()) return completion.content();
            throw new IllegalArgumentException("模型没有返回正文，请检查推理和输出长度设置。");
        }
        if (test) return text;
        String object = singleObject(text);
        if (object == null) throw new IllegalArgumentException("模型未输出完整的施工 JSON，请重试。");
        try {
            String plan = JSON.fromJson(object, JsonObject.class).toString();
            if (plan.length() > BuildMessage.MAX_LENGTH) {
                throw new IllegalArgumentException("方案过长，请拆分任务。");
            }
            return plan;
        } catch (JsonParseException | ClassCastException | IllegalStateException ex) {
            throw new IllegalArgumentException("施工 JSON 不完整或格式错误，未执行，请重试。");
        }
    }

    static String stripReasoning(String content) {
        String text = content == null ? "" : content.strip();
        int end = text.lastIndexOf("</think>");
        if (end >= 0) text = text.substring(end + 8).strip();
        return text;
    }

    static String singleObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int index = start; index < text.length(); index++) {
            char current = text.charAt(index);
            if (quoted) {
                if (escaped) escaped = false;
                else if (current == '\\') escaped = true;
                else if (current == '"') quoted = false;
                continue;
            }
            if (current == '"') quoted = true;
            else if (current == '{') depth++;
            else if (current == '}' && --depth == 0) return text.substring(start, index + 1);
        }
        return null;
    }

    private JsonObject parse(String text) {
        try {
            var packet = JSON.fromJson(text, JsonObject.class);
            if (packet == null) throw new JsonParseException("empty");
            return packet;
        } catch (JsonParseException | ClassCastException | IllegalStateException ex) {
            throw new IllegalArgumentException("无法解析接口回复，请检查 Chat Completions 格式。");
        }
    }

    private boolean accept(JsonObject packet, Turn turn) {
        if (packet.has("error")) throw new IllegalArgumentException("模型服务返回错误，请检查网关。");
        readUsage(packet.get("usage"), turn);
        var choices = packet.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) return false;
        var choice = choices.get(0).getAsJsonObject();
        var part = object(choice, choice.has("delta") ? "delta" : "message");
        if (part != null) {
            for (String field : new String[]{"reasoning_content", "reasoning"}) {
                var value = part.get(field);
                if (value != null && value.isJsonPrimitive()) {
                    thinking += value.getAsString().length();
                }
            }
            append(part.get("content"), turn);
            readToolCalls(part.get("tool_calls"), turn);
            readLegacyFunctionCall(part.get("function_call"), turn);
        }
        var finish = choice.get("finish_reason");
        if (finish == null || finish.isJsonNull()) return false;
        return switch (finish.getAsString()) {
            case "stop" -> true;
            case "tool_calls", "function_call" -> {
                if (turn.calls.isEmpty()) {
                    throw new IllegalArgumentException("模型报告了工具调用，但没有返回 call 数据。");
                }
                yield true;
            }
            case "length" -> throw new IllegalArgumentException("模型输出达到长度上限，请缩小范围或分次建造。");
            case "content_filter" -> throw new IllegalArgumentException("模型输出被服务端过滤，请调整描述。");
            default -> throw new IllegalArgumentException("模型未正常完成回复，未执行施工。");
        };
    }

    private void readUsage(JsonElement usageElement, Turn turn) {
        if (usageElement == null || !usageElement.isJsonObject()) return;
        var usage = usageElement.getAsJsonObject();
        int total = integer(usage, "total_tokens");
        if (total <= 0) total = integer(usage, "prompt_tokens") + integer(usage, "completion_tokens");
        turn.tokens = Math.max(turn.tokens, total);
    }

    private void append(JsonElement content, Turn turn) {
        if (content == null || content.isJsonNull()) return;
        if (content.isJsonArray()) {
            for (var element : content.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                var block = element.getAsJsonObject();
                if (block.has("text") && (!block.has("type") || block.get("type").getAsString().equals("text"))) {
                    turn.append(block.get("text"));
                }
            }
            written = turn.text.length();
            return;
        }
        if (!content.isJsonPrimitive() || !content.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("接口正文格式无效。");
        }
        turn.append(content);
        written = turn.text.length();
    }

    private void readToolCalls(JsonElement value, Turn turn) {
        if (value == null || value.isJsonNull()) return;
        if (!value.isJsonArray()) throw new IllegalArgumentException("接口工具调用格式无效。");
        var calls = value.getAsJsonArray();
        for (int position = 0; position < calls.size(); position++) {
            if (!calls.get(position).isJsonObject()) {
                throw new IllegalArgumentException("接口工具调用格式无效。");
            }
            var call = calls.get(position).getAsJsonObject();
            int index = integer(call, "index");
            String id = string(call, "id");
            var function = object(call, "function");
            String functionName = function == null ? "" : string(function, "name");
            if (index < 0) {
                if (!id.isEmpty()) {
                    var existing = turn.find(id);
                    index = existing == null ? turn.nextIndex() : existing;
                } else if (!functionName.isEmpty() || turn.calls.isEmpty()) {
                    index = turn.nextIndex();
                } else {
                    index = turn.calls.lastKey();
                }
            }
            var builder = turn.calls.computeIfAbsent(index, ignored -> new CallBuilder());
            if (!id.isEmpty() && !id.equals(builder.id)) builder.id += id;
            if (function != null) {
                builder.name.append(functionName);
                builder.arguments.append(argumentString(function.get("arguments")));
            }
            updateToolProgress(turn, builder);
        }
        if (turn.calls.size() > MAX_TOOL_CALLS) {
            throw new IllegalArgumentException("模型一次请求的工具过多，请缩小任务。");
        }
    }

    private void readLegacyFunctionCall(JsonElement value, Turn turn) {
        if (value == null || value.isJsonNull() || !value.isJsonObject()) return;
        var function = value.getAsJsonObject();
        var builder = turn.calls.computeIfAbsent(0, ignored -> new CallBuilder());
        builder.name.append(string(function, "name"));
        builder.arguments.append(argumentString(function.get("arguments")));
        updateToolProgress(turn, builder);
    }

    private void updateToolProgress(Turn turn, CallBuilder builder) {
        if (builder.id.length() > 512 || builder.name.length() > 128 || builder.arguments.length() > 8192) {
            throw tooLong();
        }
        toolParts = ++turn.toolParts;
    }

    private static String argumentString(JsonElement value) {
        if (value == null || value.isJsonNull()) return "";
        return value.isJsonPrimitive() ? value.getAsString() : value.toString();
    }

    private static JsonObject object(JsonObject parent, String key) {
        var value = parent.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static int integer(JsonObject object, String key) {
        var value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return -1;
        return value.getAsInt();
    }

    private static String string(JsonObject object, String key) {
        var value = object.get(key);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return "";
        return value.getAsString();
    }

    private static IllegalArgumentException tooLong() {
        return new IllegalArgumentException("接口回复过长，请拆分任务。");
    }

    private static final class CallBuilder {
        String id = "";
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }

    private static final class Turn {
        final StringBuilder text = new StringBuilder();
        final TreeMap<Integer, CallBuilder> calls = new TreeMap<>();
        int tokens;
        int toolParts;

        void append(JsonElement value) {
            text.append(value.getAsString());
            if (text.length() > MAX_TEXT) throw tooLong();
        }

        Integer find(String id) {
            for (var entry : calls.entrySet()) {
                if (entry.getValue().id.equals(id)) return entry.getKey();
            }
            return null;
        }

        int nextIndex() {
            var used = calls.keySet().iterator();
            int candidate = 0;
            while (used.hasNext() && used.next() == candidate) candidate++;
            return candidate;
        }

        Completion finish() {
            var result = new ArrayList<ToolCall>(calls.size());
            for (var entry : calls.entrySet()) {
                var call = entry.getValue();
                if (call.name.isEmpty()) throw new IllegalArgumentException("接口工具调用缺少名称。");
                String id = call.id.isBlank() ? "call_" + entry.getKey() : call.id;
                result.add(new ToolCall(id, call.name.toString(), call.arguments.toString()));
            }
            if (text.isEmpty() && result.isEmpty()) {
                throw new IllegalArgumentException("模型没有返回正文，请检查推理和输出长度设置。");
            }
            return new Completion(text.toString(), List.copyOf(result), tokens);
        }
    }
}
