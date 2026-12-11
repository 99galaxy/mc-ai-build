package dev.mcagent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

final class BlockCatalog {
    private static final int SEARCH_DEFAULT = 10;
    private static final int SEARCH_MAX = 30;
    private static final int MOD_DEFAULT = 32;
    private static final int MOD_MAX = 64;
    private static final int OUTPUT_BUDGET = 7000;
    private static final int MAX_QUERY_LENGTH = 80;
    private static final int MAX_ID_LENGTH = 200;
    private static final Set<String> SEARCH_FIELDS = Set.of("query", "mod", "limit");
    private static final Set<String> MOD_FIELDS = Set.of("query", "limit");
    private static final Set<String> INFO_FIELDS = Set.of("id");
    private static final Map<String, List<String>> ALIASES = aliases();
    private static final Comparator<Scored> RESULT_ORDER = Comparator
            .comparingInt(Scored::score).reversed()
            .thenComparing(scored -> !scored.entry().namespace.equals(Identifier.DEFAULT_NAMESPACE))
            .thenComparing(scored -> scored.entry().id);

    private final BlockEntry[] blocks;
    private final Map<String, BlockEntry> byId;
    private final ModEntry[] mods;

    BlockCatalog(ClientLevel level) {
        var registry = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        var entries = new ArrayList<BlockEntry>();
        var ids = new HashMap<String, BlockEntry>();
        var modCounts = new HashMap<String, Integer>();
        registry.listElements().forEach(holder -> {
            Identifier id = holder.key().identifier();
            try {
                Block block = holder.value();
                BlockState state = block.defaultBlockState();
                if (state.isAir() || state.hasBlockEntity() || BuildMaterials.placementItem(state) == Items.AIR) return;
                float hardness = state.getDestroySpeed(level, BlockPos.ZERO);
                if (hardness < 0.0F) return;
                var tags = holder.tags().map(tag -> tag.location().toString()).sorted().toList();
                String name = block.getName().getString();
                var entry = new BlockEntry(id.toString(), id.getNamespace(), name.isBlank() ? id.getPath() : name,
                        BlockStateParser.serialize(state), hardness, tags, properties(state), block instanceof LiquidBlock);
                entries.add(entry);
                ids.put(entry.id, entry);
                modCounts.merge(entry.namespace, 1, Integer::sum);
            } catch (RuntimeException ex) {
                // Some mod blocks require a placed block entity to resolve their properties.
                McAgent.LOG.debug("Skipping block {} while indexing available materials", id, ex);
            }
        });
        entries.sort(Comparator.comparing(BlockEntry::id));
        blocks = entries.toArray(BlockEntry[]::new);
        byId = Map.copyOf(ids);
        mods = modCounts.entrySet().stream()
                .map(entry -> new ModEntry(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparing(ModEntry::mod))
                .toArray(ModEntry[]::new);
    }

    String query(String name, JsonObject args) {
        try {
            JsonObject input = args == null ? new JsonObject() : args;
            return switch (name) {
                case "list_mods" -> listMods(input);
                case "search_blocks" -> searchBlocks(input);
                case "get_block_info" -> blockInfo(input);
                default -> error("未知方块工具");
            };
        } catch (JsonParseException | ClassCastException | IllegalStateException | ArithmeticException ex) {
            return error("查询参数格式不正确");
        } catch (RuntimeException ex) {
            return error("方块查询失败");
        }
    }

    private String listMods(JsonObject args) {
        if (!fields(args, MOD_FIELDS)) return error("list_mods 参数无效");
        String query = optionalString(args, "query", MAX_QUERY_LENGTH);
        if (query == null) return error("query 必须是字符串");
        int limit = limit(args, MOD_DEFAULT, MOD_MAX);
        if (limit == 0) return error("limit 必须是 1 到 " + MOD_MAX + " 的整数");

        String wanted = compact(query);
        var matches = new ArrayList<ModEntry>();
        for (var mod : mods) {
            if (wanted.isEmpty() || scoreText(compact(mod.mod), wanted) > 0) matches.add(mod);
        }

        var root = new JsonObject();
        var items = new JsonArray();
        root.add("mods", items);
        root.addProperty("total_mods", matches.size());
        root.addProperty("more", true);
        int used = root.toString().length();
        boolean more = false;
        for (int i = 0; i < matches.size() && i < limit; i++) {
            var item = new JsonObject();
            item.addProperty("mod", matches.get(i).mod);
            item.addProperty("blocks", matches.get(i).blocks);
            int size = item.toString().length() + 1;
            if (used + size > OUTPUT_BUDGET) {
                more = true;
                break;
            }
            items.add(item);
            used += size;
        }
        if (items.size() < matches.size() && (items.size() >= limit || used >= OUTPUT_BUDGET)) more = true;
        root.addProperty("more", more);
        return root.toString();
    }

    private String searchBlocks(JsonObject args) {
        if (!fields(args, SEARCH_FIELDS)) return error("search_blocks 参数无效");
        String query = requiredString(args, "query", MAX_QUERY_LENGTH);
        if (query == null) return error("query 是必填字符串");
        if (query.isBlank()) return error("query 不能为空");
        String mod = optionalString(args, "mod", 64);
        if (mod == null) return error("mod 必须是字符串");
        if (!mod.isEmpty() && !Identifier.isValidNamespace(mod)) return error("mod 必须是有效命名空间");
        int limit = limit(args, SEARCH_DEFAULT, SEARCH_MAX);
        if (limit == 0) return error("limit 必须是 1 到 " + SEARCH_MAX + " 的整数");

        Search search = new Search(materialQuery(query));
        var best = new PriorityQueue<Scored>(RESULT_ORDER.reversed());
        int total = 0;
        for (var entry : blocks) {
            if (!mod.isEmpty() && !entry.namespace.equals(mod)) continue;
            int score = search.score(entry);
            if (score <= 0) continue;
            total++;
            var scored = new Scored(entry, score);
            if (best.size() < limit) {
                best.add(scored);
            } else if (RESULT_ORDER.compare(scored, best.peek()) < 0) {
                best.poll();
                best.add(scored);
            }
        }

        var matches = new ArrayList<>(best);
        matches.sort(RESULT_ORDER);
        var root = new JsonObject();
        var items = new JsonArray();
        root.add("blocks", items);
        root.addProperty("total_blocks", total);
        root.addProperty("more", true);
        int used = root.toString().length();
        for (var match : matches) {
            var item = new JsonObject();
            item.addProperty("id", match.entry().id);
            item.addProperty("zh", match.entry().zh);
            if (match.entry().liquid) item.addProperty("liquidSource", true);
            int size = item.toString().length() + 1;
            if (used + size > OUTPUT_BUDGET) break;
            items.add(item);
            used += size;
        }
        root.addProperty("more", items.size() < total);
        return root.toString();
    }

    private String blockInfo(JsonObject args) {
        if (!fields(args, INFO_FIELDS)) return error("get_block_info 参数无效");
        String requested = requiredString(args, "id", MAX_ID_LENGTH);
        if (requested == null) return error("id 是必填字符串");
        if (requested.isBlank() || requested.indexOf('[') >= 0 || requested.indexOf('{') >= 0
                || requested.startsWith("#")) {
            return error("id 必须是方块 ID，不能包含标签或状态选择器");
        }

        requested = materialQuery(requested);
        Identifier id;
        try {
            id = requested.indexOf(':') < 0
                    ? Identifier.withDefaultNamespace(requested)
                    : Identifier.parse(requested);
        } catch (RuntimeException ex) {
            return error("方块 ID 格式无效");
        }
        var entry = byId.get(id.toString());
        if (entry == null) return error("未找到可放置方块");

        var root = new JsonObject();
        root.addProperty("id", entry.id);
        root.addProperty("zh", entry.zh);
        root.addProperty("default", entry.defaultState);
        root.addProperty("hardness", entry.hardness);
        if (entry.liquid) {
            root.addProperty("liquidSource", true);
            root.addProperty("placement", "先挖池或围好池壁，再用 place 和此方块 ID 放置液体源。流动由游戏自动计算。");
        }
        var properties = new JsonObject();
        for (var property : entry.properties) {
            var values = new JsonArray();
            property.values.forEach(values::add);
            properties.add(property.name, values);
        }
        root.add("properties", properties);
        var tags = new JsonArray();
        entry.tags.forEach(tags::add);
        root.add("tags", tags);
        String json = root.toString();
        return json.length() <= OUTPUT_BUDGET ? json : error("方块信息过长，无法完整返回");
    }

    private static String materialQuery(String text) {
        return switch (text) {
            case "水", "水源", "水源方块", "水桶", "water bucket" -> "water";
            case "岩浆", "熔岩", "岩浆源", "熔岩源", "岩浆桶", "熔岩桶", "lava bucket" -> "lava";
            default -> BuildMaterials.blockId(text);
        };
    }

    private static List<PropertyInfo> properties(BlockState state) {
        var result = new ArrayList<PropertyInfo>();
        for (Property<?> property : state.getProperties()) {
            var values = state.getBlock() instanceof LiquidBlock && property == LiquidBlock.LEVEL
                    ? List.of("0") : property.getAllValues().map(Property.Value::valueName).toList();
            result.add(new PropertyInfo(property.getName(), values));
        }
        return List.copyOf(result);
    }

    private static boolean fields(JsonObject object, Set<String> allowed) {
        for (String key : object.keySet()) if (!allowed.contains(key)) return false;
        return true;
    }

    private static String requiredString(JsonObject object, String key, int maxLength) {
        var value = stringValue(object, key, maxLength);
        return value == null ? null : value;
    }

    private static String optionalString(JsonObject object, String key, int maxLength) {
        JsonElement value = object.get(key);
        if (value == null) return "";
        return stringValue(object, key, maxLength);
    }

    private static String stringValue(JsonObject object, String key, int maxLength) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        String text = value.getAsString().strip();
        return text.length() <= maxLength && text.chars().noneMatch(Character::isISOControl) ? text : null;
    }

