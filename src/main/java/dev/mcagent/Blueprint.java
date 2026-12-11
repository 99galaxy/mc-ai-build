package dev.mcagent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

record Blueprint(List<Worker> workers) {
    record Worker(String name, List<Operation> steps) {}
    record Operation(String action, BlockPos from, BlockPos to, String block, String shape, boolean replace) {}

    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final Set<String> OPERATION_FIELDS = Set.of("action", "from", "to", "block", "shape", "replace");
    private static final Set<String> WORKER_FIELDS = Set.of("name", "steps");

    static Blueprint parse(String text) {
        try {
            var root = JSON.fromJson(text, JsonObject.class);
            check(root != null && root.keySet().equals(Set.of("workers")),
                    "施工方案必须只包含 workers 数组。建议重试生成紧凑的施工 JSON。");
            var workers = parseWorkers(root.getAsJsonArray("workers"));
            check(!workers.isEmpty(), "施工方案没有工匠。建议至少提供一名工匠及其施工步骤。");
            return new Blueprint(workers);
        } catch (JsonParseException | ClassCastException | IllegalStateException
                 | ArithmeticException | NumberFormatException ex) {
            throw new IllegalArgumentException("施工方案格式不正确。建议重试生成单个紧凑的施工 JSON。");
        }
    }

    static List<Worker> parseWorkers(JsonArray array) {
        check(array != null && array.size() <= 8,
                "施工方案需要 1 至 8 名工匠。建议合并步骤或拆分施工任务。");
        var result = new ArrayList<Worker>();
        for (var entry : array) {
            check(entry != null && entry.isJsonObject(),
                    "工匠条目必须是对象。建议使用 name 和 steps 字段。");
            var worker = entry.getAsJsonObject();
            check(worker.keySet().stream().allMatch(WORKER_FIELDS::contains),
                    "工匠包含未知字段。建议只使用 name 和 steps。");
            String name = worker.has("name") ? string(worker, "name", 24) : "工匠" + (result.size() + 1);
            var steps = worker.getAsJsonArray("steps");
            check(steps != null && !steps.isEmpty() && steps.size() <= 64,
                    "每名工匠需要 1 至 64 个步骤。建议合并重复步骤或拆分任务。");
            var operations = new ArrayList<Operation>();
            for (var step : steps) {
                check(step != null && step.isJsonObject(),
                        "施工步骤必须是对象。建议检查 action、from 等字段。");
                operations.add(operation(step.getAsJsonObject()));
            }
            result.add(new Worker(name, List.copyOf(operations)));
        }
        return List.copyOf(result);
    }

    List<String> describe() {
        var lines = new ArrayList<String>();
        for (var worker : workers) {
            for (var op : worker.steps()) {
                String target = Site.xyz(op.from()).toString();
                if (!op.from().equals(op.to())) {
                    String shape = switch (op.shape()) {
                        case "walls" -> "四壁";
                        case "shell" -> "外壳";
                        default -> "实心";
                    };
                    target += " 至 " + Site.xyz(op.to()) + "（" + shape + "）";
                }
                String action = switch (op.action()) {
                    case "move" -> "移动至";
                    case "break" -> "拆除";
                    default -> "放置 " + op.block() + (op.replace() ? "（可替换）" : "");
                };
                lines.add(worker.name() + " · " + action + " " + target);
            }
        }
        return lines;
    }
    private static Operation operation(JsonObject step) {
        check(OPERATION_FIELDS.containsAll(step.keySet()),
                "施工步骤包含未知字段。建议只使用 action、from、to、block、shape、replace。");
        String action = string(step, "action", 10);
        check(Set.of("move", "place", "break").contains(action),
                "未知施工动作 " + action + "。建议使用 move、place 或 break。");
        var from = position(step, "from");
        var to = step.has("to") ? position(step, "to") : from;
        String shape = step.has("shape") ? string(step, "shape", 10) : "solid";
        check(Set.of("solid", "shell", "walls").contains(shape),
                "未知施工形状 " + shape + "。建议使用 solid、shell 或 walls。");
        if (action.equals("move")) {
            check(!step.has("to") && !step.has("shape") && !step.has("block") && !step.has("replace"),
                    "move 步骤只能提供 from。建议移除多余字段。");
        }
        if (!action.equals("place")) {
            check(!step.has("block") && !step.has("replace"),
                    "break 或 move 步骤不能提供 block/replace。建议移除这些字段。");
        }
        String block = action.equals("place") ? BuildMaterials.blockId(string(step, "block", 200)) : "";
        if (step.has("replace")) {
            check(step.get("replace").isJsonPrimitive() && step.getAsJsonPrimitive("replace").isBoolean(),
                    "replace 必须是布尔值。建议填写 true 或 false。");
        }
        return new Operation(action, from, to, block, shape, step.has("replace") && step.get("replace").getAsBoolean());
    }

    private static String string(JsonObject object, String key, int max) {
        var value = object.getAsJsonPrimitive(key);
        check(value != null && value.isString(),
                key + " 必须是字符串。建议检查模型输出的 JSON 类型。");
        String text = value.getAsString();
        check(!text.isBlank() && text.length() <= max && text.chars().noneMatch(Character::isISOControl),
                key + " 为空、过长或包含控制字符。建议使用简短纯文本。");
        return text;
    }

    private static BlockPos position(JsonObject object, String key) {
        var pos = object.getAsJsonArray(key);
        check(pos != null && pos.size() == 3,
                key + " 必须包含三个整数坐标。建议使用 [x,y,z]。");
        int[] coordinates = new int[3];
        int index = 0;
        for (var coordinate : pos) {
            check(coordinate != null && coordinate.isJsonPrimitive() && coordinate.getAsJsonPrimitive().isNumber(),
                    key + " 坐标必须是整数。建议使用 [x,y,z]。");
            coordinates[index] = coordinate.getAsBigDecimal().intValueExact();
            check(coordinates[index] >= -64 && coordinates[index] <= 64,
                    "施工范围须在起点各轴 64 格内。建议缩小范围或分次施工。");
            index++;
        }
        return new BlockPos(coordinates[0], coordinates[1], coordinates[2]);
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
