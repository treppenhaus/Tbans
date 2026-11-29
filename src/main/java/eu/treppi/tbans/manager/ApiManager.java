package eu.treppi.tbans.manager;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import eu.treppi.tbans.util.MessageUtils;
import eu.treppi.tbans.util.TimeUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

public class ApiManager {
    private final ProxyServer server;
    private final BanManager banManager;
    private final LanguageManager languageManager;
    private final ConfigManager configManager;
    private final IpLogManager ipLogManager;
    private HttpServer serverSide;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final MiniMessage mm = MiniMessage.miniMessage();
    private static final UUID CONSOLE_UUID = new UUID(0, 0);

    public ApiManager(ProxyServer server, BanManager banManager, LanguageManager languageManager,
            ConfigManager configManager, IpLogManager ipLogManager) {
        this.server = server;
        this.banManager = banManager;
        this.languageManager = languageManager;
        this.configManager = configManager;
        this.ipLogManager = ipLogManager;
    }

    public void start() {
        int port = configManager.getApiPort();
        try {
            serverSide = HttpServer.create(new InetSocketAddress(port), 0);
            serverSide.createContext("/api/alts/", new AltsHandler());
            serverSide.createContext("/api/ban", new BanHandler());
            serverSide.createContext("/api/kick", new KickHandler());
            serverSide.createContext("/api/unban", new UnbanHandler());
            serverSide.createContext("/api/history/", new HistoryHandler());
            serverSide.createContext("/api/banip", new BanIpHandler());

            serverSide.setExecutor(Executors.newCachedThreadPool());
            serverSide.start();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    public void stop() {
        if (serverSide != null) {
            serverSide.stop(0);
        }
    }

    private boolean isAuthorized(HttpExchange exchange) {
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        String expectedToken = configManager.getApiToken();
        return authHeader != null && authHeader.startsWith("Bearer ") && authHeader.substring(7).equals(expectedToken);
    }

    private void sendResponse(HttpExchange exchange, int code, Object data) throws IOException {
        byte[] response = GSON.toJson(data).getBytes();
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(code, response.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
        }
    }

    private Map<String, Object> parseBody(HttpExchange exchange) {
        try {
            return GSON.fromJson(new InputStreamReader(exchange.getRequestBody()), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private class AltsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!isAuthorized(exchange)) {
                sendResponse(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String[] parts = path.split("/");
            if (parts.length < 4) {
                sendResponse(exchange, 400, Map.of("error", "No player provided"));
                return;
            }
            String target = parts[3];

            banManager.resolveUuid(target).thenAccept(uuid -> {
                try {
                    if (uuid == null) {
                        sendResponse(exchange, 404, Map.of("error", "Player not found"));
                        return;
                    }
                    int daysLimit = configManager.getAltLinkDays();
                    Map<UUID, Long> directAlts = ipLogManager.getAlts(uuid, daysLimit);
                    Map<UUID, Integer> recursiveAlts = ipLogManager.getRecursiveAlts(uuid, 20);

                    Map<String, Object> response = new HashMap<>();
                    response.put("player", target);
                    response.put("uuid", uuid.toString());
                    response.put("direct_alts", formatAlts(directAlts));
                    response.put("recursive_alts", formatRecursiveAlts(recursiveAlts, directAlts));
                    sendResponse(exchange, 200, response);
                } catch (IOException e) {
                    e.printStackTrace();
                }
            });
        }
    }

    private class BanHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!isAuthorized(exchange)) {
                sendResponse(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }

            Map<String, Object> body = parseBody(exchange);
            if (body == null || !body.containsKey("target") || !body.containsKey("author")) {
                sendResponse(exchange, 400, Map.of("error", "Missing 'target' or 'author' field"));
                return;
            }

            String target = (String) body.get("target");
            String author = (String) body.get("author");
            String durationStr = (String) body.getOrDefault("duration", "");
            String reason = (String) body.getOrDefault("reason", "No reason provided.");

            long duration = durationStr.isEmpty() ? -1 : TimeUtils.parseTime(durationStr);
            String timeStr = duration == -1 ? "Permanent" : durationStr;

            banManager.resolveUuid(target).thenAccept(uuid -> {
                try {
                    if (uuid == null) {
                        sendResponse(exchange, 404, Map.of("error", "Player not found"));
                        return;
                    }

                    banManager.resolveUuid(author).thenAccept(authorUuid -> {
                        UUID actualAuthor = authorUuid != null ? authorUuid : CONSOLE_UUID;

                        // Execute ban logic
                        BanEvent event = banManager.banPlayer(uuid, actualAuthor, duration, reason);

                        Optional<Player> targetPlayer = server.getPlayer(uuid);
                        if (targetPlayer.isPresent()) {
                            String disconnectMsg = languageManager.getMessage("ban.disconnect_screen")
                                    .replace("{duration}", timeStr)
                                    .replace("{reason}", reason)
                                    .replace("{ban_code}", event.getCode());
                            targetPlayer.get().disconnect(mm.deserialize(disconnectMsg));
                        }
                        broadcast("ban", uuid, target, "", actualAuthor, author, timeStr, reason, event.getCode());

                        try {
                            sendResponse(exchange, 200,
                                    Map.of("success", true, "message", "Player banned successfully"));
                        } catch (IOException e) {
                            e.printStackTrace();
                        }
                    });
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }
    }

    private class KickHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!isAuthorized(exchange)) {
                sendResponse(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }

            Map<String, Object> body = parseBody(exchange);
            if (body == null || !body.containsKey("target") || !body.containsKey("author")) {
                sendResponse(exchange, 400, Map.of("error", "Missing 'target' or 'author' field"));
                return;
            }

            String target = (String) body.get("target");
            String author = (String) body.get("author");
            String reason = (String) body.getOrDefault("reason", "No reason provided.");

            banManager.resolveUuid(target).thenAccept(uuid -> {
                try {
                    if (uuid == null) {
                        sendResponse(exchange, 404, Map.of("error", "Player not found"));
                        return;
                    }

                    Optional<Player> targetPlayer = server.getPlayer(uuid);
                    if (targetPlayer.isEmpty()) {
                        sendResponse(exchange, 400, Map.of("error", "Player is not online"));
                        return;
                    }

                    banManager.resolveUuid(author).thenAccept(authorUuid -> {
                        UUID actualAuthor = authorUuid != null ? authorUuid : CONSOLE_UUID;

                        String disconnectMsg = languageManager.getMessage("kick.disconnect_screen")
                                .replace("{reason}", reason);
                        targetPlayer.get().disconnect(mm.deserialize(disconnectMsg));

                        BanEvent event = banManager.kickPlayer(uuid, actualAuthor, reason);
                        broadcast("kick", uuid, target, "", actualAuthor, author, "", reason, event.getCode());

                        try {
                            sendResponse(exchange, 200,
                                    Map.of("success", true, "message", "Player kicked successfully"));
                        } catch (IOException e) {
                            e.printStackTrace();
                        }
                    });
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }
    }

    private class UnbanHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!isAuthorized(exchange)) {
                sendResponse(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }

            Map<String, Object> body = parseBody(exchange);
            if (body == null || !body.containsKey("target") || !body.containsKey("author")) {
                sendResponse(exchange, 400, Map.of("error", "Missing 'target' or 'author' field"));
                return;
            }

            String target = (String) body.get("target");
            String author = (String) body.get("author");
            String reason = (String) body.getOrDefault("reason", "No reason provided.");

            banManager.resolveUuid(target).thenAccept(uuid -> {
                try {
                    if (uuid == null) {
                        sendResponse(exchange, 404, Map.of("error", "Player not found"));
                        return;
                    }

                    banManager.resolveUuid(author).thenAccept(authorUuid -> {
                        UUID actualAuthor = authorUuid != null ? authorUuid : CONSOLE_UUID;
                        BanEvent event = banManager.unbanPlayer(uuid, actualAuthor, reason);
                        broadcast("unban", uuid, target, "", actualAuthor, author, "", reason, event.getCode());

                        try {
                            sendResponse(exchange, 200,
                                    Map.of("success", true, "message", "Player unbanned successfully"));
                        } catch (IOException e) {
                            e.printStackTrace();
                        }
                    });
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }
    }

    private class BanIpHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!isAuthorized(exchange)) {
                sendResponse(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }

            Map<String, Object> body = parseBody(exchange);
            if (body == null || !body.containsKey("target") || !body.containsKey("author")) {
                sendResponse(exchange, 400, Map.of("error", "Missing 'target' or 'author' field"));
                return;
            }

            String target = (String) body.get("target");
            String author = (String) body.get("author");
            String durationStr = (String) body.getOrDefault("duration", "");
            String reason = (String) body.getOrDefault("reason", "No reason provided.");

            long duration = durationStr.isEmpty() ? -1 : TimeUtils.parseTime(durationStr);
            String timeStr = duration == -1 ? "Permanent" : durationStr;

            banManager.resolveUuid(author).thenAccept(authorUuid -> {
                UUID actualAuthor = authorUuid != null ? authorUuid : CONSOLE_UUID;

                if (target.matches("^((25[0-5]|(2[0-4]|1\\d|[1-9]|)\\d)\\.?\\b){4}$")) {
                    String hash = ipLogManager.hashIp(target, configManager.getSalt());
                    BanEvent event = banManager.banIp(hash, actualAuthor, duration, reason);
                    kickByIpHash(hash, timeStr, reason, event.getCode());
                    broadcast("ban", null, target, " (IP)", actualAuthor, author, timeStr, reason, event.getCode());
                    try {
                        sendResponse(exchange, 200, Map.of("success", true, "message", "IP banned successfully"));
                    } catch (IOException ignored) {
                    }
                } else {
                    banManager.resolveUuid(target).thenAccept(uuid -> {
                        if (uuid == null) {
                            try {
                                sendResponse(exchange, 404, Map.of("error", "Player not found"));
                            } catch (IOException ignored) {
                            }
                            return;
                        }

                        List<String> hashes = ipLogManager.getIpHashes(uuid);
                        if (hashes.isEmpty()) {
                            Optional<Player> p = server.getPlayer(uuid);
                            if (p.isPresent()) {
                                String ip = p.get().getRemoteAddress().getAddress().getHostAddress();
                                hashes = List.of(ipLogManager.hashIp(ip, configManager.getSalt()));
                            }
                        }

                        if (hashes.isEmpty()) {
                            try {
                                sendResponse(exchange, 400, Map.of("error", "No IP history found for player"));
                            } catch (IOException ignored) {
                            }
                            return;
                        }

                        String code = null;
                        for (String hash : hashes) {
                            code = banManager.banIp(hash, actualAuthor, duration, reason).getCode();
                            kickByIpHash(hash, timeStr, reason, code);
                        }
                        broadcast("ban", uuid, target, " (IP)", actualAuthor, author, timeStr, reason, code);
                        try {
                            sendResponse(exchange, 200,
                                    Map.of("success", true, "message", "Player IP(s) banned successfully"));
                        } catch (IOException ignored) {
                        }
                    });
                }
            });
        }

        private void kickByIpHash(String hash, String timeStr, String reason, String code) {
            for (Player p : server.getAllPlayers()) {
                String pIp = p.getRemoteAddress().getAddress().getHostAddress();
                String pHash = ipLogManager.hashIp(pIp, configManager.getSalt());
                if (pHash.equals(hash)) {
                    String disconnectMsg = languageManager.getMessage("ban.disconnect_screen")
                            .replace("{duration}", timeStr)
                            .replace("{reason}", reason + " (IP Ban)")
                            .replace("{ban_code}", code);
                    p.disconnect(mm.deserialize(disconnectMsg));
                }
            }
        }
    }

    private class HistoryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!isAuthorized(exchange)) {
                sendResponse(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String[] parts = path.split("/");
            if (parts.length < 4) {
                sendResponse(exchange, 400, Map.of("error", "No player provided"));
                return;
            }
            String target = parts[3];

            // Check if code
            BanManager.CodeLookupResult lookup = banManager.lookupByCode(target);
            if (lookup != null) {
                try {
                    if (lookup.type == BanManager.CodeLookupResult.Type.UUID) {
                        UUID uuid = UUID.fromString(lookup.value);
                        sendResponse(exchange, 200, Map.of(
                                "player", banManager.getNameFromUuid(uuid),
                                "uuid", uuid.toString(),
                                "history", banManager.getEvents(uuid),
                                "is_banned", banManager.isBanned(uuid)));
                    } else {
                        sendResponse(exchange, 200, Map.of(
                                "ip_hash", lookup.value,
                                "history", banManager.getIpEvents(lookup.value),
                                "is_banned", banManager.isIpBanned(lookup.value)));
                    }
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return;
            }

            banManager.resolveUuid(target).thenAccept(uuid -> {
                try {
                    if (uuid == null) {
                        sendResponse(exchange, 404, Map.of("error", "Player not found or invalid code"));
                        return;
                    }
                    sendResponse(exchange, 200, Map.of(
                            "player", target,
                            "uuid", uuid.toString(),
                            "history", banManager.getEvents(uuid),
                            "is_banned", banManager.isBanned(uuid)));
                } catch (IOException e) {
                    e.printStackTrace();
                }
            });
        }
    }

    /**
     * Resolves the in-game names of target and author (async, cache -> playerdb -> Mojang),
     * then broadcasts to staff. Names are hoverable / clickable to copy the UUID.
     */
    private void broadcast(String type, UUID targetUuid, String targetFallback, String targetSuffix,
            UUID authorUuid, String authorFallback, String duration, String reason, String code) {
        boolean consoleAuthor = authorUuid == null || authorUuid.equals(CONSOLE_UUID);

        CompletableFuture<String> targetName = targetUuid != null
                ? banManager.resolveName(targetUuid)
                : CompletableFuture.completedFuture(targetFallback);
        CompletableFuture<String> authorName = consoleAuthor
                ? CompletableFuture.completedFuture(authorFallback)
                : banManager.resolveName(authorUuid);

        targetName.thenCombine(authorName, (tName, aName) -> {
            String msg = MessageUtils.format(languageManager.getMessage(type + ".broadcast"),
                    tName + targetSuffix, targetUuid, aName, consoleAuthor ? null : authorUuid,
                    duration, reason, code, configManager, languageManager);
            for (Player p : server.getAllPlayers()) {
                if (p.hasPermission("tbans.notify")) {
                    p.sendMessage(mm.deserialize(msg));
                }
            }
            return null;
        }).exceptionally(ex -> {
            ex.printStackTrace();
            return null;
        });
    }

    private Map<String, Object> formatAlts(Map<UUID, Long> alts) {
        Map<String, Object> map = new HashMap<>();
        for (Map.Entry<UUID, Long> entry : alts.entrySet()) {
            map.put(entry.getKey().toString(), Map.of(
                    "name", banManager.getNameFromUuid(entry.getKey()),
                    "first_seen", entry.getValue()));
        }
        return map;
    }

    private Map<String, Object> formatRecursiveAlts(Map<UUID, Integer> recursive, Map<UUID, Long> direct) {
        Map<String, Object> map = new HashMap<>();
        for (Map.Entry<UUID, Integer> entry : recursive.entrySet()) {
            if (direct.containsKey(entry.getKey()))
                continue;
            map.put(entry.getKey().toString(), Map.of(
                    "name", banManager.getNameFromUuid(entry.getKey()),
                    "hops", entry.getValue()));
        }
        return map;
    }
}
