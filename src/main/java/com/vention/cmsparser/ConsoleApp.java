package com.vention.cmsparser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Интерактивное консольное меню для просмотра скачанных и доступных выборов,
 * проверки ссылок и запуска выборочного или полного скачивания документов.
 */
public class ConsoleApp {

    private final String targetUrl;
    private final RegistryStore registry;
    private final RecGovScraper scraper;
    private final FileDownloader fileDownloader;
    private final BufferedReader in;
    private final PrintStream out;

    private List<RecGovScraper.ElectionInfo> cachedElections;

    /**
     * Создаёт консольное приложение со стандартным вводом/выводом.
     */
    public ConsoleApp(
            String targetUrl,
            RegistryStore registry,
            RecGovScraper scraper,
            FileDownloader fileDownloader
    ) {
        this(
                targetUrl,
                registry,
                scraper,
                fileDownloader,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                System.out
        );
    }

    /**
     * Создаёт консольное приложение с явно заданными потоками ввода и вывода.
     */
    public ConsoleApp(
            String targetUrl,
            RegistryStore registry,
            RecGovScraper scraper,
            FileDownloader fileDownloader,
            BufferedReader in,
            PrintStream out
    ) {
        this.targetUrl = targetUrl;
        this.registry = registry;
        this.scraper = scraper;
        this.fileDownloader = fileDownloader;
        this.in = in;
        this.out = out;
    }

    /**
     * Запускает интерактивный цикл консольного меню до выбора пункта «Выход».
     */
    public void runInteractive() throws IOException {
        while (true) {
            printMenu();
            String choice = readLine("Выберите действие: ");
            if (choice == null) {
                return;
            }
            try {
                switch (choice.trim()) {
                    case "1" -> showDownloadedElections();
                    case "2" -> showAvailableElectionsOnSite();
                    case "3" -> downloadSelectedElections();
                    case "4" -> downloadAll(-1);
                    case "5" -> showRegistryStats();
                    case "0" -> {
                        out.println("Выход.");
                        return;
                    }
                    default -> out.println("Неизвестная команда. Введите цифру от 0 до 5.");
                }
            } catch (Exception e) {
                System.err.printf("[ERROR] Ошибка выполнения команды: %s%n", e.getMessage());
            }
        }
    }

    /**
     * Скачивает документы по всем (или первым {@code maxElections}) кампаниям без интерактивного меню.
     */
    public void downloadAll(int maxElections) throws IOException {
        List<RecGovScraper.ElectionInfo> elections = ensureElectionsLoaded(true);
        int limit = maxElections > 0 ? Math.min(maxElections, elections.size()) : elections.size();
        downloadElections(elections.subList(0, limit));
    }

    /**
     * Печатает главное меню управления в консоль.
     */
    private void printMenu() {
        out.println();
        out.println("============================================================");
        out.printf("Управление загрузчиком ЦИК РБ | В реестре: %d | Ожидают CMS: %d%n",
                registry.size(), registry.getPendingForCms().size());
        out.println("============================================================");
        out.println("1. Посмотреть, по каким выборам уже скачаны документы");
        out.println("2. Посмотреть список выборов на сайте (что можно скачать)");
        out.println("3. Скачать документы по выбранным кампаниям (по номеру)");
        out.println("4. Скачать документы по ВСЕМ выборам");
        out.println("5. Подробная статистика реестра (для CMS)");
        out.println("0. Выход");
    }

