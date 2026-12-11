package dev.mcagent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class Inspection {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int SAMPLE_LIMIT = 12;
    private static final int MISMATCH_LIMIT = 48;
    private static final int ERROR_LIMIT = 16;
    private static final Comparator<BlockPos> POSITION_ORDER = Comparator
            .<BlockPos>comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY)
            .thenComparingInt(BlockPos::getZ);

    private Inspection() {}

    static String inspect(ServerLevel level, BlockPos origin, Map<BlockPos, BuildPlan.Material> expected,
                          int revision, int skipped, List<String> errors, String previousRejection) {
        var positions = expected.keySet().stream().sorted(POSITION_ORDER).toList();
        var samples = new JsonArray();
        var mismatches = new JsonArray();
        int matched = 0;
        int mismatchTotal = 0;
        for (var pos : positions) {
            var wanted = expected.get(pos);
            boolean loaded = Site.available(level, pos);
            var actual = loaded ? level.getBlockState(pos) : null;
            boolean same = loaded && wanted.matches(actual);
            String actualText = loaded ? Site.state(actual) : "未加载（未触发区块加载）";
            if (same) {
                matched++;
            } else {
                mismatchTotal++;
                addComparison(mismatches, origin, pos, wanted.specification(), actualText, false, MISMATCH_LIMIT);
            }
            if (samples.size() < SAMPLE_LIMIT && (same || mismatches.size() <= 8)) {
                addComparison(samples, origin, pos, wanted.specification(), actualText, same, SAMPLE_LIMIT);
            }
        }

        var result = new JsonObject();
        result.addProperty("revision", revision);
        if (!previousRejection.isBlank()) result.addProperty("previousRejection", previousRejection);
        result.addProperty("expectedBasis", "原始origin最终方块快照");
        result.addProperty("terrainOnly", false);
        result.add("origin", coordinates(origin));
        result.addProperty("coordinateBasis", "除origin本身外，pos、bounds均为相对origin的偏移");
        result.add("bounds", bounds(origin, positions));
        result.addProperty("checked", positions.size());
        result.addProperty("matched", matched);
        result.addProperty("mismatched", mismatchTotal);
        result.addProperty("skipped", skipped);
        result.add("samples", samples);
        result.add("mismatches", mismatches);
        result.add("errors", limitedStrings(errors, ERROR_LIMIT));
        result.addProperty("omittedMismatches", Math.max(0, mismatchTotal - mismatches.size()));
        result.addProperty("omittedErrors", Math.max(0, errors.size() - ERROR_LIMIT));
        result.addProperty("summary", mismatchTotal == 0
                ? "预期方块全部匹配，共检查 " + positions.size() + " 格，施工跳过 " + skipped + " 个动作。"
                : "发现 " + mismatchTotal + " 格与原始origin最终方块预期不符，已附实际方块采样与返工误差。");

        String json = JSON.toJson(result);
        if (json.length() > BuildMessage.MAX_LENGTH - 128) {
            result.add("samples", first(result.getAsJsonArray("samples"), 4));
            result.add("mismatches", first(result.getAsJsonArray("mismatches"), 16));
            result.add("errors", first(result.getAsJsonArray("errors"), 6));
            result.addProperty("omittedMismatches", mismatchTotal - result.getAsJsonArray("mismatches").size());
            result.addProperty("omittedErrors", errors.size() - result.getAsJsonArray("errors").size());
            result.addProperty("truncatedForPacket", true);
            json = JSON.toJson(result);
        }
        return json;
    }

    private static void addComparison(JsonArray array, BlockPos origin, BlockPos pos,
                                      String expected, String actual, boolean matches, int limit) {
        if (array.size() >= limit) return;
        var entry = new JsonObject();
        entry.add("pos", coordinates(pos.subtract(origin)));
        entry.addProperty("expected", cut(expected, 180));
        entry.addProperty("actual", cut(actual, 180));
        entry.addProperty("match", matches);
        array.add(entry);
    }

    private static JsonArray coordinates(BlockPos pos) {
        var result = new JsonArray();
        result.add(pos.getX());
        result.add(pos.getY());
        result.add(pos.getZ());
        return result;
    }

    private static JsonObject bounds(BlockPos origin, List<BlockPos> positions) {
        var result = new JsonObject();
        if (positions.isEmpty()) return result;
        var first = positions.getFirst();
        int minX = first.getX();
        int minY = first.getY();
        int minZ = first.getZ();
        int maxX = first.getX();
        int maxY = first.getY();
        int maxZ = first.getZ();
        for (var pos : positions) {
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
        }
        result.add("min", coordinates(new BlockPos(minX, minY, minZ).subtract(origin)));
        result.add("max", coordinates(new BlockPos(maxX, maxY, maxZ).subtract(origin)));
        return result;
    }

    private static JsonArray limitedStrings(List<String> values, int limit) {
        var result = new JsonArray();
        for (int index = 0; index < Math.min(values.size(), limit); index++) {
            result.add(cut(values.get(index), 320));
        }
        return result;
    }

    private static JsonArray first(JsonArray source, int limit) {
        var result = new JsonArray();
        for (int index = 0; index < Math.min(source.size(), limit); index++) {
            result.add(source.get(index));
        }
        return result;
    }

    private static String cut(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }
}
