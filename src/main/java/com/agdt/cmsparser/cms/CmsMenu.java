package com.agdt.cmsparser.cms;

import com.agdt.cmsparser.ConsoleApp;
import com.agdt.cmsparser.FileDownloader;
import com.agdt.cmsparser.RegistryStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Запуск переноса кампаний в CMS: из меню консольного приложения и из командной строки.
 */
public class CmsMenu {

    /** Режим запуска. */
    public enum Mode {
        /** План без обращения к CMS (ничего не читается и не пишется). */
        OFFLINE_DRY_RUN,
        /** План с проверкой, что уже есть в CMS (только чтение). */
        DRY_RUN,
        /** Реальный перенос. */
        UPLOAD
    }

    private final RegistryStore registry;
    private final FileDownloader files;
    private final Path projectDir;

    public CmsMenu(RegistryStore registry, FileDownloader files, Path projectDir) {
        this.registry = registry;
        this.files = files;
        this.projectDir = projectDir;
    }

    /**
     * Интерактивный выбор кампаний и режима.
     */
    public void runInteractive(BufferedReader in, PrintStream out) throws IOException {
        List<RegistryStore.ElectionSummary> summaries = registry.getElectionSummaries();
        if (summaries.isEmpty()) {
            out.println("\nРеестр пуст — сначала скачайте документы.");
            return;
        }
        out.println("\n--- Перенос в CMS: кампании из реестра ---");
        for (int i = 0; i < summaries.size(); i++) {
            RegistryStore.ElectionSummary s = summaries.get(i);
            out.printf("%2d. [%s] %s — мест: %d (в CMS: %d, ждут: %d)%n", i + 1, s.electionYear(), s.electionTitle(),
                    s.totalDocs(), s.uploadedCount(), s.pendingCount() + s.failedCount());
        }
        String sel = prompt(in, out, "\nНомера кампаний (например 5 или 1,3,8-10; all — все; Enter — отмена): ");
        if (sel == null || sel.isBlank()) {
            return;
        }
        List<Integer> idx = "all".equalsIgnoreCase(sel.trim())
                ? rangeAll(summaries.size())
                : ConsoleApp.parseIndexSelection(sel, summaries.size());
        if (idx.isEmpty()) {
            out.println("Не распознано ни одного номера.");
            return;
        }
        out.println("Режим:");
        out.println("  1. Пробный без CMS — только план в JSON (ничего не отправляется)");
        out.println("  2. Пробный с проверкой CMS — вход, поиск существующих записей, план в JSON (ничего не меняется)");
        out.println("  3. Перенести в CMS");
        String m = prompt(in, out, "Выбор: ");
        Mode mode = switch (m == null ? "" : m.trim()) {
            case "1" -> Mode.OFFLINE_DRY_RUN;
            case "2" -> Mode.DRY_RUN;
            case "3" -> Mode.UPLOAD;
            default -> null;
        };
        if (mode == null) {
            out.println("Отменено.");
            return;
        }
        List<String> urls = new ArrayList<>();
        idx.forEach(i -> urls.add(summaries.get(i).electionUrl()));
        run(urls, mode, in, out, true);
    }

    /**
     * Запуск из командной строки: {@code --cms-upload [--dry-run|--offline] [--election=часть-url]}.
     */
    public void runCli(String electionFilter, Mode mode, BufferedReader in, PrintStream out) throws IOException {
        List<String> urls = new ArrayList<>();
        for (RegistryStore.ElectionSummary s : registry.getElectionSummaries()) {
            if (electionFilter == null || s.electionUrl().toLowerCase(Locale.ROOT).contains(electionFilter.toLowerCase(Locale.ROOT))) {
                urls.add(s.electionUrl());
            }
        }
        if (urls.isEmpty()) {
            out.println("Нет кампаний для переноса" + (electionFilter == null ? "" : " по фильтру «" + electionFilter + "»"));
            return;
        }
        run(urls, mode, in, out, false);
    }