    /**
     * Выводит список кампаний, по которым уже есть скачанные документы в {@code registry.json},
     * и позволяет раскрыть список файлов внутри выбранной кампании.
     */
    private void showDownloadedElections() throws IOException {
        List<RegistryStore.ElectionSummary> summaries = registry.getElectionSummaries();
        if (summaries.isEmpty()) {
            out.println("\nВ реестре пока нет ни одного скачанного документа.");
            return;
        }

        out.println("\n--- Выборы, по которым уже скачаны документы ---");
        for (int i = 0; i < summaries.size(); i++) {
            RegistryStore.ElectionSummary s = summaries.get(i);
            out.printf("%2d. [%s] %s — %d док. (%s) | CMS: PENDING=%d, UPLOADED=%d, FAILED=%d%n",
                    i + 1,
                    safeText(s.electionYear(), "-"),
                    safeText(s.electionTitle(), s.electionUrl()),
                    s.totalDocs(),
                    formatSize(s.totalBytes()),
                    s.pendingCount(),
                    s.uploadedCount(),
                    s.failedCount());
        }

        String input = readLine("\nВведите номер для просмотра списка документов (или Enter для возврата): ");
        if (input == null || input.isBlank()) {
            return;
        }
        int idx = parseSingleIndex(input, summaries.size());
        if (idx == -1) {
            out.println("Некорректный номер.");
            return;
        }

        RegistryStore.ElectionSummary selected = summaries.get(idx);
        List<DocumentRecord> docs = registry.getDocumentsByElectionUrl(selected.electionUrl());
        out.printf("%nДокументы кампании [%s] %s (%d шт.):%n",
                safeText(selected.electionYear(), "-"), selected.electionTitle(), docs.size());
        for (int i = 0; i < docs.size(); i++) {
            DocumentRecord d = docs.get(i);
            out.printf("  %3d. [%s] (%s) %s — %s%n",
                    i + 1,
                    d.cmsStatus(),
                    safeText(d.sectionTab(), "Основное"),
                    d.fileName(),
                    formatSize(d.sizeBytes()));
        }
    }

    /**
     * Загружает с сайта перечень выборов, отмечает уже скачанные в реестре
     * и позволяет предварительно просмотреть ссылки конкретной кампании без скачивания.
     */
    private void showAvailableElectionsOnSite() throws IOException {
        List<RecGovScraper.ElectionInfo> elections = ensureElectionsLoaded(false);
        printAvailableElectionsList(elections);

        String input = readLine(
                "\nВведите номер кампании для проверки ссылок на сайте, 'r' чтобы обновить список, или Enter для возврата: ");
        if (input == null || input.isBlank()) {
            return;
        }
        if ("r".equalsIgnoreCase(input.trim())) {
            elections = ensureElectionsLoaded(true);
            printAvailableElectionsList(elections);
            return;
        }

        int idx = parseSingleIndex(input, elections.size());
        if (idx == -1) {
            out.println("Некорректный номер.");
            return;
        }

        RecGovScraper.ElectionInfo election = elections.get(idx);
        out.printf("%nСканирую ссылки (без скачивания): %s (%s)...%n", election.title(), election.year());
        List<RecGovScraper.DiscoveredDocument> discovered = scraper.discoverDocumentsForElection(election);
        long alreadyDownloaded = discovered.stream()
                .filter(d -> registry.containsUrl(d.url()))
                .count();
        long newLinks = discovered.size() - alreadyDownloaded;

        out.printf("Найдено ссылок: %d | Уже в реестре: %d | Доступно новых: %d%n",
                discovered.size(), alreadyDownloaded, newLinks);
        for (int i = 0; i < discovered.size(); i++) {
            RecGovScraper.DiscoveredDocument doc = discovered.get(i);
            String mark = registry.containsUrl(doc.url()) ? "[СКАЧАН]" : "[НОВЫЙ] ";
            out.printf("  %3d. %s (%s) %s -> %s%n",
                    i + 1,
                    mark,
                    safeText(doc.sectionTab(), "Основное"),
                    safeText(doc.linkText(), UrlUtils.extractFileNameFromUrl(doc.url())),
                    doc.url());
        }
    }

