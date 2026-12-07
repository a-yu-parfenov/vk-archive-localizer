package org.example;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

public class Main {

    // Настройки вежливого скачивания (Rate Limiting & Retry)
    private static final long MIN_REQUEST_INTERVAL_MS = 250; // Базовая пауза между запросами (4 запроса/сек)
    private static final long MAX_JITTER_MS = 150;           // Случайная добавка 0..150 мс, чтобы запросы не шли как робот
    private static final int MAX_RETRIES = 3;                // Максимум повторных попыток при 429 / 5xx / сбое сети
    private static final long INITIAL_BACKOFF_MS = 2000;     // Начальная задержка при ретрае (2 сек -> 4 сек -> 8 сек)

    private static final Object RATE_LIMIT_LOCK = new Object();
    private static long lastRequestTimestamp = 0;

    // Единый HttpClient с таймаутами и поддержкой редиректов
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    // Карта соответствия MIME-типов расширениям файлов
    private static final Map<String, String> MIME_TO_EXT = Map.ofEntries(
            Map.entry("image/jpeg", ".jpg"),
            Map.entry("image/png", ".png"),
            Map.entry("image/gif", ".gif"),
            Map.entry("image/webp", ".webp"),
            Map.entry("audio/ogg", ".ogg"),
            Map.entry("audio/mpeg", ".mp3"),
            Map.entry("audio/mp4", ".m4a"),
            Map.entry("video/mp4", ".mp4"),
            Map.entry("application/pdf", ".pdf"),
            Map.entry("application/zip", ".zip"),
            Map.entry("text/plain", ".txt")
    );

    public static void main(String[] args) {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(System.err, true, StandardCharsets.UTF_8));

        // Укажите путь к корневой папке распакованного архива VK
        String archiveRootPath = "./vk_archive";
        // Папка, куда сохранится локализованная версия архива
        String outputRootPath = "./vk_localized_dialogs";

        long startTime = System.currentTimeMillis();