    private static int limit(JsonObject object, int defaultValue, int max) {
        JsonElement value = object.get("limit");
        if (value == null) return defaultValue;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return 0;
        try {
            BigDecimal number = value.getAsBigDecimal();
            int result = number.intValueExact();
            return result >= 1 && result <= max ? result : 0;
        } catch (NumberFormatException | ArithmeticException ex) {
            return 0;
        }
    }

    private static String error(String message) {
        var root = new JsonObject();
        root.addProperty("error", message);
        return root.toString();
    }

    private static Map<String, List<String>> aliases() {
        var result = new HashMap<String, List<String>>();
        addAlias(result, "楼梯", "stairs");
        addAlias(result, "台阶", "slab");
        addAlias(result, "半砖", "slab");
        addAlias(result, "栅栏门", "fence_gate");
        addAlias(result, "栅栏", "fence");
        addAlias(result, "围墙", "wall");
        addAlias(result, "墙", "wall");
        addAlias(result, "活板门", "trapdoor");
        addAlias(result, "门", "door");
        addAlias(result, "按钮", "button");
        addAlias(result, "压力板", "pressure_plate");
        addAlias(result, "告示牌", "sign");
        addAlias(result, "牌子", "sign");
        addAlias(result, "玻璃板", "pane");
        addAlias(result, "玻璃", "glass");
        addAlias(result, "橡木", "oak");
        addAlias(result, "白桦木", "birch");
        addAlias(result, "云杉木", "spruce");
        addAlias(result, "深色橡木", "dark_oak");
        addAlias(result, "樱花木", "cherry");
        addAlias(result, "金合欢木", "acacia");
        addAlias(result, "红树木", "mangrove");
        addAlias(result, "丛林木", "jungle");
        addAlias(result, "竹", "bamboo");
        addAlias(result, "石砖", "stone_brick");
        addAlias(result, "大理石", "marble");
        addAlias(result, "红色", "red");
        addAlias(result, "白色", "white");
        addAlias(result, "黑色", "black");
        addAlias(result, "蓝色", "blue");
        addAlias(result, "绿色", "green");
        addAlias(result, "黄色", "yellow");
        addAlias(result, "灰色", "gray");
        addAlias(result, "木头", "wood");
        addAlias(result, "木材", "planks");
        addAlias(result, "木板", "planks");
        addAlias(result, "原木", "log");
        addAlias(result, "树叶", "leaves");
        addAlias(result, "砖块", "bricks");
        addAlias(result, "砖", "bricks");
        addAlias(result, "圆石", "cobblestone");
        addAlias(result, "石头", "stone");
        addAlias(result, "深板岩", "deepslate");
        addAlias(result, "混凝土", "concrete");
        addAlias(result, "陶瓦", "terracotta");
        addAlias(result, "砂岩", "sandstone");
        addAlias(result, "安山岩", "andesite");
        addAlias(result, "花岗岩", "granite");
        addAlias(result, "闪长岩", "diorite");
        addAlias(result, "凝灰岩", "tuff");
        addAlias(result, "石英", "quartz");
        addAlias(result, "羊毛", "wool");
        addAlias(result, "地毯", "carpet");
        addAlias(result, "灯笼", "lantern");
        addAlias(result, "灯", "light");
        addAlias(result, "柱子", "pillar");
        addAlias(result, "横梁", "beam");
        addAlias(result, "屋顶", "roof");
        addAlias(result, "fence gate", "fence_gate");
        addAlias(result, "fencegate", "fence_gate");
        addAlias(result, "pressure plate", "pressure_plate");
        addAlias(result, "pressureplate", "pressure_plate");
        addAlias(result, "trap door", "trapdoor");
        addAlias(result, "glass pane", "pane");
        return Map.copyOf(result);
    }

