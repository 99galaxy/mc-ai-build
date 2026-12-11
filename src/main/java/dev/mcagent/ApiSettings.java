package dev.mcagent;

import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

record ApiSettings(String base, String model, String key) {
    private static final Path FILE = FMLPaths.CONFIGDIR.get().resolve("ai-build-client.properties");

    static ApiSettings load() {
        var properties = new Properties();
        if (Files.exists(FILE)) {
            try (var reader = Files.newBufferedReader(FILE)) {
                properties.load(reader);
            } catch (IOException | IllegalArgumentException ex) {
                McAgent.LOG.warn("Cannot read AI build configuration");
                properties.clear();
            }
        }
        return new ApiSettings(properties.getProperty("base", ""), properties.getProperty("model", ""),
                properties.getProperty("key", ""));
    }

    URI endpoint() {
        if (base.isBlank() || model.isBlank()) throw new IllegalArgumentException("请填写 API 地址和模型名称。");
        if (!key.chars().allMatch(c -> c >= 33 && c <= 126)) throw new IllegalArgumentException("密钥含有空格或无效字符。");
        try {
            String url = base.replaceFirst("/+$", "");
            URI uri = URI.create(url);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || uri.getPort() > 65535) throw new IllegalArgumentException();
            if (uri.getPath().isEmpty()) url += "/v1";
            return URI.create(url.endsWith("/chat/completions") ? url : url + "/chat/completions");
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("请填写有效的 HTTP 或 HTTPS 接口地址。");
        }
    }

    void save() throws IOException {
        endpoint();
        var properties = new Properties();
        properties.setProperty("base", base);
        properties.setProperty("model", model);
        properties.setProperty("key", key);
        var temp = Files.createTempFile(FILE.getParent(), "ai-build-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) {
                properties.store(writer, "Private client settings");
            }
            try {
                Files.move(temp, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override public String toString() { return "ApiSettings[private]"; }
}
