import com.vention.cmsparser.CmsManifest;
import com.vention.cmsparser.ConsoleApp;
import com.vention.cmsparser.FileDownloader;
import com.vention.cmsparser.RecGovScraper;
import com.vention.cmsparser.RegistryStore;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Точка входа для управления парсером и загрузчиком документов ЦИК РБ.
 *
 * <p>Без аргументов запускает интерактивное консольное меню. Пакетные режимы:
 * <ul>
 *     <li>{@code --all} — скачать документы по всем кампаниям;</li>
 *     <li>{@code --limit=N} — только по первым N кампаниям;</li>
 *     <li>{@code --export} — выгрузить ожидающие загрузки в CMS документы в CSV ({@code cms-export/});</li>
 *     <li>{@code --verify} — проверить целостность скачанных файлов (код выхода 1, если есть проблемы).</li>
 * </ul>
 */
public class Downloader {

    private static final String TARGET_URL = "https://www.rec.gov.by/ru/election-schedule-ru";

    private static final Path DOWNLOAD_DIR = Paths.get("downloads");

    private static final Path REGISTRY_FILE = Paths.get("registry.json");

    // Держим ссылку на логгер, чтобы настройки уровня не сбросились сборщиком мусора
    private static final Logger COOKIE_LOGGER = Logger.getLogger("java.net.CookieManager");

    private static final Path CMS_EXPORT_DIR = Paths.get("cms-export");

    private static final Set<String> DOC_EXTENSIONS = Set.of(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "rtf", "odt", "ods", "zip", "rar", "7z", "txt", "csv"
    );


    /**
     * Инициализирует реестр, парсер и загрузчик и запускает консольное меню
     * либо пакетное скачивание при передаче CLI-флагов.
     */
    public static void main(String[] args) throws Exception {
        COOKIE_LOGGER.setLevel(Level.OFF);

        RegistryStore registry = new RegistryStore(REGISTRY_FILE);
        registry.load();
        System.out.printf("Загружен реестр (%d файлов, %d размещений) из %s%n",
                registry.size(), registry.placementCount(), REGISTRY_FILE.toAbsolutePath());

        RecGovScraper scraper = new RecGovScraper(DOC_EXTENSIONS);
        FileDownloader fileDownloader = new FileDownloader(DOWNLOAD_DIR, registry);
        CmsManifest cmsManifest = new CmsManifest(registry, CMS_EXPORT_DIR);
        ConsoleApp app = new ConsoleApp(TARGET_URL, registry, scraper, fileDownloader, cmsManifest);

        if (hasFlag(args, "--export")) {
            app.exportPending(null, "pending");
            return;
        }
        if (hasFlag(args, "--verify")) {
            int problems = app.verifyFiles(false);
            if (problems > 0) {
                System.exit(1);
            }
            return;
        }
        if (hasFlag(args, "--all")) {
            app.downloadAll(-1);
            return;
        }
        int limit = parseMaxElections(args);
        if (limit > 0) {
            app.downloadAll(limit);
            return;
        }

        app.runInteractive();
    }

    /**
     * Проверяет наличие указанного флага в аргументах командной строки.
     */
    private static boolean hasFlag(String[] args, String flag) {
        if (args == null) {
            return false;
        }
        for (String arg : args) {
            if (flag.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Извлекает лимит обрабатываемых выборов из аргументов командной строки ({@code --limit=N}).
     */
    private static int parseMaxElections(String[] args) {
        if (args == null) {
            return -1;
        }
        for (String arg : args) {
            if (arg.startsWith("--limit=")) {
                return Integer.parseInt(arg.substring("--limit=".length()));
            }
        }
        return -1;
    }
}
