package io.github.minecraftdb;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** A deliberately conservative page format; the payload is the visible text itself. */
public final class BookCodec {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_-]{1,24}");
    public static final int PAGE_LENGTH = 160;
    public static final int MAX_PAGES = 100;
    private BookCodec() {}

    public static String name(String value) {
        if (value == null || !NAME.matcher(value).matches()) {
            throw new IllegalArgumentException("Names: 1-24 characters (A-Z, a-z, 0-9, _, -).");
        }
        return value;
    }

    public static List<String> encode(String text) {
        if (text == null) throw new IllegalArgumentException("Missing value.");
        List<String> pages = new ArrayList<>();
        if (text.isEmpty()) return List.of("");
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + PAGE_LENGTH, text.length());
            // Do not split a UTF-16 surrogate pair between pages.
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))
                    && Character.isLowSurrogate(text.charAt(end))) end--;
            pages.add(text.substring(start, end));
            if (pages.size() > MAX_PAGES) throw new IllegalArgumentException("Record exceeds 100 pages.");
            start = end;
        }
        return List.copyOf(pages);
    }

    public static String decode(List<String> pages) { return String.join("", pages); }
}
