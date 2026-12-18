package com.agdt.cmsparser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Интерактивное консольное меню для просмотра скачанных и доступных выборов,
 * запуска выборочного или полного скачивания документов, экспорта/импорта CSV для CMS,
 * проверки целостности файлов и полной очистки загрузок.
 */
public class ConsoleApp {

    private final String targetUrl;
    private final RegistryStore registry;
    private final RecGovScraper scraper;
    private final FileDownloader fileDownloader;
    private final CmsManifest cmsManifest;
    private final BufferedReader in;
    private final PrintStream out;

    private List<RecGovScraper.ElectionInfo> cachedElections;

    private com.agdt.cmsparser.cms.CmsMenu cmsMenu;

    /**
     * Создаёт консольное приложение со стандартным вводом/выводом.
     */
    public ConsoleApp(
            String targetUrl,
            RegistryStore registry,
            RecGovScraper scraper,
            FileDownloader fileDownloader,
            CmsManifest cmsManifest
    ) {
        this(
                targetUrl,
                registry,
                scraper,
                fileDownloader,
                cmsManifest,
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
            CmsManifest cmsManifest,
            BufferedReader in,
            PrintStream out
    ) {
        this.targetUrl = targetUrl;
        this.registry = registry;
        this.scraper = scraper;
        this.fileDownloader = fileDownloader;
        this.cmsManifest = cmsManifest;
        this.in = in;
        this.out = out;
    }

    /**
     * Обновляет реестр: по желанию пересканирует старый сайт (докачивает новые документы, пересобирает места
     * публикации), затем сверяет статусы с тем, что фактически есть в CMS.
     */
    private void syncWithCms() throws IOException {
        if (cmsMenu == null) {
            out.println("Работа с CMS не настроена.");
            return;
        }
        String answer = readLine("Сначала пересканировать старый сайт и докачать новые документы? (y/N): ");
        if (answer != null && answer.trim().equalsIgnoreCase("y")) {
            downloadAll(-1);
        }
        cmsMenu.sync(in, out);
    }

    /**
     * Находит кампании, где на старом сайте ссылки подписаны «.DOC»/«.PDF», пересканирует их (название берётся
     * из текста рядом со ссылкой), затем заменяет такие названия на страницах CMS.
     */
    private void fixDocumentNames() throws IOException {
        if (cmsMenu == null) {
            out.println("Работа с CMS не настроена.");
            return;
        }
        Map<String, RecGovScraper.ElectionInfo> affected = new java.util.LinkedHashMap<>();
        for (DocumentRecord d : registry.getAllDocuments()) {
            for (Placement p : d.placements()) {
                if (RecGovScraper.isGenericLinkText(p.linkText())) {
                    affected.putIfAbsent(p.electionUrl(), new RecGovScraper.ElectionInfo(
                            p.electionYear(), p.electionDate(), p.electionTitle(), p.electionUrl()));
                }
            }
        }
        if (affected.isEmpty()) {
            out.println("\nВ реестре нет документов с названиями вида «.DOC»/«.PDF» — пересканирование не нужно.");
        } else {
            out.printf("%nКампаний с названиями «.DOC»/«.PDF»: %d — пересканирую их на старом сайте:%n", affected.size());
            affected.values().forEach(e -> out.printf("  [%s] %s%n", e.year(), e.title()));
            downloadElections(new ArrayList<>(affected.values()));
        }
        List<String> urls = registry.getElectionSummaries().stream()
                .map(RegistryStore.ElectionSummary::electionUrl).toList();
        cmsMenu.fixNames(urls, in, out, true);
    }

    /**
     * Подключает пункт меню переноса в CMS.
     */
    public void setCmsMenu(com.agdt.cmsparser.cms.CmsMenu cmsMenu) {
        this.cmsMenu = cmsMenu;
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
                    case "6" -> exportForCmsInteractive();
                    case "7" -> importCmsStatusesInteractive();
                    case "8" -> verifyFiles(true);
                    case "9" -> purgeAllInteractive();
                    case "11" -> syncWithCms();
                    case "13" -> fixDocumentNames();
                    case "12" -> {
                        if (cmsMenu == null) {
                            out.println("Работа с CMS не настроена.");
                        } else {
                            cmsMenu.dedupe(in, out, true);
                        }
                    }
                    case "10" -> {
                        if (cmsMenu == null) {
                            out.println("Перенос в CMS не настроен.");
                        } else {
                            cmsMenu.runInteractive(in, out);
                        }
                    }
                    case "0" -> {
                        out.println("Выход.");
                        return;
                    }
                    default -> out.println("Неизвестная команда. Введите число от 0 до 13.");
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
        out.printf("Управление загрузчиком ЦИК РБ | Файлов: %d | Размещений: %d | Ожидают CMS: %d%n",
                registry.size(), registry.placementCount(),
                registry.getPlacements(null, CmsStatus.PENDING).size());
        out.println("============================================================");
        out.println("1. Посмотреть, по каким выборам уже скачаны документы");
        out.println("2. Посмотреть список выборов на сайте (что можно скачать)");
        out.println("3. Скачать документы по выбранным кампаниям (по номеру)");
        out.println("4. Скачать документы по ВСЕМ выборам");
        out.println("5. Подробная статистика реестра (для CMS)");
        out.println("6. Экспорт документов для CMS в CSV");
        out.println("7. Импорт статусов CMS из заполненного CSV");
        out.println("8. Проверить целостность скачанных файлов (и восстановить битые)");
        out.println("9. Удалить ВСЕ скачанные документы и очистить реестр");
        out.println("10. Перенести кампании в CMS (новый сайт)");
        out.println("11. Обновить реестр: пересканировать старый сайт и сверить с CMS");
        out.println("12. Найти и убрать дубли разделов на страницах кампаний в CMS");
        out.println("13. Исправить названия документов «.DOC»/«.PDF» в CMS");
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
        List<RegistryStore.PlacedDocument> docs = registry.getDocumentsByElectionUrl(selected.electionUrl());
        out.printf("%nДокументы кампании [%s] %s (%d шт.):%n",
                safeText(selected.electionYear(), "-"), selected.electionTitle(), docs.size());
        for (int i = 0; i < docs.size(); i++) {
            RegistryStore.PlacedDocument pd = docs.get(i);
            Placement p = pd.placement();
            out.printf("  %3d. [%s] (%s / %s) %s — %s%n",
                    i + 1,
                    p.cmsStatus(),
                    safeText(p.sectionTab(), "Основное"),
                    safeText(p.itemTitle(), "-"),
                    safeText(p.linkText(), pd.document().fileName()),
                    formatSize(pd.document().sizeBytes()));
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
        long totalBytes = all.stream().mapToLong(DocumentRecord::sizeBytes).sum();
        long aliasCount = all.stream().mapToLong(d -> d.aliasUrls().size()).sum();
        long multiPlaced = all.stream().filter(d -> d.placements().size() > 1).count();

        out.println("\n--- Статистика реестра (registry.json) ---");
        out.println("Уникальных файлов:          " + all.size());
        out.println("Размещений (карточек CMS):  " + registry.placementCount());
        out.println("Файлов в нескольких местах: " + multiPlaced);
        out.println("Суммарный размер:           " + formatSize(totalBytes));
        out.println("Дублей по ссылкам:          " + aliasCount + " (сохранены как aliasUrls)");
        out.println("Кампаний в реестре:         " + registry.getElectionSummaries().size());
        out.println("CMS PENDING (размещений):   " + registry.getPlacements(null, CmsStatus.PENDING).size());
        out.println("CMS UPLOADED (размещений):  " + registry.getPlacements(null, CmsStatus.UPLOADED).size());
        out.println("CMS FAILED (размещений):    " + registry.getPlacements(null, CmsStatus.FAILED).size());
    }

    /**
     * Выгружает размещения в CSV для заведения в CMS: все ожидающие или только по одной кампании.
     */
    private void exportForCmsInteractive() throws IOException {
        List<RegistryStore.ElectionSummary> summaries = registry.getElectionSummaries();
        if (summaries.isEmpty()) {
            out.println("\nРеестр пуст — экспортировать нечего.");
            return;
        }
        out.println("\nЧто выгрузить?");
        out.println("  1. Все ожидающие (PENDING) и с ошибкой (FAILED)");
        out.println("  2. Ожидающие по одной кампании");
        out.println("  3. Вообще всё (включая уже UPLOADED)");
        String mode = readLine("Выбор (Enter — отмена): ");
        if (mode == null || mode.isBlank()) {
            return;
        }
        switch (mode.trim()) {
            case "1" -> exportPending(null, "pending");
            case "2" -> {
                for (int i = 0; i < summaries.size(); i++) {
                    RegistryStore.ElectionSummary s = summaries.get(i);
                    out.printf("%2d. [%s] %s — ожидают: %d%n",
                            i + 1, safeText(s.electionYear(), "-"), s.electionTitle(), s.pendingCount() + s.failedCount());
                }
                int idx = parseSingleIndex(safeText(readLine("Номер кампании: "), ""), summaries.size());
                if (idx == -1) {
                    out.println("Некорректный номер.");
                    return;
                }
                RegistryStore.ElectionSummary s = summaries.get(idx);
                exportPending(s.electionUrl(), s.electionYear() + "_" + UrlUtils.extractFileNameFromUrl(s.electionUrl()));
            }
            case "3" -> {
                Path file = cmsManifest.exportPlacements(registry.getPlacements(null), "all");
                out.printf("Выгружено размещений: %d -> %s%n", registry.placementCount(), file.toAbsolutePath());
            }
            default -> out.println("Неизвестный вариант.");
        }
    }

    /**
     * Выгружает ожидающие (PENDING/FAILED) размещения в CSV без вопросов; используется и из CLI ({@code --export}).
     *
     * @param electionUrl кампания или {@code null} для всех
     */
    public void exportPending(String electionUrl, String label) throws IOException {
        List<RegistryStore.PlacedDocument> toExport =
                registry.getPlacements(electionUrl, CmsStatus.PENDING, CmsStatus.FAILED);
        if (toExport.isEmpty()) {
            out.println("Нет документов, ожидающих загрузки в CMS.");
            return;
        }
        Path file = cmsManifest.exportPlacements(toExport, label);
        out.printf("Выгружено размещений: %d -> %s%n", toExport.size(), file.toAbsolutePath());
        out.println("Заполните колонки cmsStatus (UPLOADED/FAILED) и cmsId, затем выполните импорт (пункт 7).");
    }

    /**
     * Импортирует статусы CMS из заполненного CSV-файла.
     */
    private void importCmsStatusesInteractive() throws IOException {
        Optional<Path> latest = findLatestExport();
        String prompt = latest
                .map(p -> "Путь к CSV (Enter — последний экспорт " + p.getFileName() + "): ")
                .orElse("Путь к CSV: ");
        String input = readLine(prompt);
        if (input == null) {
            return;
        }
        Path file;
        if (input.isBlank()) {
            if (latest.isEmpty()) {
                out.println("Путь не указан.");
                return;
            }
            file = latest.get();
        } else {
            file = Path.of(input.trim().replace("\"", ""));
        }
        if (!Files.isRegularFile(file)) {
            out.println("Файл не найден: " + file.toAbsolutePath());
            return;
        }
        CmsManifest.ImportResult result = cmsManifest.importStatuses(file);
        out.println("\n--- Импорт статусов CMS ---");
        out.println("Обновлено:            " + result.updated());
        out.println("Без изменений:        " + result.unchanged());
        out.println("Не найдено в реестре: " + result.unknownKeys().size());
        out.println("Строк с ошибками:     " + result.invalidRows().size());
        result.invalidRows().stream().limit(20).forEach(r -> out.println("  " + r));
        result.unknownKeys().stream().limit(20).forEach(k -> out.println("  неизвестный ключ: " + k));
    }

    /**
     * Проверяет, что все файлы из реестра лежат на диске и не повреждены; по желанию перекачивает проблемные.
     *
     * @param interactive спрашивать ли про восстановление
     * @return количество проблемных файлов, оставшихся после проверки
     */
    public int verifyFiles(boolean interactive) throws IOException {
        List<DocumentRecord> all = registry.getAllDocuments();
        out.printf("%nПроверяю %d файлов...%n", all.size());
        List<DocumentRecord> broken = new ArrayList<>();
        for (DocumentRecord d : all) {
            Optional<String> problem = fileDownloader.verify(d);
            if (problem.isPresent()) {
                broken.add(d);
                out.printf("  [ПРОБЛЕМА] %s — %s%n", d.localPath(), problem.get());
            }
        }
        if (broken.isEmpty()) {
            out.println("Все файлы на месте и совпадают с реестром.");
            return 0;
        }
        out.printf("Проблемных файлов: %d из %d%n", broken.size(), all.size());
        if (!interactive) {
            return broken.size();
        }
        String answer = readLine("Перекачать проблемные файлы с сайта? (y/N): ");
        if (answer == null || !answer.trim().equalsIgnoreCase("y")) {
            return broken.size();
        }
        int left = 0;
        for (DocumentRecord d : broken) {
            FileDownloader.DownloadOutcome outcome = fileDownloader.restore(d);
            if (outcome.status() == Status.DOWNLOADED) {
                out.printf("  [OK] %s%n", d.localPath());
            } else {
                left++;
                System.err.printf("  [FAIL] %s: %s%n", d.localPath(), outcome.detail());
            }
        }
        out.printf("Восстановлено: %d, осталось проблемных: %d%n", broken.size() - left, left);
        return left;
    }

    /**
     * Удаляет все скачанные файлы и очищает реестр после явного подтверждения словом УДАЛИТЬ.
     */
    private void purgeAllInteractive() throws IOException {
        int uploaded = registry.getPlacements(null, CmsStatus.UPLOADED).size();
        out.println("\n!!! ВНИМАНИЕ !!!");
        out.printf("Будут безвозвратно удалены все файлы в %s (%d док., %s)%n",
                fileDownloader.getDownloadRoot(),
                registry.size(),
                formatSize(registry.getAllDocuments().stream().mapToLong(DocumentRecord::sizeBytes).sum()));
        out.println("и очищен registry.json — вместе со статусами загрузки в CMS.");
        if (uploaded > 0) {
            out.printf("В реестре %d размещений уже отмечены как UPLOADED — эта информация будет потеряна.%n", uploaded);
            out.println("Рекомендуется сначала сделать экспорт (пункт 6, вариант 3).");
        }
        String confirm = readLine("Для подтверждения введите УДАЛИТЬ: ");
        if (confirm == null || !"УДАЛИТЬ".equals(confirm.trim())) {
            out.println("Отменено, ничего не удалено.");
            return;
        }
        FileDownloader.PurgeResult result = purgeAll();
        out.printf("Удалено файлов: %d (%s). Реестр очищен.%n",
                result.deletedFiles(), formatSize(result.deletedBytes()));
    }

    /**
     * Удаляет все скачанные файлы и очищает реестр без подтверждения.
     */
    public FileDownloader.PurgeResult purgeAll() throws IOException {
        FileDownloader.PurgeResult result = fileDownloader.purgeAllDownloads();
        registry.clear();
        registry.save();
        return result;
    }

    private Optional<Path> findLatestExport() {
        Path dir = cmsManifest.getExportDir();
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }
        try (var files = Files.list(dir)) {
            return files
                    .filter(f -> f.getFileName().toString().endsWith(".csv"))
                    .max((a, b) -> {
                        try {
                            return Files.getLastModifiedTime(a).compareTo(Files.getLastModifiedTime(b));
                        } catch (IOException e) {
                            return 0;
                        }
                    });
        } catch (IOException e) {
            return Optional.empty();
        }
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
        int placementsAdded = 0;
        int failed = 0;
        List<String> failedUrls = new ArrayList<>();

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
                    case PLACEMENT_ADDED -> {
                        placementsAdded++;
                        out.printf("  [+МЕСТО] (%s / %s) %s%n",
                                safeText(doc.sectionTab(), "Основное"), safeText(doc.itemTitle(), "-"), outcome.detail());
                    }
                    case DUPLICATE_HASH -> {
                        duplicateByHash++;
                        out.printf("  [DUP SHA-256] %s (совпадает с %s)%n", doc.url(), outcome.detail());
                    }
                    case FAILED -> {
                        failed++;
                        failedUrls.add(doc.url() + " — " + outcome.detail());
                        System.err.printf("  [FAIL] %s: %s%n", doc.url(), outcome.detail());
                    }
                }
            }