    /**
     * Сверка реестра с CMS: находит уже загруженные медиафайлы и пересчитывает статусы по страницам кампаний.
     * В CMS ничего не меняется.
     */
    public void sync(BufferedReader in, PrintStream out) throws IOException {
        CmsConfig config = CmsConfig.load(projectDir.resolve("cms.properties"));
        TabMapping tabs = TabMapping.load(projectDir.resolve("cms-tabs.txt"));
        out.println("CMS: " + config.baseUrl() + " (только чтение)");
        PayloadClient client = new PayloadClient(config);
        out.println("Вход выполнен: " + CmsCredentials.authenticate(client, in, out));

        CmsUploader uploader = new CmsUploader(config, client, registry, files, tabs,
                projectDir.resolve("cms-export").resolve("dry-run"), out, LocalDate.now());

        out.println("\nСверяю медиафайлы...");
        CmsUploader.MediaSyncResult media = uploader.syncMedia();
        out.printf("Медиафайлов в CMS: %d | найдено для реестра: %d новых + %d уже известных | "
                        + "не найдено в CMS: %d | удалённых из CMS: %d%n",
                media.totalInCms(), media.matched(), media.alreadyKnown(), media.notFound(), media.cleared());

        out.println("\nСверяю страницы кампаний...");
        int totalIn = 0;
        int totalPending = 0;
        int totalChanged = 0;
        for (RegistryStore.ElectionSummary s : registry.getElectionSummaries()) {
            CmsUploader.SyncResult r = uploader.syncElection(s.electionUrl());
            totalIn += r.inCms();
            totalPending += r.pending();
            totalChanged += r.changed();
            out.printf("  [%s] %s — в CMS: %d, не хватает: %d%s%s%n",
                    s.electionYear(), r.title(), r.inCms(), r.pending(),
                    r.changed() > 0 ? " (обновлено статусов: " + r.changed() + ")" : "",
                    r.note().isEmpty() ? "" : " — " + r.note());
        }
        out.printf("%n=== Сверка с CMS === в CMS: %d мест, не хватает: %d, статусов обновлено: %d%n",
                totalIn, totalPending, totalChanged);
    }

    /**
     * Ищет на страницах кампаний повторяющиеся разделы (например, два «Общая информация») и после подтверждения
     * оставляет раздел со стандартным якорем, перенося в него недостающие документы из дублей.
     */
    public void dedupe(BufferedReader in, PrintStream out, boolean confirm) throws IOException {
        CmsConfig config = CmsConfig.load(projectDir.resolve("cms.properties"));
        TabMapping tabs = TabMapping.load(projectDir.resolve("cms-tabs.txt"));
        out.println("CMS: " + config.baseUrl());
        PayloadClient client = new PayloadClient(config);
        out.println("Вход выполнен: " + CmsCredentials.authenticate(client, in, out));
        CmsUploader uploader = new CmsUploader(config, client, registry, files, tabs,
                projectDir.resolve("cms-export").resolve("dry-run"), out, LocalDate.now());

        out.println("\nИщу дубли разделов на страницах кампаний (общие страницы не проверяются)...");
        List<CmsUploader.DedupResult> plan = uploader.dedupeCampaignPages(false);
        int pages = 0;
        for (CmsUploader.DedupResult r : plan) {
            if (!r.changed()) {
                continue;
            }
            pages++;
            out.printf("%n  Страница «%s» (id %d): %s/collections/%s/%d%n", r.pageTitle(), r.pageId(),
                    config.baseUrl(), config.pages(), r.pageId());
            r.actions().forEach(a -> out.println("    - " + a));
        }
        out.printf("%nПроверено страниц: %d, с дублями: %d%n", plan.size(), pages);
        if (pages == 0) {
            return;
        }
        if (confirm) {
            String ok = prompt(in, out, "Применить изменения в CMS? (да/нет): ");
            if (ok == null || !ok.trim().equalsIgnoreCase("да")) {
                out.println("Отменено, в CMS ничего не изменено.");
                return;
            }
        }
        List<CmsUploader.DedupResult> applied = uploader.dedupeCampaignPages(true);
        out.printf("Готово: исправлено страниц: %d. Прежние версии доступны во вкладке Versions каждой страницы.%n",
                applied.stream().filter(CmsUploader.DedupResult::changed).count());
    }

