package com.novariscraft.mutelog;

import litebans.api.Database;
import litebans.api.Entry;
import litebans.api.Events;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.UUID;

public class NovarisMuteLogPlugin extends JavaPlugin {

    private Events.Listener muteListener;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        muteListener = new Events.Listener() {
            @Override
            public void entryAdded(Entry entry) {
                if (entry == null || !"mute".equalsIgnoreCase(entry.getType())) {
                    return;
                }

                String uuidStr = entry.getUuid();
                String playerName = resolvePlayerName(uuidStr);
                String staffName = (entry.getExecutorName() != null && !entry.getExecutorName().isBlank())
                        ? entry.getExecutorName()
                        : "Konsol / Otomatik";
                String reason = (entry.getReason() != null && !entry.getReason().isBlank())
                        ? entry.getReason()
                        : "Sebep belirtilmedi";
                String durationText = formatDuration(entry);

                sendDiscordMuteWebhook(
                        playerName,
                        staffName,
                        durationText,
                        reason,
                        entry.isIpban(),
                        entry.isSilent()
                );
            }
        };

        Events.get().register(muteListener);
        getLogger().info("NovarisMuteLog aktif edildi! LiteBans mute olaylari dinleniyor.");
    }

    @Override
    public void onDisable() {
        if (muteListener != null) {
            Events.get().unregister(muteListener);
        }
        getLogger().info("NovarisMuteLog kapatildi.");
    }

    private String resolvePlayerName(String uuidStr) {
        if (uuidStr == null || uuidStr.isBlank()) {
            return "Bilinmiyor";
        }

        try {
            UUID uuid = UUID.fromString(uuidStr);
            OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
            if (offlinePlayer.getName() != null && !offlinePlayer.getName().isBlank()) {
                return offlinePlayer.getName();
            }
        } catch (IllegalArgumentException ignored) {
        }

        try {
            try (PreparedStatement st = Database.get().prepareStatement(
                    "SELECT name FROM {history} WHERE uuid = ? ORDER BY date DESC LIMIT 1"
            )) {
                st.setString(1, uuidStr);
                try (ResultSet rs = st.executeQuery()) {
                    if (rs.next()) {
                        String dbName = rs.getString("name");
                        if (dbName != null && !dbName.isBlank()) {
                            return dbName;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        return uuidStr;
    }

    private String formatDuration(Entry entry) {
        if (entry.isPermanent()) {
            return "Sınırsız";
        }

        long remainingMillis = entry.getRemainingDuration();
        if (remainingMillis <= 0 && entry.getUntil() > 0) {
            remainingMillis = entry.getUntil() - System.currentTimeMillis();
        }

        if (remainingMillis <= 0) {
            return "Süreli";
        }

        long totalSeconds = remainingMillis / 1000;
        long days = totalSeconds / 86400;
        long hours = (totalSeconds % 86400) / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;

        StringBuilder sb = new StringBuilder();
        if (days > 0) sb.append(days).append("g ");
        if (hours > 0) sb.append(hours).append("sa ");
        if (minutes > 0) sb.append(minutes).append("dk ");
        if (seconds > 0 || sb.length() == 0) sb.append(seconds).append("sn");

        return sb.toString().trim();
    }

    private void sendDiscordMuteWebhook(
            String playerName,
            String staffName,
            String duration,
            String reason,
            boolean ipMute,
            boolean silent
    ) {
        String webhookUrl = getConfig().getString("webhook-url", "").trim();
        if (webhookUrl.isEmpty()) {
            getLogger().warning("config.yml icinde webhook-url bos! Mute logu gonderilemedi.");
            return;
        }

        String serverName = getConfig().getString("server-name", "Novaris Craft");
        int color = getConfig().getInt("embed-color-decimal", 65535);
        String typeLabel = ipMute ? "IP Mute" : "Standart Mute";
        if (silent) {
            typeLabel += " (Sessiz)";
        }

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

                String jsonPayload = String.format(
                        "{\"embeds\":[{\"title\":%s,\"color\":%d,\"fields\":[" +
                                "{\"name\":\"Oyuncu\",\"value\":%s,\"inline\":true}," +
                                "{\"name\":\"Yetkili\",\"value\":%s,\"inline\":true}," +
                                "{\"name\":\"Süre\",\"value\":%s,\"inline\":true}," +
                                "{\"name\":\"Tür\",\"value\":%s,\"inline\":true}," +
                                "{\"name\":\"Sebep\",\"value\":%s,\"inline\":false}" +
                                "],\"footer\":{\"text\":%s},\"timestamp\":\"%s\"}]}",
                        escapeJson(serverName + " • LiteBans Mute Log"),
                        color,
                        escapeJson("`" + playerName + "`"),
                        escapeJson("`" + staffName + "`"),
                        escapeJson("`" + duration + "`"),
                        escapeJson("`" + typeLabel + "`"),
                        escapeJson(reason),
                        escapeJson(serverName + " • Moderasyon Kayıtları"),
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
}