            // Порядок, группы и тексты ссылок берём из только что просканированной страницы
            List<Placement> fresh = new ArrayList<>(docs.size());
            for (int d = 0; d < docs.size(); d++) {
                fresh.add(Placement.from(docs.get(d)).withOrder(d));
            }
            registry.syncElectionPlacements(election.url(), fresh);

            // Новые размещения копятся в памяти — сохраняем реестр один раз на кампанию
            try {
                registry.saveIfDirty();
            } catch (IOException e) {
                System.err.printf("  [ERROR] Не удалось сохранить реестр: %s%n", e.getMessage());
            }
        }

        out.println("\n=== Итоги выполнения ===");
        out.println("Обработано кампаний:      " + elections.size());
        out.println("Найдено ссылок:           " + totalDiscovered);
        out.println("Скачано новых файлов:     " + downloaded);
        out.println("Пропущено (известный URL): " + skippedByUrl);
        out.println("Дубликатов (SHA-256):     " + duplicateByHash);
        out.println("Новых мест публикации:    " + placementsAdded);
        out.println("Ошибок скачивания:        " + failed);
        out.println("Файлов в реестре:         " + registry.size());
        out.println("Размещений в реестре:     " + registry.placementCount());
        out.println("Ожидают загрузки в CMS:   " + registry.getPlacements(null, CmsStatus.PENDING).size());
        if (!failedUrls.isEmpty()) {
            out.println("\nНе скачались (повторный запуск попробует их снова):");
            failedUrls.forEach(f -> out.println("  " + f));
        }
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
    public static int parseSingleIndex(String raw, int maxSize) {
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
    public static List<Integer> parseIndexSelection(String raw, int maxSize) {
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
