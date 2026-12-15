package io.github.minecraftdb;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;

/**
 * Human-friendly book layout. Display pages (cover, formatted JSON) never change the stored value:
 * the value is exactly the data pages [dataStart, dataStart + dataCount).
 */
public final class BookLayout {
    public static final int MAX_BOOK_PAGES = 100;
    private static final int LINES_PER_PAGE = 12;
    private BookLayout() {}

    public record Layout(List<String> pages, int dataStart, int dataCount) {}

    public static Layout build(String table, String key, long version, String value) {
        List<String> data = BookCodec.encode(value);
        List<String> pages = new ArrayList<>();
        List<String> pretty = prettyPages(value);
        boolean cover = data.size() < MAX_BOOK_PAGES;
        boolean withPretty = cover && !pretty.isEmpty() && 1 + data.size() + pretty.size() <= MAX_BOOK_PAGES;
        if (cover) pages.add(cover(table, key, version, value.length(), data.size(), withPretty));
        int start = pages.size();
        pages.addAll(data);
        if (withPretty) pages.addAll(pretty);
        return new Layout(List.copyOf(pages), start, data.size());
    }

    public static String extract(List<String> pages, Integer start, Integer count) {
        if (start == null && count == null) return BookCodec.decode(pages); // books from 0.1 - 0.3
        if (start == null || count == null || start < 0 || count < 1 || start > pages.size() || count > pages.size() - start) throw new IllegalStateException("corrupt page layout");
        return BookCodec.decode(pages.subList(start, start + count));
    }

    static String cover(String table, String key, long version, int chars, int dataPages, boolean pretty) {
        return "\u00a78\u00a7lMinecraftDB\u00a7r\n\n\u00a70\u00a7l" + key + "\u00a7r\n\u00a78Tabelle: " + table
                + "\n\u00a78Version " + version + "\n\u00a78" + chars + " Zeichen\n\n\u00a77Daten: Seite 2" + (dataPages > 1 ? "-" + (1 + dataPages) : "")
                + (pretty ? "\n\u00a77Formatiert: ab Seite " + (2 + dataPages) : "");
    }

    /** Above this size the formatted copy is skipped: parsing and paging large JSON on the main thread costs more than it helps a reader. */
    static final int PRETTY_MAX_CHARS = 4000;

    /** Pretty JSON split into readable pages, or empty if the value is not a JSON object/array or too large. */
    static List<String> prettyPages(String value) {
        if (value.length() > PRETTY_MAX_CHARS) return List.of();
        String t = value.strip();
        if (!(t.startsWith("{") || t.startsWith("["))) return List.of();
        JsonElement e;
        try { e = JsonParser.parseString(t); } catch (RuntimeException ex) { return List.of(); }
        if (!e.isJsonObject() && !e.isJsonArray()) return List.of();
        String pretty = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(e);
        List<String> lines = new ArrayList<>();
        for (String line : pretty.split("\n")) {
            while (line.length() > 120) {
                int end = 120;
                if (Character.isHighSurrogate(line.charAt(end - 1)) && Character.isLowSurrogate(line.charAt(end))) end--;
                lines.add(line.substring(0, end)); line = line.substring(end);
            }
            lines.add(line);
        }
        List<String> pages = new ArrayList<>();
        StringBuilder page = new StringBuilder("\u00a78[formatiert]\u00a70\n");
        int n = 1;
        for (String line : lines) {
            if (n >= LINES_PER_PAGE || page.length() + line.length() > 240) {
                pages.add(page.toString().stripTrailing());
                page = new StringBuilder(); n = 0;
            }
            page.append(line).append('\n'); n++;
        }
        if (!page.isEmpty()) pages.add(page.toString().stripTrailing());
        return pages;
    }
}
