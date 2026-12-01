package org.example;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

public class Main {
    public static void main(String[] args) {
        try {
            System.setOut(new PrintStream(System.out, true, "UTF-8"));
            System.setErr(new PrintStream(System.err, true, "UTF-8"));
        } catch (UnsupportedEncodingException ignored) {}

        // Укажите точный путь к файлу диалога из вашего распакованного архива VK
        String inputHtmlPath = "./vk_archive/messages/123123123/messages0.html";
        // Папка, куда сохранится локализованная версия диалога
        String outputFolder = "./vk_localized_dialogs/";

        long startTime = System.currentTimeMillis();

        try {
            System.out.println("🚀 Запуск локализатора архива VK...");
            localizeVkDialog(inputHtmlPath, outputFolder);

            long endTime = System.currentTimeMillis();
            double duration = (endTime - startTime) / 1000.0;
            System.out.printf("%n⏱️ Время обработки диалога: %.2f сек.%n", duration);
            System.out.println("✅ Локализация успешно завершена!");
        } catch (IOException e) {
            System.err.println("❌ Ошибка при обработке файла: " + e.getMessage());
        }
    }

    public static void localizeVkDialog(String inputHtml, String outputDir) throws IOException {
        Path sourceFile = Paths.get(inputHtml);
        if (!Files.exists(sourceFile)) {
            throw new IOException("Файл архива VK не найден по пути: " + sourceFile.toAbsolutePath());
        }

        // Парсим локальный HTML файл средствами Jsoup
        System.out.println("📖 Чтение исходного файла архива...");
        // В архивах VK обычно используется кодировка Windows-1251 или UTF-8.
        // Если русский текст отобразится некорректно, замените UTF-8 ниже на Windows-1251
        Document doc = parseHtmlWithAutoCharset(sourceFile);

        // Вытаскиваем имя диалога из тега title или заголовка страницы
        String dialogName = "dialog_id";
        Element titleEl = doc.selectFirst("title, h1, .ui_crumb");
        if (titleEl != null) {
            dialogName = titleEl.text().replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        }

        // Создаем папки для итогового HTML и вложенных медиафайлов
        Path resultFolder = Paths.get(outputDir, dialogName);
        Path imagesPath = resultFolder.resolve("images");
        Path docsPath = resultFolder.resolve("docs");

        Files.createDirectories(imagesPath);
        Files.createDirectories(docsPath);

        System.out.println("📁 Создана рабочая директория: " + resultFolder.toAbsolutePath());

        // 1. НАХОДИМ И СКАЧИВАЕМ КАРТИНКИ
        Elements images = doc.select("img, .attachment__image, a.attachment__link, a.attachment__link_photo");
        int imgCount = 0;
        int totalImages = images.size();
        System.out.println("🖼️ Найдено изображений для скачивания: " + totalImages);

        for (int i = 0; i < totalImages; i++) {
            Element img = images.get(i);
            // Ссылка может быть как в src картинки, так и в href оборачивающей ссылки
            String imgUrl = img.hasAttr("src") ? img.attr("src") : img.attr("href");

            // Скачиваем только внешние интернет-ссылки CDN ВКонтакте
            if (imgUrl.startsWith("http://") || imgUrl.startsWith("https://")) {
                try {
                    String ext = getFileExtension(imgUrl);
                    String localName = UUID.randomUUID().toString() + ext;
                    Path targetPath = imagesPath.resolve(localName);

                    downloadFile(imgUrl, targetPath);
                    imgCount++;

                    // Меняем адрес в HTML на относительный локальный путь
                    if (img.hasAttr("src")) {
                        img.attr("src", "images/" + localName);
                    } else {
                        img.attr("href", "images/" + localName);
                    }
                } catch (Exception e) {
                    // Пропускаем битые или удаленные с серверов файлы
                }
            }
            printProgressBar(i + 1, totalImages, "Картинки");
        }
        System.out.println("\n📊 Успешно локализовано картинок: " + imgCount);

        // 2. НАХОДИМ И СКАЧИВАЕМ ДРУГОЙ КОНТЕНТ (Документы, Голосовые сообщения, Файлы)
        Elements links = doc.select("a.attachment__link, a.attachment__link_doc, .attachment a");
        int docCount = 0;
        int totalLinks = links.size();
        System.out.println("📄 Проверка вложенных документов и файлов: " + totalLinks);

        for (int i = 0; i < totalLinks; i++) {
            Element link = links.get(i);
            String fileUrl = link.attr("href");

            if (fileUrl.startsWith("http://") || fileUrl.startsWith("https://")) {
                try {
                    String ext = getFileExtension(fileUrl);
                    // Подстраховка для документов без явного расширения
                    if (ext.length() > 5 || !fileUrl.contains(".")) ext = ".dat";

                    String localName = UUID.randomUUID().toString() + ext;
                    Path targetPath = docsPath.resolve(localName);

                    downloadFile(fileUrl, targetPath);
                    docCount++;

                    // Переписываем ссылку на локальную папку docs/
                    link.attr("href", "docs/" + localName);
                } catch (Exception ignored) {}
            }
            printProgressBar(i + 1, totalLinks, "Документы");
        }
        System.out.println("\n📊 Успешно локализовано документов: " + docCount);

        // Обновляем кодировку в <head> документа, чтобы браузер открыл его как UTF-8
        doc.charset(StandardCharsets.UTF_8);

        localizeStylesheet(doc, sourceFile, Paths.get(outputDir));

        // 3. СОХРАНЯЕМ ОБНОВЛЕННЫЙ HTML НА ДИСК
        Path outputHtmlFile = resultFolder.resolve("messages.html");
        // Записываем измененный DOM обратно в файл в кодировке UTF-8
        Files.writeString(outputHtmlFile, doc.outerHtml(), StandardCharsets.UTF_8);

        System.out.println("💾 Модифицированный HTML сохранен: " + outputHtmlFile.toAbsolutePath());
        System.out.println("💡 Теперь вы можете открыть этот файл без интернета — весь контент подгрузится локально.");
    }