    private static void addAlias(Map<String, List<String>> aliases, String source, String target) {
        String key = compact(source);
        aliases.computeIfAbsent(key, ignored -> new ArrayList<>()).add(compact(target));
    }

    private static String compact(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var result = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) result.append(c);
        }
        return result.toString();
    }

    private static String[] tokens(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return Arrays.stream(normalized.split("[^\\p{L}\\p{N}]+"))
                .filter(token -> !token.isEmpty())
                .toArray(String[]::new);
    }

    private static int scoreText(String compactText, String query) {
        if (compactText.equals(query)) return 9000;
        if (compactText.contains(query)) return 6000 - Math.min(2000, compactText.length() - query.length());
        return fuzzyScore(compactText, query);
    }

    private static int fuzzyScore(String candidate, String query) {
        if (query.length() < 4 || Math.abs(candidate.length() - query.length()) > 2) return 0;
        int distance = distance(candidate, query, 2);
        return distance <= (query.length() >= 8 ? 2 : 1) ? 2500 - distance * 300 : 0;
    }

    private static int distance(String first, String second, int stopAt) {
        if (first.equals(second)) return 0;
        if (Math.abs(first.length() - second.length()) > stopAt) return stopAt + 1;
        int[] previous = new int[second.length() + 1];
        int[] current = new int[second.length() + 1];
        for (int j = 0; j <= second.length(); j++) previous[j] = j;
        for (int i = 1; i <= first.length(); i++) {
            current[0] = i;
            int rowMinimum = current[0];
            for (int j = 1; j <= second.length(); j++) {
                int cost = first.charAt(i - 1) == second.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
                rowMinimum = Math.min(rowMinimum, current[j]);
            }
            if (rowMinimum > stopAt) return stopAt + 1;
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[second.length()];
    }

    private static final class Search {
        private final String raw;
        private final String compact;
        private final List<String> terms;
        private final boolean tagsOnly;

        private Search(String query) {
            this.raw = Normalizer.normalize(query, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            this.tagsOnly = this.raw.startsWith("#") || this.raw.startsWith("tag:");
            String content = tagsOnly
                    ? this.raw.substring(this.raw.startsWith("#") ? 1 : 4).strip()
                    : this.raw;
            this.compact = compact(content);
            String[] rawTokens = tokens(content);
            var expanded = new ArrayList<String>();
            for (String token : rawTokens) if (!containsHan(token)) expanded.add(token);
            String residual = compact;
            if (containsHan(compact)) {
                for (var alias : ALIASES.entrySet().stream()
                        .sorted(Map.Entry.<String, List<String>>comparingByKey(
                                Comparator.comparingInt(String::length).reversed()))
                        .toList()) {
                    if (residual.contains(alias.getKey())) {
                        expanded.addAll(alias.getValue());
                        residual = residual.replace(alias.getKey(), "");
                    }
                }
                String remainingHan = compact(residual);
                if (!remainingHan.isEmpty()) expanded.add(remainingHan);
            } else {
                for (var alias : ALIASES.entrySet()) {
                    if (compact.contains(alias.getKey())) expanded.addAll(alias.getValue());
                }
            }
            this.terms = expanded.stream().filter(term -> !term.isEmpty()).distinct().toList();
        }

        private int score(BlockEntry entry) {
            if (compact.isEmpty() || terms.isEmpty()) return 0;
            if (tagsOnly) {
                int score = 0;
                for (String tag : entry.tags) {
                    String full = compact(tag);
                    String path = compact(tag.substring(tag.indexOf(':') + 1));
                    if (full.equals(compact)) score = Math.max(score, 9500);
                    else if (path.equals(compact)) score = Math.max(score, 9000);
                    else if (full.contains(compact)) score = Math.max(score, 7000);
                }
                return score == 0 ? fuzzyTagScore(entry) : score;
            }

            if (entry.idCompact.equals(compact)) return 10000;
            if (entry.pathCompact.equals(compact)) return 9200;
            if (entry.idCompact.endsWith(compact)) return 8800;
            if (entry.zhCompact.equals(compact)) return 8700;
            if (entry.pathCompact.contains(compact)) return 7600 - Math.min(2000, entry.pathCompact.length() - compact.length());
            if (entry.zhCompact.contains(compact)) return 7200 - Math.min(2000, entry.zhCompact.length() - compact.length());
            if (entry.tagCompact.contains(compact)) return 6500;

            int matched = 0;
            int tokenPoints = 0;
            for (String term : terms) {
                int best = entry.pathCompact.contains(term) ? 450 : 0;
                for (String token : entry.tokens) {
                    if (token.equals(term)) best = Math.max(best, 500);
                    else if (token.startsWith(term) || (term.length() >= 4 && term.startsWith(token))) {
                        best = Math.max(best, 350);
                    }
                }
                if (entry.zhCompact.contains(term)) best = Math.max(best, 400);
                if (best == 0 && entry.tagCompact.contains(term)) best = 250;
                if (best > 0) {
                    matched++;
                    tokenPoints += best;
                }
            }
            if (matched == terms.size()) return 4000 + Math.min(1500, tokenPoints) - Math.min(100, entry.pathCompact.length());

            int fuzzy = 0;
            for (String token : entry.tokens) fuzzy = Math.max(fuzzy, fuzzyScore(token, compact));
            if (entry.tagCompact.contains(compact)) fuzzy = Math.max(fuzzy, 3000);
            return fuzzy;
        }

        private int fuzzyTagScore(BlockEntry entry) {
            int score = 0;
            for (String tag : entry.tags) {
                String path = compact(tag.substring(tag.indexOf(':') + 1));
                score = Math.max(score, fuzzyScore(path, compact));
            }
            return score;
        }
    }

    private record Scored(BlockEntry entry, int score) {}

    private record ModEntry(String mod, int blocks) {}

    private record PropertyInfo(String name, List<String> values) {}

    private static final class BlockEntry {
        private final String id;
        private final String namespace;
        private final String zh;
        private final String defaultState;
        private final float hardness;
        private final boolean liquid;
        private final List<String> tags;
        private final List<PropertyInfo> properties;
        private final String idCompact;
        private final String pathCompact;
        private final String zhCompact;
        private final String tagCompact;
        private final String[] tokens;

        private BlockEntry(
                String id,
                String namespace,
                String zh,
                String defaultState,
                float hardness,
                List<String> tags,
                List<PropertyInfo> properties,
                boolean liquid
        ) {
            this.id = id;
            this.namespace = namespace;
            this.zh = zh;
            this.defaultState = defaultState;
            this.hardness = hardness;
            this.liquid = liquid;
            this.tags = tags;
            this.properties = properties;
            this.idCompact = compact(id);
            String path = id.substring(id.indexOf(':') + 1);
            this.pathCompact = compact(path);
            this.zhCompact = compact(zh);
            var tagIds = new ArrayList<String>();
            var tokenSet = new LinkedHashMap<String, Boolean>();
            addTokens(tokenSet, namespace);
            addTokens(tokenSet, path);
            for (String tag : tags) {
                tagIds.add(compact(tag));
                addTokens(tokenSet, tag.substring(tag.indexOf(':') + 1));
                addTokens(tokenSet, tag);
            }
            this.tagCompact = String.join(" ", tagIds);
            this.tokens = tokenSet.keySet().toArray(String[]::new);
        }

        private String id() {
            return id;
        }

        private static void addTokens(Map<String, Boolean> tokens, String text) {
            String compactText = compact(text);
            if (!compactText.isEmpty()) tokens.putIfAbsent(compactText, Boolean.TRUE);
            for (String token : normalizeTokens(text)) tokens.putIfAbsent(token, Boolean.TRUE);
        }

        private static String[] normalizeTokens(String text) {
            String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            return normalized.split("[^\\p{L}\\p{N}]+");
        }
    }

    private static boolean containsHan(String text) {
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) return true;
            i += Character.charCount(codePoint);
        }
        return false;
    }
}