    /**
     * Позволяет выбрать одну или несколько кампаний по номерам (например: {@code 5} или {@code 5,6,8-10})
     * и скачать по ним новые документы.
     */
    private void downloadSelectedElections() throws IOException {
        List<RecGovScraper.ElectionInfo> elections = ensureElectionsLoaded(false);
        printAvailableElectionsList(elections);

        String input = readLine(
                "\nВведите номера кампаний для скачивания (например: 5 или 5,6,8-10), или Enter для отмены: ");
        if (input == null || input.isBlank()) {
            return;
        }

        List<Integer> indices = parseIndexSelection(input, elections.size());
        if (indices.isEmpty()) {
            out.println("Не удалось распознать ни одного корректного номера.");
            return;
        }

        List<RecGovScraper.ElectionInfo> selected = new ArrayList<>();
        for (int idx : indices) {
            selected.add(elections.get(idx));
        }
        downloadElections(selected);
    }

    /**
     * Выводит подробную сводку по состоянию реестра {@code registry.json} и готовности к выгрузке в CMS.
     */
    private void showRegistryStats() {
        List<DocumentRecord> all = registry.getAllDocuments();
        long pending = all.stream().filter(d -> d.cmsStatus() == CmsStatus.PENDING).count();
        long uploaded = all.stream().filter(d -> d.cmsStatus() == CmsStatus.UPLOADED).count();
        long failed = all.stream().filter(d -> d.cmsStatus() == CmsStatus.FAILED).count();
        long totalBytes = all.stream().mapToLong(DocumentRecord::sizeBytes).sum();
        long aliasCount = all.stream().mapToLong(d -> d.aliasUrls().size()).sum();

        out.println("\n--- Статистика реестра (registry.json) ---");
        out.println("Уникальных документов: " + all.size());
        out.println("Суммарный размер:      " + formatSize(totalBytes));
        out.println("Дублей по ссылкам:     " + aliasCount + " (сохранены как aliasUrls)");
        out.println("Кампаний в реестре:    " + registry.getElectionSummaries().size());
        out.println("CMS PENDING:           " + pending);
        out.println("CMS UPLOADED:          " + uploaded);
        out.println("CMS FAILED:            " + failed);
    }

    /**
     * Выполняет обход переданного списка избирательных кампаний, скачивает новые файлы
     * с дедупликацией по URL и SHA-256 и выводит итоговую статистику.
     */
    private void downloadElections(List<RecGovScraper.ElectionInfo> elections) {
        int totalDiscovered = 0;
        int downloaded = 0;
        int skippedByUrl = 0;
        int duplicateByHash = 0;
        int failed = 0;

        for (int i = 0; i < elections.size(); i++) {
            RecGovScraper.ElectionInfo election = elections.get(i);
            out.printf("%n[%d/%d] %s (%s) -> %s%n",
                    i + 1, elections.size(), election.title(), election.year(), election.url());

            List<RecGovScraper.DiscoveredDocument> docs;
            try {
                docs = scraper.discoverDocumentsForElection(election);
            } catch (Exception e) {
                System.err.printf("  [ERROR] Ошибка сканирования кампании: %s%n", e.getMessage());
                continue;
            }

            out.printf("  Найдено ссылок на документы: %d%n", docs.size());
            totalDiscovered += docs.size();

            for (int d = 0; d < docs.size(); d++) {
                RecGovScraper.DiscoveredDocument doc = docs.get(d);
                if (!registry.containsUrl(doc.url())) {
                    out.printf("  [%d/%d] Скачиваю: %s%n", d + 1, docs.size(), doc.url());
                    out.flush();
                }
                FileDownloader.DownloadOutcome outcome = fileDownloader.download(doc);
                switch (outcome.status()) {
                    case DOWNLOADED -> {
                        downloaded++;
                        out.printf("  [NEW] %s -> %s%n", doc.url(), outcome.detail());
                    }
                    case SKIPPED_URL -> skippedByUrl++;
                    case DUPLICATE_HASH -> {
                        duplicateByHash++;
                        out.printf("  [DUP SHA-256] %s (совпадает с %s)%n", doc.url(), outcome.detail());
                    }
                    case FAILED -> {
                        failed++;
                        System.err.printf("  [FAIL] %s: %s%n", doc.url(), outcome.detail());
                    }
                }
            }
        }

        out.println("\n=== Итоги выполнения ===");
        out.println("Обработано кампаний:      " + elections.size());
        out.println("Найдено ссылок:           " + totalDiscovered);
        out.println("Скачано новых файлов:     " + downloaded);
        out.println("Пропущено (известный URL): " + skippedByUrl);
        out.println("Дубликатов (SHA-256):     " + duplicateByHash);
        out.println("Ошибок скачивания:        " + failed);
        out.println("Всего в реестре:          " + registry.size());
        out.println("Ожидают загрузки в CMS:   " + registry.getPendingForCms().size());
    }

