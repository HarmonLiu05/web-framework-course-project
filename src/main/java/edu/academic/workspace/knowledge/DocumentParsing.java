package edu.academic.workspace.knowledge;

import edu.academic.workspace.common.ApiException;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

@Component
public class DocumentParsing {
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\h+(.+?)\\h*#*\\h*$");
    private static final int CHUNK_SIZE = 750;
    private static final int OVERLAP = 100;
    private static final int MAX_CHUNKS = 1600;

    enum Format { PDF, TXT, MARKDOWN }
    record Fragment(Integer page, String section, String text) {}

    public String preview(String name, byte[] file, int limit) {
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        try {
            String text = switch (extension) {
                case "pdf" -> previewPdf(file, limit);
                case "docx" -> previewDocx(file, limit);
                case "txt", "md", "markdown", "csv" -> decode(file);
                default -> throw ApiException.badRequest("这类文件可以下载，文字预览支持 PDF、DOCX、TXT、Markdown 和 CSV。");
            };
            text = text.replace("\u0000", "").strip();
            if (text.isBlank()) {
                throw ApiException.badRequest("文件没有可提取的文字。");
            }
            return text.length() <= limit ? text : text.substring(0,
                Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit) + "\n…";
        } catch (IOException | XMLStreamException ex) {
            throw ApiException.badRequest("无法读取文件文字，请检查文件是否损坏、加密或使用了其他文本编码。");
        }
    }

    private static String previewPdf(byte[] file, int limit) throws IOException {
        try (var document = Loader.loadPDF(file)) {
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            StringBuilder text = new StringBuilder();
            for (int page = 1; page <= document.getNumberOfPages() && text.length() <= limit; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                text.append(stripper.getText(document));
            }
            return text.toString();
        }
    }

    private static String previewDocx(byte[] file, int limit) throws IOException, XMLStreamException {
        int remaining = 16 * 1024 * 1024;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                byte[] bytes = zip.readNBytes(remaining + 1);
                remaining -= bytes.length;
                if (remaining < 0) {
                    throw new IOException("DOCX preview is too large");
                }
                if ("word/document.xml".equals(entry.getName())) {
                    XMLInputFactory factory = XMLInputFactory.newFactory();
                    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
                    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
                    var reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
                    try {
                        StringBuilder text = new StringBuilder();
                        while (reader.hasNext() && text.length() <= limit) {
                            int event = reader.next();
                            if (event == XMLStreamConstants.START_ELEMENT && "t".equals(reader.getLocalName())) {
                                text.append(reader.getElementText());
                            } else if (event == XMLStreamConstants.END_ELEMENT && "p".equals(reader.getLocalName())) {
                                text.append('\n');
                            }
                        }
                        return text.toString();
                    } finally {
                        reader.close();
                    }
                }
            }
        }
        throw new IOException("DOCX document is missing");
    }

    List<Fragment> parse(Format format, byte[] file) {
        var chunks = new ArrayList<Fragment>();
        try {
            switch (format) {
                case PDF -> parsePdf(file, chunks);
                case TXT -> split(decode(file), null, null, chunks);
                case MARKDOWN -> parseMarkdown(decode(file), chunks);
            }
        } catch (IOException ex) {
            throw ApiException.badRequest("无法解析文档。请检查 PDF 是否损坏或加密，文本是否为 UTF-8。");
        }
        if (chunks.isEmpty()) {
            throw ApiException.badRequest("文档没有可提取的文本。请上传文本型 PDF 或 UTF-8 文本。");
        }
        return chunks;
    }

    List<Fragment> parse(Format format, Path path) {
        var chunks = new ArrayList<Fragment>();
        try {
            if (format == Format.PDF) {
                try (var document = Loader.loadPDF(path.toFile(), IOUtils.createTempFileOnlyStreamCache())) {
                    parsePdf(document, chunks);
                }
            } else {
                try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    int limit = MAX_CHUNKS * CHUNK_SIZE;
                    char[] text = new char[limit + 1];
                    int size = 0;
                    while (size < text.length) {
                        int read = reader.read(text, size, text.length - size);
                        if (read == -1) break;
                        size += read;
                    }
                    if (size > limit) {
                        throw ApiException.badRequest("文档文本过长，请拆分为较小的文件后再建立索引。");
                    }
                    String decoded = new String(text, 0, size).replaceFirst("^\\uFEFF", "");
                    if (format == Format.MARKDOWN) parseMarkdown(decoded, chunks);
                    else split(decoded, null, null, chunks);
                }
            }
        } catch (IOException ex) {
            throw ApiException.badRequest("无法解析文档。请检查 PDF 是否损坏或加密，文本是否为 UTF-8。");
        }
        if (chunks.isEmpty()) {
            throw ApiException.badRequest("文档没有可提取的文本。请上传文本型 PDF 或 UTF-8 文本。");
        }
        return chunks;
    }

    private static void parsePdf(byte[] file, List<Fragment> chunks) throws IOException {
        try (var document = Loader.loadPDF(file)) {
            parsePdf(document, chunks);
        }
    }

    private static void parsePdf(PDDocument document, List<Fragment> chunks) throws IOException {
        var stripper = new PDFTextStripper();
        stripper.setSortByPosition(true);
        for (int page = 1; page <= document.getNumberOfPages(); page++) {
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            split(stripper.getText(document), page, null, chunks);
        }
    }

    private static void parseMarkdown(String text, List<Fragment> chunks) {
        String section = null;
        var buffer = new StringBuilder();
        for (String line : text.split("\\R", -1)) {
            var heading = HEADING.matcher(line);
            if (heading.matches()) {
                split(buffer.toString(), null, section, chunks);
                buffer.setLength(0);
                String title = heading.group(1).strip();
                section = title.length() <= 240 ? title : title.substring(0, 240);
            }
            buffer.append(line).append('\n');
        }
        split(buffer.toString(), null, section, chunks);
    }

    private static String decode(byte[] file) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file)).toString().replaceFirst("^\\uFEFF", "");
    }

    private static void split(String text, Integer page, String section, List<Fragment> chunks) {
        text = text.replace("\u0000", "").strip();
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + CHUNK_SIZE, text.length());
            if (end < text.length()) {
                int newline = text.lastIndexOf('\n', end - 1);
                if (newline > start + CHUNK_SIZE / 2) {
                    end = newline + 1;
                }
                if (Character.isLowSurrogate(text.charAt(end))) {
                    end--;
                }
            }
            String fragment = text.substring(start, end).strip();
            if (!fragment.isEmpty()) {
                if (chunks.size() >= MAX_CHUNKS) {
                    throw ApiException.badRequest("文档文本过长，请拆分为较小的文件后再上传。");
                }
                chunks.add(new Fragment(page, section, fragment));
            }
            if (end == text.length()) {
                break;
            }
            start = end - OVERLAP;
            if (Character.isLowSurrogate(text.charAt(start))) {
                start--;
            }
        }
    }
}
