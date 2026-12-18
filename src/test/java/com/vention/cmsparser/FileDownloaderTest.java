package com.vention.cmsparser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileDownloaderTest {

    @TempDir
    Path project;

    @Test
    void purgeDeletesEverythingInsideDownloadsOnly() throws Exception {
        Path downloads = project.resolve("downloads");
        Path outside = Files.writeString(project.resolve("registry.json"), "{}");
        FileDownloader downloader = new FileDownloader(downloads, new RegistryStore(outside));

        Path campaign = Files.createDirectories(downloads.resolve("2025_Выборы Президента"));
        Files.write(campaign.resolve("a.pdf"), new byte[1000]);
        Files.write(campaign.resolve("b.docx"), new byte[24]);
        Files.write(downloads.resolve(".tmp").resolve("x.part"), new byte[1]);

        FileDownloader.PurgeResult result = downloader.purgeAllDownloads();

        assertEquals(3, result.deletedFiles());
        assertEquals(1025, result.deletedBytes());
        assertTrue(Files.isDirectory(downloads), "сама папка загрузок остаётся");
        assertTrue(Files.isDirectory(downloads.resolve(".tmp")), "временная папка пересоздаётся");
        assertFalse(Files.exists(campaign));
        assertTrue(Files.exists(outside), "файлы вне папки загрузок не трогаются");
    }

    @Test
    void verifyDetectsMissingResizedAndCorruptedFiles() throws Exception {
        Path downloads = project.resolve("downloads");
        FileDownloader downloader = new FileDownloader(downloads, new RegistryStore(project.resolve("registry.json")));

        byte[] content = "hello".getBytes();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        Path file = Files.createDirectories(downloads.resolve("c")).resolve("doc.pdf");
        Files.write(file, content);

        Placement p = Placement.of("https://x/doc.pdf", "", "", "", "e", "t", "", "x");
        DocumentRecord record = DocumentRecord.newDownloaded(p, sha, content.length, "", "doc.pdf",
                "downloads/c/doc.pdf", Instant.now());

        assertTrue(downloader.verify(record).isEmpty(), "файл в порядке");

        Files.write(file, "HELLO".getBytes());
        assertTrue(downloader.verify(record).orElseThrow().contains("SHA-256"));

        Files.write(file, "hello!".getBytes());
        assertTrue(downloader.verify(record).orElseThrow().contains("размер"));

        Files.delete(file);
        assertEquals("файл отсутствует", downloader.verify(record).orElseThrow());
    }

    @Test
    void consoleSelectionParsing() {
        assertEquals(java.util.List.of(4, 5, 7, 8, 9), ConsoleApp.parseIndexSelection("5,6, 8-10", 20));
        assertEquals(java.util.List.of(), ConsoleApp.parseIndexSelection("abc", 20));
        assertEquals(-1, ConsoleApp.parseSingleIndex("0", 5));
    }
}