        try {
            System.out.println("🚀 Запуск пакетного локализатора архива VK...");
            localizeVkArchive(archiveRootPath, outputRootPath);

            long endTime = System.currentTimeMillis();
            double duration = (endTime - startTime) / 1000.0;
            System.out.printf("%n⏱️ Общее время обработки архива: %.2f сек.%n", duration);
            System.out.println("✅ Локализация всех диалогов успешно завершена!");
        } catch (IOException e) {
            System.err.println("❌ Критическая ошибка при обработке архива: " + e.getMessage());
        }
    }

    public static void localizeVkArchive(String archiveDirStr, String outputDirStr) throws IOException {
        Path archiveRoot = Paths.get(archiveDirStr).toAbsolutePath().normalize();
        Path messagesSourceDir = archiveRoot.resolve("messages");

        if (!Files.exists(messagesSourceDir) || !Files.isDirectory(messagesSourceDir)) {
            throw new IOException("Папка с сообщениями не найдена по пути: " + messagesSourceDir);
        }

        Path outputRoot = Paths.get(outputDirStr).toAbsolutePath().normalize();
        Path messagesOutputDir = outputRoot.resolve("messages");
        Files.createDirectories(messagesOutputDir);

        // Копируем общий style.css из корня vk_archive в корень vk_localized_dialogs
        Path targetCss = copyRootStylesheet(archiveRoot, outputRoot);

        // Находим все подпапки диалогов внутри vk_archive/messages/
        List<Path> dialogDirs;
        try (Stream<Path> stream = Files.list(messagesSourceDir)) {
            dialogDirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }

        int totalDialogs = dialogDirs.size();
        System.out.println("📂 Найдено папок диалогов для обработки: " + totalDialogs);

        Map<String, String> folderRenameMap = new HashMap<>();

        for (int idx = 0; idx < totalDialogs; idx++) {
            Path dialogSourceDir = dialogDirs.get(idx);
            String peerId = dialogSourceDir.getFileName().toString();

            System.out.printf("%n==================================================%n");
            System.out.printf("💬 [%d/%d] Обработка диалога ID: %s%n", idx + 1, totalDialogs, peerId);

            try {
                String createdFolderName = processSingleDialog(dialogSourceDir, messagesOutputDir, targetCss);
                if (createdFolderName != null) {
                    folderRenameMap.put(peerId, createdFolderName);
                }
            } catch (Exception e) {
                System.err.println("⚠️ Ошибка при обработке диалога " + peerId + ": " + e.getMessage());
            }
        }

        localizeIndexMessagesFile(messagesSourceDir, messagesOutputDir, targetCss, folderRenameMap);
    }

    private static String processSingleDialog(Path dialogSourceDir, Path messagesOutputDir, Path targetCss)
            throws IOException {

        String peerId = dialogSourceDir.getFileName().toString();

        List<Path> htmlFiles;
        try (Stream<Path> files = Files.list(dialogSourceDir)) {
            htmlFiles = files
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".html"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }

        if (htmlFiles.isEmpty()) {
            System.out.println("⏭️ В папке " + peerId + " нет HTML-файлов, пропускаем.");
            return null;
        }

        Document firstDoc = parseHtmlWithAutoCharset(htmlFiles.get(0));
        String dialogTitle = extractDialogTitle(firstDoc, peerId);

        String folderName = dialogTitle + " (" + peerId + ")";
        Path resultFolder = messagesOutputDir.resolve(folderName);
        Path imagesPath = resultFolder.resolve("images");
        Path docsPath = resultFolder.resolve("docs");

        Files.createDirectories(imagesPath);
        Files.createDirectories(docsPath);

        System.out.println("📁 Целевая папка: " + folderName + " (страниц: " + htmlFiles.size() + ")");

        Map<String, String> downloadedCache = new HashMap<>();

        for (Path htmlFile : htmlFiles) {
            System.out.println("  📄 Файл: " + htmlFile.getFileName());
            Document doc = htmlFile.equals(htmlFiles.get(0))
                    ? firstDoc
                    : parseHtmlWithAutoCharset(htmlFile);

            localizeDocumentMedia(doc, imagesPath, docsPath, downloadedCache);

            doc.charset(StandardCharsets.UTF_8);
            updateStylesheetLink(doc, resultFolder, targetCss);

            Path outputHtmlFile = resultFolder.resolve(htmlFile.getFileName());
            Files.writeString(outputHtmlFile, doc.outerHtml(), StandardCharsets.UTF_8);
        }

        System.out.println("✅ Диалог сохранен: " + resultFolder);
        return folderName;
    }

    private static String extractDialogTitle(Document doc, String fallbackId) {
        Element titleEl = doc.selectFirst(".page_block_header_inner > .ui_crumb:last-child, " +
                "._header_inner > .ui_crumb:last-child");
        if (titleEl != null && !titleEl.text().isBlank()) {
            String cleaned = titleEl.text()
                    .replaceAll("[\\\\/:*?\"<>|]", "_")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (!cleaned.isEmpty()) {
                return cleaned;
            }
        }
        return "dialog_" + fallbackId;
    }

    private static void localizeDocumentMedia(
            Document doc,
            Path imagesPath,
            Path docsPath,
            Map<String, String> downloadedCache) {

        // 1. КАРТИНКИ
        Elements images = doc.select("img, .attachment__image, a.attachment__link, a.attachment__link_photo");
        int imgDownloaded = 0;
        int imgCached = 0;
        int imgFailed = 0;
        int totalImages = images.size();

        for (int i = 0; i < totalImages; i++) {
            Element img = images.get(i);
            String attrName = img.hasAttr("src") ? "src" : "href";
            String imgUrl = img.attr(attrName).trim();

            if (isExternalHttpUrl(imgUrl)) {
                if (downloadedCache.containsKey(imgUrl)) {
                    img.attr(attrName, downloadedCache.get(imgUrl));
                    imgCached++;
                } else {
                    try {
                        String localRelPath = downloadMediaWithRetry(imgUrl, imagesPath, "images", ".jpg");
                        downloadedCache.put(imgUrl, localRelPath);
                        img.attr(attrName, localRelPath);
                        imgDownloaded++;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        imgFailed++;
                    }
                }
            }
            printProgressBar(i + 1, totalImages, "Картинки");
        }
        if (totalImages > 0) {
            System.out.printf("%n     🖼️ Картинки: скачано %d | кэш %d | ошибок %d%n",
                    imgDownloaded, imgCached, imgFailed);
        }
        // 2. ДОКУМЕНТЫ, ГОЛОСОВЫЕ И ВЛОЖЕНИЯ
        Elements links = doc.select("a.attachment__link:not(.attachment__link_photo), a.attachment__link_doc, .attachment a");
        int docDownloaded = 0;
        int docCached = 0;
        int docFailed = 0;
        int totalLinks = links.size();
        for (int i = 0; i < totalLinks; i++) {
            Element link = links.get(i);
            String fileUrl = link.attr("href").trim();
            if (isExternalHttpUrl(fileUrl)) {
                if (downloadedCache.containsKey(fileUrl)) {
                    link.attr("href", downloadedCache.get(fileUrl));
                    docCached++;
                } else {
                    try {
                        String localRelPath = downloadMediaWithRetry(fileUrl, docsPath, "docs", ".dat");
                        downloadedCache.put(fileUrl, localRelPath);
                        link.attr("href", localRelPath);
                        docDownloaded++;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        docFailed++;
                    }
                }
            }
            printProgressBar(i + 1, totalLinks, "Документы");
        }
        if (totalLinks > 0) {
            System.out.printf("%n     📄 Документы: скачано %d | кэш %d | ошибок %d%n",
                    docDownloaded, docCached, docFailed);
        }
    }
    /**
     * Выполняет загрузку с соблюдением Rate Limit и повторными попытками при 429 / 5xx / сетевых сбоях.
     */
    private static String downloadMediaWithRetry(
            String urlStr,
            Path targetDir,
            String relativeFolderName,
            String defaultExt) throws IOException, InterruptedException {
        long backoffMs = INITIAL_BACKOFF_MS;
        for (int attempt = 1; attempt <= MAX_RETRIES + 1; attempt++) {
            // Выдерживаем вежливую паузу перед каждым запросом
            acquireRateLimitSlot();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(urlStr))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                    .header("Accept", "/")
                    .GET()
                    .build();
            Path tempFile = Files.createTempFile(targetDir, "tmp_", ".part");
            try {
                HttpResponse response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofFile(tempFile));
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    String contentType = response.headers()
                            .firstValue("Content-Type")
                            .map(ct -> ct.split(";")[0].trim().toLowerCase())
                            .orElse("");
                    String ext = resolveExtension(contentType, urlStr, defaultExt);
                    String localName = UUID.randomUUID() + ext;
                    Path finalTarget = targetDir.resolve(localName);
                    Files.move(tempFile, finalTarget, StandardCopyOption.REPLACE_EXISTING);
                    return relativeFolderName + "/" + localName;
                }
                Files.deleteIfExists(tempFile);
                // Если сервер просит притормозить (429) или временно недоступен (5xx) — делаем ретрай
                if ((status == 429 || status >= 500) && attempt <= MAX_RETRIES) {
                    long retryAfterMs = (long) parseRetryAfterHeader(response).orElse(backoffMs);
                    System.out.printf("%n     ⏸️ HTTP %d (попытка %d/%d). Пауза %.1f сек...%n",
                            status, attempt, MAX_RETRIES, retryAfterMs / 1000.0);
                    Thread.sleep(retryAfterMs);
                    backoffMs *= 2;
                    continue;
                }
                // Для 404, 403 и т.д. ретраи бессмысленны
                throw new IOException("HTTP статус " + status + " для " + urlStr);
            } catch (IOException e) {
                Files.deleteIfExists(tempFile);
                if (attempt <= MAX_RETRIES && isTransientNetworkError(e)) {
                    System.out.printf("%n     🔄 Сетевой сбой (попытка %d/%d). Пауза %.1f сек...%n",
                            attempt, MAX_RETRIES, backoffMs / 1000.0);
                    Thread.sleep(backoffMs);
                    backoffMs *= 2;
                } else {
                    throw e;
                }
            } catch (InterruptedException e) {
                Files.deleteIfExists(tempFile);
                throw e;
            }
        }
        throw new IOException("Превышено число попыток загрузки: " + urlStr);
    }
    /**
     * Потокобезопасный ограничитель частоты запросов с добавлением случайного джиттера.
     */
    private static void acquireRateLimitSlot() throws InterruptedException {
        long sleepTime = 0;
        synchronized (RATE_LIMIT_LOCK) {
            long now = System.currentTimeMillis();
            long jitter = ThreadLocalRandom.current().nextLong(0, MAX_JITTER_MS + 1);
            long nextAllowedTime = lastRequestTimestamp + MIN_REQUEST_INTERVAL_MS + jitter;
            if (now < nextAllowedTime) {
                sleepTime = nextAllowedTime - now;
                lastRequestTimestamp = nextAllowedTime;
            } else {
                lastRequestTimestamp = now;
            }
        }
        if (sleepTime > 0) {
            Thread.sleep(sleepTime);
        }
    }
    private static java.util.Optional parseRetryAfterHeader(HttpResponse<?> response) {
        return response.headers()
                .firstValue("Retry-After")
                .flatMap(val -> {
                    try {
                        long seconds = Long.parseLong(val.trim());
                        return java.util.Optional.of(Math.max(1000L, seconds * 1000L));
                    } catch (NumberFormatException e) {
                        return java.util.Optional.empty();
                    }
                });
    }
    private static boolean isTransientNetworkError(IOException e) {
        String msg = e.getMessage();
        // Если это наша явная ошибка со статусом 404/403, повторять не нужно
        return msg == null || !msg.startsWith("HTTP статус ");
    }
    private static Path copyRootStylesheet(Path archiveRoot, Path outputRoot) throws IOException {
        Path sourceCss = archiveRoot.resolve("style.css");
        if (Files.exists(sourceCss)) {
            Path targetCss = outputRoot.resolve("style.css");
            Files.copy(sourceCss, targetCss, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("🎨 Файл стилей скопирован: " + targetCss);
            return targetCss;
        }
        System.out.println("⚠️ Файл style.css не найден в корне архива: " + sourceCss);
        return null;
    }
    private static void updateStylesheetLink(Document doc, Path htmlParentFolder, Path targetCss) {
        if (targetCss == null) return;
        String relativeCssPath = htmlParentFolder.relativize(targetCss).toString().replace("\\", "/");
        Element cssLink = doc.selectFirst("link[href$='style.css']");
        if (cssLink != null) {
            cssLink.attr("href", relativeCssPath);
        }
    }
    private static void localizeIndexMessagesFile(
            Path messagesSourceDir,
            Path messagesOutputDir,
            Path targetCss,
            Map<String, String> folderRenameMap) throws IOException {
        Path indexSource = messagesSourceDir.resolve("index-messages.html");
        if (!Files.exists(indexSource)) return;
        Document indexDoc = parseHtmlWithAutoCharset(indexSource);
        indexDoc.charset(StandardCharsets.UTF_8);
        updateStylesheetLink(indexDoc, messagesOutputDir, targetCss);
        for (Element link : indexDoc.select("a[href]")) {
            String href = link.attr("href");
            for (Map.Entry<String, String> entry : folderRenameMap.entrySet()) {
                String oldPrefix = entry.getKey() + "/";
                if (href.startsWith(oldPrefix)) {
                    link.attr("href", entry.getValue() + "/" + href.substring(oldPrefix.length()));
                    break;
                }
            }
        }
        Path indexTarget = messagesOutputDir.resolve("index-messages.html");
        Files.writeString(indexTarget, indexDoc.outerHtml(), StandardCharsets.UTF_8);
        System.out.println("\n📑 Общий список диалогов сохранен: " + indexTarget);
    }
    private static boolean isExternalHttpUrl(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }
    private static String resolveExtension(String contentType, String url, String defaultExt) {
        if (MIME_TO_EXT.containsKey(contentType)) {
            return MIME_TO_EXT.get(contentType);
        }
        String cleanUrl = url.contains("?") ? url.substring(0, url.indexOf("?")) : url;
        int lastSlash = cleanUrl.lastIndexOf('/');
        int lastDot = cleanUrl.lastIndexOf('.');
        if (lastDot > lastSlash && lastDot != -1) {
            String ext = cleanUrl.substring(lastDot).toLowerCase();
            if (ext.length() >= 2 && ext.length() <= 5) {
                return ext;
            }
        }
        return defaultExt;
    }
    private static void printProgressBar(int current, int total, String label) {
        if (total == 0) return;
        int barLength = 30;
        double percentage = ((double) current / total) * 100;
        int completedLength = (int) ((double) current / total * barLength);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("\r     ⏳ [%s]: [", label));
        for (int i = 0; i < barLength; i++) {
            if (i < completedLength) sb.append("=");
            else if (i == completedLength) sb.append(">");
            else sb.append(" ");
        }
        sb.append(String.format("] %d/%d (%.1f%%)", current, total, percentage));
        System.out.print(sb);
    }
    private static Document parseHtmlWithAutoCharset(Path file) throws IOException {
        Document doc = Jsoup.parse(file.toFile(), null);
        if (doc.outerHtml().contains("\uFFFD")) {
            doc = Jsoup.parse(file.toFile(), "Windows-1251");
        }
        return doc;
    }
}