package com.vention.cmsparser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Скачивает найденные документы, выполняет двухуровневую проверку на дубликаты
 * (по URL до скачивания и по SHA-256 хешу после загрузки во временный файл)
 * и сохраняет метаданные в {@link RegistryStore}.
 */
public class FileDownloader {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int MAX_RETRIES = 3;
    private static final long DOWNLOAD_DELAY_MS = 150;

    private static final Pattern CD_FILENAME_EXT_PATTERN = Pattern.compile("filename\\*=(?:UTF-8''|utf-8'')([^;\\r\\n]+)");
    private static final Pattern CD_FILENAME_PATTERN = Pattern.compile("filename=\"?([^\";\\r\\n]+)\"?");

    private final Path downloadRoot;
    private final Path tempDir;
    private final RegistryStore registry;
    private final HttpClient httpClient;

    /**
     * Инициализирует загрузчик, создаёт корневую папку загрузок и временную директорию {@code .tmp}.
     */
    public FileDownloader(Path downloadRoot, RegistryStore registry) throws IOException {
        this.downloadRoot = downloadRoot.toAbsolutePath().normalize();
        this.tempDir = this.downloadRoot.resolve(".tmp");
        this.registry = registry;
        Files.createDirectories(this.downloadRoot);
        Files.createDirectories(this.tempDir);

        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    /**
     * Скачивает документ, если его URL ещё не зарегистрирован, проверяет дубликат по SHA-256
     * и сохраняет уникальный файл с записью метаданных в {@code registry.json}.
     */
    public DownloadOutcome download(RecGovScraper.DiscoveredDocument doc) {
        String url = doc.url();
        // Быстрая проверка до сетевого запроса: если URL уже известен, повторно не качаем
        if (registry.containsUrl(url)) {
            return DownloadOutcome.skippedUrl();
        }

        Path tempFile = tempDir.resolve(UUID.randomUUID() + ".part");
        try {
            DownloadPayload payload = fetchWithRetries(url, tempFile);

            // Проверка дубликата по содержимому (на случай разных ссылок на один и тот же файл)
            Optional<DocumentRecord> existingByHash = registry.findBySha256(payload.sha256());
            if (existingByHash.isPresent()) {
                registry.addAliasUrl(payload.sha256(), url);
                registry.save();
                return DownloadOutcome.duplicateHash(existingByHash.get().localPath());
            }

            String rawFileName = resolveFileName(url, payload.contentDisposition());
            String safeFileName = UrlUtils.sanitizeFileName(rawFileName, 100);

            Path electionDir = downloadRoot.resolve(doc.election().folderName());
            Files.createDirectories(electionDir);

            Path targetFile = resolveUniqueTarget(electionDir, safeFileName);
            Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);

            String relativePath = downloadRoot.getParent() != null
                    ? downloadRoot.getParent().relativize(targetFile).toString().replace('\\', '/')
                    : targetFile.toString().replace('\\', '/');

            DocumentRecord record = new DocumentRecord(
                    url,
                    payload.sha256(),
                    payload.sizeBytes(),
                    payload.contentType(),
                    targetFile.getFileName().toString(),
                    relativePath,
                    doc.election().year(),
                    doc.election().date(),
                    doc.election().title(),
                    doc.election().url(),
                    doc.sectionTab(),
                    doc.itemTitle(),
                    doc.linkText(),
                    Instant.now(),
                    CmsStatus.PENDING,
                    null,
                    List.of()
            );

            registry.registerNew(record);
            registry.save();
            return DownloadOutcome.downloaded(relativePath);
        } catch (Exception e) {
            return DownloadOutcome.failed(e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Загружает файл во временный путь с общим таймаутом передачи, подсчитывает SHA-256 и повторяет попытки при сбоях.
     */
    private DownloadPayload fetchWithRetries(String rawUrl, Path tempFile) throws IOException, InterruptedException {
        IOException lastError = null;
        HttpRequest request = HttpRequest.newBuilder(UrlUtils.toSafeUri(rawUrl))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(90))
                .GET()
                .build();

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            Thread.sleep(DOWNLOAD_DELAY_MS);
            try {
                // BodyHandlers.ofFile применяет таймаут HttpRequest ко всей загрузке файла целиком
                HttpResponse<Path> response = httpClient.send(request, HttpResponse.BodyHandlers.ofFile(tempFile));
                int status = response.statusCode();
                if (status >= 400) {
                    Files.deleteIfExists(tempFile);
                    if (status < 500 && status != 408 && status != 429) {
                        throw new NonRetryableHttpException("HTTP " + status + " for " + rawUrl);
                    }
                    throw new IOException("HTTP " + status + " for " + rawUrl);
                }

                String contentType = response.headers().firstValue("Content-Type").orElse("");
                String contentDisposition = response.headers().firstValue("Content-Disposition").orElse("");

                long totalBytes = Files.size(tempFile);
                String sha256 = computeSha256(tempFile);
                return new DownloadPayload(sha256, totalBytes, contentType, contentDisposition);
            } catch (NonRetryableHttpException e) {
                throw e;
            } catch (IOException e) {
                lastError = e;
                Files.deleteIfExists(tempFile);
                if (attempt < MAX_RETRIES) {
                    Thread.sleep(500L * attempt);
                }
            }
        }
        throw lastError;
    }

    /**
     * Вычисляет SHA-256 хеш файла на диске без загрузки всего содержимого в память.
     */
    private static String computeSha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65_536];
            try (InputStream in = Files.newInputStream(file)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Алгоритм SHA-256 недоступен", e);
        }
    }

    /**
     * Определяет имя файла из заголовка {@code Content-Disposition} либо из пути URL.
     */
    private static String resolveFileName(String url, String contentDisposition) {
        if (contentDisposition != null && !contentDisposition.isBlank()) {
            Matcher extMatcher = CD_FILENAME_EXT_PATTERN.matcher(contentDisposition);
            if (extMatcher.find()) {
                return URLDecoder.decode(extMatcher.group(1), StandardCharsets.UTF_8);
            }
            Matcher matcher = CD_FILENAME_PATTERN.matcher(contentDisposition);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        String fromUrl = UrlUtils.extractFileNameFromUrl(url);
        try {
            return URLDecoder.decode(fromUrl, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return fromUrl;
        }
    }

    /**
     * Подбирает уникальное имя файла в папке кампании, если такой файл с другим хешем уже существует.
     */
    private static Path resolveUniqueTarget(Path dir, String fileName) {
        Path candidate = dir.resolve(fileName);
        if (!Files.exists(candidate)) {
            return candidate;
        }

        int dotIndex = fileName.lastIndexOf('.');
        String stem = dotIndex > 0 ? fileName.substring(0, dotIndex) : fileName;
        String ext = dotIndex > 0 ? fileName.substring(dotIndex) : "";

        int counter = 1;
        while (true) {
            Path next = dir.resolve(stem + "_" + counter + ext);
            if (!Files.exists(next)) {
                return next;
            }
            counter++;
        }
    }

    /**
     * Исключение для постоянных HTTP-ошибок (4xx кроме 408/429), которые не имеет смысла повторять.
     */
    private static final class NonRetryableHttpException extends IOException {
        NonRetryableHttpException(String message) {
            super(message);
        }
    }

    private record DownloadPayload(
            String sha256,
            long sizeBytes,
            String contentType,
            String contentDisposition
    ) {
    }

    /**
     * Итоговый статус обработки одного документа.
     */
    public enum Status {
        /** Файл успешно скачан и сохранён как новый. */
        DOWNLOADED,
        /** Ссылка уже присутствовала в реестре, скачивание пропущено. */
        SKIPPED_URL,
        /** Найден дубликат по SHA-256, добавлен алиас без дублирования файла на диске. */
        DUPLICATE_HASH,
        /** Ошибка при скачивании или сохранении. */
        FAILED
    }

    /**
     * Результат обработки документа загрузчиком.
     */
    public record DownloadOutcome(Status status, String detail) {
        static DownloadOutcome downloaded(String path) {
            return new DownloadOutcome(Status.DOWNLOADED, path);
        }

        static DownloadOutcome skippedUrl() {
            return new DownloadOutcome(Status.SKIPPED_URL, "");
        }

        static DownloadOutcome duplicateHash(String existingPath) {
            return new DownloadOutcome(Status.DUPLICATE_HASH, existingPath);
        }

        static DownloadOutcome failed(String reason) {
            return new DownloadOutcome(Status.FAILED, reason);
        }
    }
}
