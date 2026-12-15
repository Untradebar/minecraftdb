package io.github.minecraftdb;

import java.util.List;

public final class BookLayoutTest {
    public static void main(String[] args) {
        int checks = 0;
        for (String v : new String[]{"", "Hallo", "{\"name\":\"Ada\",\"adresse\":{\"stadt\":\"Berlin\"},\"tags\":[1,2,3]}",
                "[1,2,3]", "{kein json", "x".repeat(15840), "a".repeat(16000), "{\"big\":\"" + "y".repeat(15000) + "\"}",
                "Grüße 📚 \u00a7c not a format code"}) {
            BookLayout.Layout l = BookLayout.build("kunden", "ada", 7, v);
            if (!v.equals(BookLayout.extract(l.pages(), l.dataStart(), l.dataCount()))) throw new AssertionError("value changed: " + v.length());
            if (l.pages().size() > BookLayout.MAX_BOOK_PAGES) throw new AssertionError("too many pages");
            checks += 2;
        }
        BookLayout.Layout json = BookLayout.build("kunden", "ada", 3, "{\"name\":\"Ada\"}");
        if (json.dataStart() != 1 || !json.pages().get(0).contains("ada") || !json.pages().get(0).contains("Version 3")) throw new AssertionError("cover");
        if (json.pages().size() != 3 || !json.pages().get(2).contains("\"name\": \"Ada\"")) throw new AssertionError("pretty view");
        BookLayout.Layout plain = BookLayout.build("t", "k", 1, "nur text");
        if (plain.pages().size() != 2) throw new AssertionError("no pretty for plain text");
        BookLayout.Layout full = BookLayout.build("t", "k", 1, "a".repeat(16000));
        if (full.dataStart() != 0 || full.pages().size() != 100) throw new AssertionError("full book keeps all data pages");
        if (!"legacy".equals(BookLayout.extract(List.of("leg", "acy"), null, null))) throw new AssertionError("legacy books");
        try { BookLayout.extract(List.of("a"), 1, 5); throw new AssertionError("corrupt not detected"); } catch (IllegalStateException expected) {}
        checks += 6;
        System.out.println("BookLayout: all " + checks + " checks passed (value preserved, cover, pretty JSON, full books, legacy, corruption).");
    }
}
