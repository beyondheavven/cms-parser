package com.agdt.cmsparser.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * HTTP-клиент REST API Payload CMS ({@code /api/<collection>}).
 * Авторизация — заголовок {@code Authorization: JWT <token>}; токен берётся из входа
 * ({@code POST /api/users/login}) или из cookie {@code payload-token} браузера.
 */
public class PayloadClient implements CmsApi {

    private static final int ERROR_BODY_LIMIT = 1500;

    private final CmsConfig config;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private String token;

    /**
     * Создаёт клиент без авторизации; перед изменениями нужно вызвать {@link #login} или {@link #useToken}.
     */
    public PayloadClient(CmsConfig config) {
        this.config = config;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    /**
     * Входит по логину и паролю пользователя CMS и запоминает токен.
     */
    public void login(String email, char[] password) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        body.put("email", email);
        body.put("password", new String(password));
        JsonNode res = send(HttpRequest.newBuilder(uri("/" + config.users() + "/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8)));
        JsonNode t = res.get("token");
        if (t == null || t.asText().isBlank()) {
            throw new IOException("CMS не вернула токен при входе");
        }
        this.token = t.asText();
    }

    /**
     * Использует готовый токен (значение cookie {@code payload-token} из браузера).
     */
    public void useToken(String jwt) {
        this.token = jwt == null ? null : jwt.trim();
    }

    /**
     * Проверяет токен: возвращает email текущего пользователя или бросает исключение.
     */
    public String whoAmI() throws IOException {
        JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/" + config.users() + "/me"))).GET());
        JsonNode user = res.get("user");
        if (user == null || user.isNull()) {
            throw new IOException("Токен не принят CMS (users/me вернул пустого пользователя)");
        }
        return user.path("email").asText("?");
    }

    @Override
    public List<JsonNode> find(String collection, Map<String, String> where, int limit, int depth, boolean draft)
            throws IOException {
        StringBuilder q = new StringBuilder("?limit=").append(limit).append("&depth=").append(depth);
        if (draft) {
            q.append("&draft=true");
        }
        for (Map.Entry<String, String> e : where.entrySet()) {
            q.append('&').append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/" + collection + q))).GET());
        List<JsonNode> docs = new ArrayList<>();
        res.path("docs").forEach(docs::add);
        return docs;
    }

    @Override
    public List<JsonNode> findAll(String collection, Map<String, String> where, int depth) throws IOException {
        List<JsonNode> all = new ArrayList<>();
        for (int page = 1; page <= 1000; page++) {
            StringBuilder q = new StringBuilder("?limit=200&page=").append(page).append("&depth=").append(depth);
            for (Map.Entry<String, String> e : where.entrySet()) {
                q.append('&').append(enc(e.getKey())).append('=').append(enc(e.getValue()));
            }
            JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/" + collection + q))).GET());
            res.path("docs").forEach(all::add);
            if (!res.path("hasNextPage").asBoolean(false)) {
                break;
            }
        }
        return all;
    }

    @Override
    public List<String> collectionSlugs() throws IOException {
        JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/access"))).GET());
        List<String> slugs = new ArrayList<>();
        res.path("collections").fieldNames().forEachRemaining(slugs::add);
        return slugs;
    }

    @Override
    public JsonNode findById(String collection, long id, int depth, boolean draft) throws IOException {
        String q = "?depth=" + depth + (draft ? "&draft=true" : "");
        try {
            return send(authorized(HttpRequest.newBuilder(uri("/" + collection + "/" + id + q))).GET());
        } catch (CmsHttpException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public JsonNode create(String collection, ObjectNode body) throws IOException {
        JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/" + collection + "?depth=0")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8)));
        return res.has("doc") ? res.get("doc") : res;
    }

    @Override
    public JsonNode update(String collection, long id, ObjectNode body) throws IOException {
        JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/" + collection + "/" + id + "?depth=0")))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8)));
        return res.has("doc") ? res.get("doc") : res;
    }

    @Override
    public JsonNode upload(String collection, Path file, String fileName, String mimeType, ObjectNode data)
            throws IOException {
        String boundary = "----cmsparser" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        // Остальные поля Payload принимает JSON-строкой в части «_payload»
        writePart(body, boundary, "Content-Disposition: form-data; name=\"_payload\"\r\n"
                + "Content-Type: application/json; charset=UTF-8\r\n\r\n");
        body.write(mapper.writeValueAsBytes(data));
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        writePart(body, boundary, "Content-Disposition: form-data; name=\"file\"; filename=\""
                + fileName.replace("\"", "") + "\"; filename*=UTF-8''" + enc(fileName).replace("+", "%20") + "\r\n"
                + "Content-Type: " + (mimeType == null || mimeType.isBlank() ? "application/octet-stream" : mimeType)
                + "\r\n\r\n");
        body.write(Files.readAllBytes(file));
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        JsonNode res = send(authorized(HttpRequest.newBuilder(uri("/" + collection + "?depth=0")))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofMinutes(5))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())));
        return res.has("doc") ? res.get("doc") : res;
    }

    private static void writePart(ByteArrayOutputStream out, String boundary, String headers) throws IOException {
        out.write(("--" + boundary + "\r\n" + headers).getBytes(StandardCharsets.UTF_8));
    }

    private HttpRequest.Builder authorized(HttpRequest.Builder b) {
        b.header("Accept", "application/json");
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "JWT " + token);
        }
        return b.timeout(Duration.ofSeconds(60));
    }

    private JsonNode send(HttpRequest.Builder builder) throws IOException {
        HttpResponse<String> res;
        try {
            res = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Запрос к CMS прерван", e);
        }
        String body = res.body() == null ? "" : res.body();
        if (res.statusCode() >= 400) {
            String shortBody = body.length() > ERROR_BODY_LIMIT ? body.substring(0, ERROR_BODY_LIMIT) + "…" : body;
            throw new CmsHttpException(res.statusCode(),
                    res.request().method() + " " + res.uri().getPath() + " → HTTP " + res.statusCode() + ": " + shortBody);
        }
        return body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
    }

    private URI uri(String pathAndQuery) {
        return URI.create(config.apiBase() + pathAndQuery);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /**
     * Ошибка HTTP от CMS с кодом ответа.
     */
    public static final class CmsHttpException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;

        CmsHttpException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