    private static void printProgressBar(int current, int total, String label) {
        int barLength = 30;
        double percentage = ((double) current / total) * 100;
        int completedLength = (int) ((double) current / total * barLength);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("\r⏳ Загрузка [%s]: [", label));
        for (int i = 0; i < barLength; i++) {
            if (i < completedLength) sb.append("=");
            else if (i == completedLength) sb.append(">");
            else sb.append(" ");
        }
        sb.append(String.format("] %d/%d (%.1f%%)", current, total, percentage));
        System.out.print(sb.toString());
    }

    private static void downloadFile(String urlStr, Path targetPath) throws IOException {
        URL url = URI.create(urlStr).toURL();
        try (InputStream in = url.openStream()) {
            Files.copy(in, targetPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String getFileExtension(String url) {
        if (url.contains(".")) {
            String ext = url.substring(url.lastIndexOf("."));
            if (ext.contains("?")) ext = ext.substring(0, ext.indexOf("?"));
            if (ext.length() <= 5) return ext;
        }
        return ".jpg";
    }

    private static Document parseHtmlWithAutoCharset(Path file) throws IOException {
        // 1. Сначала доверяем встроенному детектору Jsoup (по BOM и <meta charset="...">)
        Document doc = Jsoup.parse(file.toFile(), null);

        // 2. Подстраховка: если <meta charset> в файле не было и Jsoup по умолчанию взял UTF-8,
        // но в тексте появились символы замены '\uFFFD' (), перечитываем как Windows-1251
        if (doc.outerHtml().contains("\uFFFD")) {
            doc = Jsoup.parse(file.toFile(), "Windows-1251");
        }

        return doc;
    }

    private static void localizeStylesheet(Document doc, Path sourceFile, Path outputRootDir) throws IOException {
        // 1. Ищем style.css в корне архива (поднимаемся от .../messages/peer_id.html на 2 уровня вверх)
        Path archiveRoot = sourceFile.toAbsolutePath().getParent().getParent();
        Path sourceCss = archiveRoot != null ? archiveRoot.resolve("../style.css") : null;

        if (sourceCss != null && Files.exists(sourceCss)) {
            // 2. Копируем style.css в общую папку выходных диалогов (vk_localized_dialogs/style.css)
            Path targetCss = outputRootDir.resolve("style.css");
            Files.copy(sourceCss, targetCss, StandardCopyOption.REPLACE_EXISTING);

            // 3. Меняем ссылку в HTML с "../../style.css" на "../style.css"
            Element cssLink = doc.selectFirst("link[href$='style.css']");
            if (cssLink != null) {
                cssLink.attr("href", "../style.css");
            }
            System.out.println("🎨 Файл стилей скопирован: " + targetCss.toAbsolutePath());
        }
    }
}