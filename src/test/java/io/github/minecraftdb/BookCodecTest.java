package io.github.minecraftdb;

public final class BookCodecTest {
    public static void main(String[] args) {
        for (String sample : new String[]{"", "Hallo Welt", "{\"name\":\"Ada\"}", "äÖß\nTürkçe", "x".repeat(159) + "\uD83D\uDE00" + "y".repeat(500), "a".repeat(16000)}) {
            var pages = BookCodec.encode(sample);
            if (!sample.equals(BookCodec.decode(pages))) throw new AssertionError("Round-trip failed");
            if (pages.size() > 100) throw new AssertionError("Too many pages");
            for (String page : pages) {
                if (page.length() > 160) throw new AssertionError("Page too large");
                if (!page.isEmpty() && Character.isHighSurrogate(page.charAt(page.length()-1))) throw new AssertionError("Split surrogate");
            }
        }
        expectFailure(() -> BookCodec.encode("x".repeat(16001)));
        expectFailure(() -> BookCodec.name("bad.name"));
        expectFailure(() -> BookCodec.name("x".repeat(25)));
        if (!BookCodec.name("kunde_001").equals("kunde_001")) throw new AssertionError();
        System.out.println("BookCodec: all tests passed (round-trip, Unicode, limits, keys).");
    }
    private static void expectFailure(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Expected failure");
    }
}