    /**
     * Заменяет на страницах кампаний названия документов «.DOC»/«.PDF» на настоящие (из реестра).
     * Сначала показывает замены, применяет после подтверждения.
     */
    public void fixNames(List<String> electionUrls, BufferedReader in, PrintStream out, boolean confirm) throws IOException {
        CmsConfig config = CmsConfig.load(projectDir.resolve("cms.properties"));
        TabMapping tabs = TabMapping.load(projectDir.resolve("cms-tabs.txt"));
        out.println("CMS: " + config.baseUrl());
        PayloadClient client = new PayloadClient(config);
        out.println("Вход выполнен: " + CmsCredentials.authenticate(client, in, out));
        CmsUploader uploader = new CmsUploader(config, client, registry, files, tabs,
                projectDir.resolve("cms-export").resolve("dry-run"), out, LocalDate.now());

        // Сначала сверяем медиафайлы, чтобы сопоставить документы страниц с реестром по ID файла
        uploader.syncMedia();
        CmsUploader.NameFixReport plan = uploader.fixGenericNames(electionUrls, false);
        String lastPage = "";
        for (CmsUploader.NameFix f : plan.fixes()) {
            if (!f.pageTitle().equals(lastPage)) {
                out.printf("%n  Страница «%s» (id %d)%n", f.pageTitle(), f.pageId());
                lastPage = f.pageTitle();
            }
            out.printf("    [%s] «%s» → «%s»%n", f.section(), f.oldName(), f.newName());
        }
        plan.unresolved().forEach(u -> out.println("  [не найдено] " + u));
        out.printf("%nЗамен: %d, без названия в реестре: %d%n", plan.fixes().size(), plan.unresolved().size());
        if (plan.fixes().isEmpty()) {
            return;
        }
        if (confirm) {
            String ok = prompt(in, out, "Применить замены в CMS? (да/нет): ");
            if (ok == null || !ok.trim().equalsIgnoreCase("да")) {
                out.println("Отменено, в CMS ничего не изменено.");
                return;
            }
        }
        CmsUploader.NameFixReport done = uploader.fixGenericNames(electionUrls, true);
        out.printf("Готово: исправлено названий: %d. Прежние версии страниц — во вкладке Versions.%n", done.fixes().size());
    }

    private void run(List<String> electionUrls, Mode mode, BufferedReader in, PrintStream out, boolean confirm)
            throws IOException {
        CmsConfig config = CmsConfig.load(projectDir.resolve("cms.properties"));
        TabMapping tabs = TabMapping.load(projectDir.resolve("cms-tabs.txt"));
        PayloadClient client = null;

        if (mode != Mode.OFFLINE_DRY_RUN) {
            out.println("CMS: " + config.baseUrl());
            client = new PayloadClient(config);
            String user = CmsCredentials.authenticate(client, in, out);
            out.println("Вход выполнен: " + user);
        }
        if (mode == Mode.UPLOAD && confirm) {
            String ok = prompt(in, out, String.format(
                    "Будет изменено в CMS %s кампаний: %d. %s Продолжить? (да/нет): ",
                    config.baseUrl(), electionUrls.size(),
                    config.publish() ? "Страницы будут ОПУБЛИКОВАНЫ." : "Страницы останутся черновиками."));
            if (ok == null || !ok.trim().equalsIgnoreCase("да")) {
                out.println("Отменено, в CMS ничего не изменено.");
                return;
            }
        }

        CmsUploader uploader = new CmsUploader(config, client, registry, files, tabs,
                projectDir.resolve("cms-export").resolve("dry-run"), out, LocalDate.now());
        boolean dry = mode != Mode.UPLOAD;
        int ok = 0;
        int failed = 0;
        int skipped = 0;
        for (int i = 0; i < electionUrls.size(); i++) {
            String url = electionUrls.get(i);
            out.printf("%n[%d/%d] %s%n", i + 1, electionUrls.size(), url);
            CmsUploader.Result r = uploader.upload(url, dry);
            switch (r.outcome()) {
                case FAILED -> {
                    failed++;
                    System.err.printf("  [ОШИБКА] %s: %s%n", r.title(), r.message());
                }
                case SKIPPED -> {
                    skipped++;
                    out.printf("  [ПРОПУЩЕНО] %s: %s%n", r.title(), r.message());
                }
                default -> {
                    ok++;
                    out.printf("  [%s] %s: %s%n", r.outcome(), r.title(), r.message());
                    if (r.pageId() != null && !dry) {
                        out.printf("  Страница: %s/collections/%s/%d%n", config.baseUrl(), config.pages(), r.pageId());
                    }
                }
            }
        }
        out.printf("%n=== Перенос в CMS (%s) === успешно: %d, пропущено: %d, ошибок: %d%n",
                dry ? "пробный режим" : "реальный", ok, skipped, failed);
        if (dry) {
            out.println("Планы: " + projectDir.resolve("cms-export").resolve("dry-run").toAbsolutePath());
        }
    }

    private static List<Integer> rangeAll(int n) {
        List<Integer> l = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            l.add(i);
        }
        return l;
    }

    private static String prompt(BufferedReader in, PrintStream out, String text) throws IOException {
        out.print(text);
        out.flush();
        return in.readLine();
    }
}
