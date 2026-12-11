package dev.mcagent;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import net.neoforged.neoforge.client.network.event.RegisterClientPayloadHandlersEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

@Mod(value = "mcagent", dist = Dist.CLIENT)
public final class BuildClient {
    private static final Pattern POOL = Pattern.compile("池塘|水池|泳池|熔岩池|岩浆池|\\b(?:pool|pond)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN_FLOW = Pattern.compile("瀑布|喷泉|流水|流动|流出|溢流|waterfall|fountain|flowing|overflow", Pattern.CASE_INSENSITIVE);
    private final LinkedHashMap<UUID, ClientTask> tasks = new LinkedHashMap<>();
    private KeyMapping openTasks;
    private ClientLevel catalogLevel;
    private BlockCatalog catalog;

    public BuildClient(ModContainer container, IEventBus modBus) {
        container.registerExtensionPoint(IConfigScreenFactory.class, (mod, parent) -> new ApiScreen(parent));
        modBus.addListener((RegisterKeyMappingsEvent event) -> {
            openTasks = new KeyMapping("key.mcagent.tasks", InputConstants.KEY_J, KeyMapping.Category.GAMEPLAY);
            event.register(openTasks);
        });
        modBus.addListener((RegisterClientPayloadHandlersEvent event) ->
                event.register(BuildMessage.TYPE, (message, context) -> receive(message)));
        NeoForge.EVENT_BUS.addListener(this::commands);
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            tasks.values().forEach(ClientTask::stopGeneration);
            tasks.clear();
            catalog = null;
            catalogLevel = null;
        });
    }

    private void tick(ClientTickEvent.Post event) {
        var client = Minecraft.getInstance();
        if (client.player == null || openTasks == null) return;
        while (openTasks.consumeClick()) {
            if (client.gui.screen() == null) showTasks();
        }
        if (client.player.tickCount % 20 == 0) {
            tasks.values().stream().filter(ClientTask::generating).findFirst().ifPresent(task ->
                    client.player.sendOverlayMessage(Component.literal("[AI 建造] " + task.progress())));
        }
    }

    private void commands(RegisterClientCommandsEvent event) {
        var root = literal("aibuild").executes(c -> settings())
                .then(literal("config").executes(c -> settings()))
                .then(literal("tasks").executes(c -> showTasks())
                        .then(argument("任务", StringArgumentType.word()).executes(c ->
                                showTask(StringArgumentType.getString(c, "任务")))));
        for (String action : new String[]{"status", "cancel", "stop", "resume"}) {
            root.then(literal(action).executes(c -> control(action)));
        }
        root.then(argument("需求", StringArgumentType.greedyString())
                .executes(c -> begin(StringArgumentType.getString(c, "需求"))));
        event.getDispatcher().register(root);
    }

    private int settings() {
        Minecraft.getInstance().gui.setScreen(new ApiScreen(null));
        return 1;
    }

    private int showTask(String id) {
        var selected = tasks.values().stream().filter(t -> t.id.toString().equals(id)).findFirst();
        if (selected.isEmpty()) return feedback("这条任务记录已过期。");
        var task = selected.get();
        Minecraft.getInstance().gui.setScreen(new TaskScreen(this::views, this::decide, task.id));
        return 1;
    }

    private int showTasks() {
        Minecraft.getInstance().gui.setScreen(new TaskScreen(this::views, this::decide));
        return 1;
    }

    private List<TaskView> views() {
        return tasks.reversed().values().stream().map(ClientTask::view).toList();
    }

    private void decide(TaskView shown, String action, String text) {
        var task = tasks.get(shown.id());
        if (task != null && connected()) task.decide(shown, action, text);
    }

    private static int feedback(String text) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.sendSystemMessage(Component.literal("[AI 建造] " + text));
        return 0;
    }

    static void notice(ClientTask task, String text) {
        var player = Minecraft.getInstance().player;
        if (player == null) return;
        String button = task.awaitingApproval() ? " [查看审批]" : " [查看任务]";
        var link = Component.literal(button).withStyle(style -> style.withColor(ChatFormatting.AQUA)
                .withUnderlined(true).withClickEvent(new ClickEvent.RunCommand("/aibuild tasks " + task.id)));
        player.sendSystemMessage(Component.literal("[AI 建造] " + text).append(link));
    }

    private boolean connected() {
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && NetworkRegistry.hasChannel(connection, BuildMessage.TYPE.id());
    }

    private int control(String action) {
        if (!connected()) return feedback("当前服务器未安装兼容的 AI 建造模组。");
        var active = tasks.reversed().values().stream().filter(t -> !t.finished()).toList();
        if (action.equals("cancel") || action.equals("status")) {
            var busy = active.stream().filter(t -> !t.pending()).toList();
            var candidates = busy.isEmpty() ? active : busy;
            if (candidates.size() > 1) return showTasks();
            if (!candidates.isEmpty()) {
                var task = candidates.getFirst();
                if (action.equals("cancel")) task.decide(task.view(), "cancel", "");
                else notice(task, task.progress());
                return 1;
            }
            if (action.equals("cancel")) return feedback("当前没有施工任务。");
        }
        ClientPacketDistributor.sendToServer(new BuildMessage(action, UUID.randomUUID(), ""));
        return 1;
    }

    private int begin(String prompt) {
        if (!connected()) return feedback("当前服务器未安装兼容的 AI 建造模组。");
        var config = ApiSettings.load();
        try {
            config.endpoint();
        } catch (IllegalArgumentException ex) {
            return feedback(ex.getMessage() + " 输入 /aibuild config 打开设置。");
        }
        if (tasks.size() >= 32) {
            var oldest = tasks.values().stream().filter(ClientTask::finished).findFirst();
            if (oldest.isEmpty()) return feedback("任务列表已满，请先处理待审批任务。");
            tasks.remove(oldest.get().id);
        }
        var task = new ClientTask(prompt, config);
        tasks.put(task.id, task);
        boolean pool = POOL.matcher(prompt).find() && !OPEN_FLOW.matcher(prompt).find();
        task.send("begin", pool ? "pool" : "");
        return 1;
    }

    private void receive(BuildMessage message) {
        var task = tasks.get(message.id());
        if (task == null || task.finished()) return;
        try {
            if (message.action().equals("ready")) {
                var level = Minecraft.getInstance().level;
                if (level == null) return;
                if (catalog == null || catalogLevel != level) {
                    catalog = new BlockCatalog(level);
                    catalogLevel = level;
                }
                task.start(message.data(), catalog);
                notice(task, "正在生成施工方案…");
            } else {
                task.receive(message);
            }
        } catch (RuntimeException ex) {
            McAgent.LOG.warn("Invalid AI build task response for {} ({})", task.id, message.action(), ex);
            task.fail("无法处理任务数据，请检查模组版本与 API 设置。");
        }
    }
}
