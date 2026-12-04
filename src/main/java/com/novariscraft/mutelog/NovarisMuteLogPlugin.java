package com.novariscraft.mutelog;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NovarisMuteLogPlugin extends JavaPlugin {

    private static final Pattern MC_USERNAME_PATTERN = Pattern.compile("\\b([A-Za-z0-9_]{3,16})\\b");
    private static final Pattern COLOR_CODE_PATTERN = Pattern.compile("(\\u001B\\[[;\\d]*m|\\[[0-9;]*m|[§&][0-9A-FK-ORa-fk-orx])");

    private final Map<String, Long> recentLogs = new ConcurrentHashMap<>();
    private Log4jMuteAppender log4jAppender;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        registerConsoleAppender();
        getLogger().info("NovarisMuteLog aktif edildi!");
    }

    @Override
    public void onDisable() {
        unregisterConsoleAppender();
        recentLogs.clear();
        getLogger().info("NovarisMuteLog kapatildi.");
    }

    private void registerConsoleAppender() {
        try {
            Logger rootLogger = LogManager.getRootLogger();
            if (rootLogger instanceof org.apache.logging.log4j.core.Logger coreLogger) {
                log4jAppender = new Log4jMuteAppender("NovarisMuteLogAppender");
                log4jAppender.start();
                coreLogger.addAppender(log4jAppender);
            }
        } catch (Exception e) {
            getLogger().warning("Log4j dinleyicisi baglanamadi: " + e.getMessage());
        }
    }

    private void unregisterConsoleAppender() {
        try {
            Logger rootLogger = LogManager.getRootLogger();
            if (rootLogger instanceof org.apache.logging.log4j.core.Logger coreLogger && log4jAppender != null) {
                coreLogger.removeAppender(log4jAppender);
                log4jAppender.stop();
            }
        } catch (Exception ignored) {
        }
    }

    private void handleRawMessage(String rawMessage) {
        if (rawMessage == null || rawMessage.isBlank()) return;
        if (rawMessage.contains("NovarisMuteLog")) return;

        String cleaned = COLOR_CODE_PATTERN.matcher(rawMessage).replaceAll("").trim();
        if (cleaned.isEmpty()) return;

        List<String> keywords = getConfig().getStringList("mute-keywords");
        if (keywords.isEmpty()) {
            keywords = List.of("muted ", "susturuldu", "tarafından susturuldu");
        }

        String lowerCleaned = cleaned.toLowerCase();
        boolean matched = false;
        for (String kw : keywords) {
            if (kw != null && !kw.isBlank() && lowerCleaned.contains(kw.toLowerCase())) {
                matched = true;
                break;
            }
        }

        if (!matched) return;
        if (lowerCleaned.contains("unmute") || lowerCleaned.contains("açıldı") || lowerCleaned.contains("acildi")) {
            return;
        }

        String detectedPlayer = extractPlayerName(cleaned);
        processPotentialMuteEvent(detectedPlayer, cleaned);
    }

    private String extractPlayerName(String text) {
        Matcher matcher = MC_USERNAME_PATTERN.matcher(text);
        while (matcher.find()) {
            String candidate = matcher.group(1);
            String lower = candidate.toLowerCase();
            if (!lower.equals("mute") && !lower.equals("muted") && !lower.equals("console") && !lower.equals("server")) {
                return candidate;
            }
        }
        return "Bilinmiyor";
    }

    private void processPotentialMuteEvent(String playerName, String detail) {
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(1, getConfig().getInt("cooldown-seconds", 5)) * 1000L;
        String dedupKey = (playerName + ":" + detail).toLowerCase();

        Long lastTime = recentLogs.get(dedupKey);
        if (lastTime != null && (now - lastTime) < cooldownMs) {
            return;
        }
        recentLogs.put(dedupKey, now);

        sendDiscordMuteWebhook(playerName, detail);
    }

    private void sendDiscordMuteWebhook(String playerName, String detail) {
        String webhookUrl = getConfig().getString("webhook-url", "").trim();
        if (webhookUrl.isEmpty()) {
            return;
        }

        String serverName = getConfig().getString("server-name", "Novaris Craft");
        int color = getConfig().getInt("embed-color-decimal", 65535);

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(webhookUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("User-Agent", "NovarisMuteLog/1.2");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setDoOutput(true);

                String safeDetail = detail.length() > 900 ? detail.substring(0, 900) + "..." : detail;

                String jsonPayload = String.format(
                        "{\"embeds\":[{\"title\":%s,\"color\":%d,\"fields\":[" +
                                "{\"name\":\"Oyuncu\",\"value\":%s,\"inline\":true}," +
                                "{\"name\":\"Durum\",\"value\":%s,\"inline\":true}," +
                                "{\"name\":\"Detay / Kayıt\",\"value\":%s,\"inline\":false}" +
                                "],\"footer\":{\"text\":%s},\"timestamp\":\"%s\"}]}",
                        escapeJson(serverName + " • Mute Log"),
                        color,
                        escapeJson("`" + playerName + "`"),
                        escapeJson("`Mute Algılandı`"),
                        escapeJson("```" + safeDetail + "```"),
                        escapeJson(serverName + " • Moderasyon Sistemi"),
                        Instant.now().toString()
                );

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    getLogger().warning("Discord Webhook hatali yanit dondurdu: HTTP " + code);
                }
            } catch (Exception e) {
                getLogger().warning("Discord Webhook gonderim hatasi: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private String escapeJson(String text) {
        if (text == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append("\"");
        return sb.toString();
    }

    private class Log4jMuteAppender extends AbstractAppender {
        protected Log4jMuteAppender(String name) {
            super(name, null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            if (event == null || event.getMessage() == null) return;
            String formatted = event.getMessage().getFormattedMessage();
            handleRawMessage(formatted);
        }
    }
}