    /**
     * Загружает список выборов с сайта при первом обращении или принудительном обновлении.
     */
    private List<RecGovScraper.ElectionInfo> ensureElectionsLoaded(boolean forceRefresh) throws IOException {
        if (cachedElections == null || forceRefresh) {
            out.println("Загружаю список выборов с сайта: " + targetUrl);
            cachedElections = scraper.fetchElections(targetUrl);
            out.printf("Найдено кампаний: %d%n", cachedElections.size());
        }
        return cachedElections;
    }

    /**
     * Печатает таблицу доступных на сайте выборов с отметкой о наличии скачанных документов в реестре.
     */
    private void printAvailableElectionsList(List<RecGovScraper.ElectionInfo> elections) {
        Map<String, Integer> downloadedByUrl = registry.getElectionSummaries().stream()
                .collect(Collectors.toMap(
                        RegistryStore.ElectionSummary::electionUrl,
                        RegistryStore.ElectionSummary::totalDocs,
                        Integer::sum
                ));

        out.println("\n--- Выборы на сайте ЦИК РБ ---");
        for (int i = 0; i < elections.size(); i++) {
            RecGovScraper.ElectionInfo e = elections.get(i);
            int count = downloadedByUrl.getOrDefault(e.url(), 0);
            String status = count > 0 ? "[скачано: " + count + "]" : "[не скачано]";
            out.printf("%2d. %-16s | [%s] %-14s | %s%n",
                    i + 1,
                    status,
                    safeText(e.year(), "-"),
                    safeText(e.date(), ""),
                    e.title());
        }
    }

    /**
     * Разбирает одиночный 1-based номер элемента в 0-based индекс или возвращает {@code -1}.
     */
    static int parseSingleIndex(String raw, int maxSize) {
        try {
            int num = Integer.parseInt(raw.trim());
            if (num >= 1 && num <= maxSize) {
                return num - 1;
            }
        } catch (NumberFormatException ignored) {
        }
        return -1;
    }

    /**
     * Разбирает строку выбора номеров форматов {@code "5"}, {@code "1,3,5"} или {@code "2-6"} в список 0-based индексов.
     */
    static List<Integer> parseIndexSelection(String raw, int maxSize) {
        Set<Integer> result = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        for (String part : raw.split(",")) {
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            int dash = token.indexOf('-');
            if (dash > 0) {
                try {
                    int from = Integer.parseInt(token.substring(0, dash).trim());
                    int to = Integer.parseInt(token.substring(dash + 1).trim());
                    int start = Math.max(1, Math.min(from, to));
                    int end = Math.min(maxSize, Math.max(from, to));
                    for (int i = start; i <= end; i++) {
                        result.add(i - 1);
                    }
                } catch (NumberFormatException ignored) {
                }
            } else {
                int idx = parseSingleIndex(token, maxSize);
                if (idx != -1) {
                    result.add(idx);
                }
            }
        }
        return new ArrayList<>(result);
    }

    private String readLine(String prompt) throws IOException {
        out.print(prompt);
        out.flush();
        return in.readLine();
    }

    private static String safeText(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " Б";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format("%.1f КБ", kb);
        }
        return String.format("%.2f МБ", kb / 1024.0);
    }
}
