package io.github.minecraftdb;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** MySQL value semantics: loose typing, case-insensitive text comparison, date helpers. Values are null, Long, BigDecimal, Double or String. */
final class MyValues {
    private MyValues() {}

    static Object neg(Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return -l;
        return num(v).negate();
    }

    static boolean isNum(Object v) { return v instanceof Long || v instanceof BigDecimal || v instanceof Double; }

    /** MySQL string-to-number: leading numeric prefix, otherwise 0. */
    static BigDecimal num(Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return BigDecimal.valueOf(l);
        if (v instanceof BigDecimal d) return d;
        if (v instanceof Double d) return d.isNaN() || d.isInfinite() ? BigDecimal.ZERO : BigDecimal.valueOf(d);
        if (v instanceof Boolean b) return b ? BigDecimal.ONE : BigDecimal.ZERO;
        String s = v.toString().trim();
        int i = 0, n = s.length();
        if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
        int digitsStart = i;
        while (i < n && Character.isDigit(s.charAt(i))) i++;
        if (i < n && s.charAt(i) == '.') { i++; while (i < n && Character.isDigit(s.charAt(i))) i++; }
        if (i == digitsStart || (i == digitsStart + 1 && s.charAt(digitsStart) == '.')) return BigDecimal.ZERO;
        int mant = i;
        if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            int j = i + 1; if (j < n && (s.charAt(j) == '+' || s.charAt(j) == '-')) j++;
            int k = j; while (k < n && Character.isDigit(s.charAt(k))) k++;
            if (k > j) i = k; else i = mant;
        }
        try { return new BigDecimal(s.substring(0, i)); } catch (NumberFormatException e) { return BigDecimal.ZERO; }
    }
    static long lng(Object v) {
        if (v instanceof Long l) return l;
        BigDecimal d = num(v);
        if (d == null) return 0;
        try { return d.setScale(0, RoundingMode.HALF_UP).longValueExact(); } catch (ArithmeticException e) { return d.signum() < 0 ? Long.MIN_VALUE : Long.MAX_VALUE; }
    }
    /** Normalizes a numeric result: integral values become Long. */
    static Object number(BigDecimal d) {
        if (d == null) return null;
        BigDecimal s = d.stripTrailingZeros();
        if (s.scale() <= 0 && s.precision() - s.scale() <= 18) return s.longValueExact();
        return d;
    }
    static String str(Object v) {
        if (v == null) return null;
        if (v instanceof String s) return s;
        if (v instanceof Long l) return l.toString();
        if (v instanceof BigDecimal d) return d.toPlainString();
        if (v instanceof Double d) { if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf(d.longValue()); return String.valueOf(d); }
        if (v instanceof Boolean b) return b ? "1" : "0";
        return v.toString();
    }
    static Boolean truth(Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return l != 0;
        return num(v).signum() != 0;
    }
    static Object bool(Boolean b) { return b == null ? null : b ? 1L : 0L; }

    /** Text comparison like utf8mb4_general_ci with PAD SPACE: case-insensitive, trailing spaces ignored. */
    static int textCompare(String a, String b) {
        String x = stripTrailing(a), y = stripTrailing(b);
        int n = Math.min(x.length(), y.length());
        for (int i = 0; i < n; i++) {
            char c = x.charAt(i), d = y.charAt(i);
            if (c == d) continue;
            int cu = fold(c), du = fold(d);
            if (cu != du) return cu - du;
        }
        return x.length() - y.length();
    }
    private static int fold(char c) {
        char u = Character.toUpperCase(c);
        switch (u) { case 'Ä': return 'A'; case 'Ö': return 'O'; case 'Ü': return 'U'; case 'ß': return 'S'; default: break; }
        if (u >= 'À' && u <= 'Å') return 'A';
        if (u >= 'È' && u <= 'Ë') return 'E';
        if (u >= 'Ì' && u <= 'Ï') return 'I';
        if (u >= 'Ò' && u <= 'Ö') return 'O';
        if (u >= 'Ù' && u <= 'Ü') return 'U';
        return u;
    }
    private static String stripTrailing(String s) { int e = s.length(); while (e > 0 && s.charAt(e - 1) == ' ') e--; return s.substring(0, e); }

    /** Key for grouping, DISTINCT and unique indexes: equal under compare(). */
    static Object groupKey(Object v) {
        if (v == null) return null;
        if (v instanceof String s) {
            StringBuilder b = new StringBuilder(s.length());
            String t = stripTrailing(s);
            for (int i = 0; i < t.length(); i++) b.append((char) fold(t.charAt(i)));
            return b.toString();
        }
        return num(v).stripTrailingZeros();
    }

    /** MySQL comparison. Returns null when either side is NULL. */
    static Integer compare(Object a, Object b) {
        if (a == null || b == null) return null;
        if (a instanceof String x && b instanceof String y) return textCompare(x, y);
        if (isNum(a) || isNum(b)) {
            if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
            return num(a).compareTo(num(b));
        }
        return textCompare(str(a), str(b));
    }
    /** Total order for ORDER BY: NULL first. */
    static int order(Object a, Object b) {
        if (a == null || b == null) return a == b ? 0 : a == null ? -1 : 1;
        return compare(a, b);
    }

    static boolean like(String s, String p, char esc, boolean ci) {
        if (ci) { s = s.toLowerCase(Locale.ROOT); p = p.toLowerCase(Locale.ROOT); }
        return likeAt(s, 0, p, 0, esc);
    }
    private static boolean likeAt(String s, int i, String p, int j, char esc) {
        while (j < p.length()) {
            char c = p.charAt(j);
            if (c == esc && j + 1 < p.length()) {
                if (i >= s.length() || s.charAt(i) != p.charAt(j + 1)) return false;
                i++; j += 2; continue;
            }
            if (c == '%') {
                while (j < p.length() && p.charAt(j) == '%') j++;
                if (j == p.length()) return true;
                for (int k = i; k <= s.length(); k++) if (likeAt(s, k, p, j, esc)) return true;
                return false;
            }
            if (i >= s.length()) return false;
            if (c != '_' && s.charAt(i) != c) return false;
            i++; j++;
        }
        return i == s.length();
    }

    // ------------------------------------------------------------------ dates

    static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static final DateTimeFormatter D = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    static String now() { return LocalDateTime.now().withNano(0).format(DT); }

    /** Parses 'YYYY-MM-DD[ HH:MM:SS[.fff]]', also with T. Zero dates and garbage give null. */
    static LocalDateTime dateTime(Object v) {
        if (v == null) return null;
        if (isNum(v)) {
            String s = String.valueOf(lng(v));
            if (s.length() == 8) return dateTime(s.substring(0, 4) + "-" + s.substring(4, 6) + "-" + s.substring(6));
            if (s.length() == 14) return dateTime(s.substring(0, 4) + "-" + s.substring(4, 6) + "-" + s.substring(6, 8) + " " + s.substring(8, 10) + ":" + s.substring(10, 12) + ":" + s.substring(12));
            return null;
        }
        String s = str(v).trim().replace('T', ' ');
        try {
            String[] parts = s.split(" ", 2);
            String[] d = parts[0].split("-");
            if (d.length != 3) return null;
            int y = Integer.parseInt(d[0]), m = Integer.parseInt(d[1]), day = Integer.parseInt(d[2]);
            if (y == 0 || m == 0 || day == 0) return null;
            int h = 0, mi = 0, sec = 0;
            if (parts.length > 1 && !parts[1].isBlank()) {
                String[] t = parts[1].split("[:.]");
                h = Integer.parseInt(t[0]); if (t.length > 1) mi = Integer.parseInt(t[1]); if (t.length > 2) sec = Integer.parseInt(t[2]);
            }
            return LocalDateTime.of(y, m, day, h, mi, sec);
        } catch (RuntimeException e) { return null; }
    }
    static String fmt(LocalDateTime t) { return t == null ? null : t.format(DT); }

    static LocalDateTime addInterval(LocalDateTime t, long amount, String unit) {
        return switch (unit) {
            case "MICROSECOND" -> t.plus(amount, ChronoUnit.MICROS);
            case "SECOND" -> t.plusSeconds(amount);
            case "MINUTE" -> t.plusMinutes(amount);
            case "HOUR" -> t.plusHours(amount);
            case "DAY" -> t.plusDays(amount);
            case "WEEK" -> t.plusWeeks(amount);
            case "MONTH" -> t.plusMonths(amount);
            case "QUARTER" -> t.plusMonths(3 * amount);
            case "YEAR" -> t.plusYears(amount);
            default -> throw new MyAst.MyError(1064, "42000", "unsupported interval unit " + unit);
        };
    }

    static String dateFormat(LocalDateTime t, String f) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < f.length(); i++) {
            char c = f.charAt(i);
            if (c != '%' || i + 1 >= f.length()) { b.append(c); continue; }
            char k = f.charAt(++i);
            switch (k) {
                case 'Y' -> b.append(String.format("%04d", t.getYear()));
                case 'y' -> b.append(String.format("%02d", t.getYear() % 100));
                case 'm' -> b.append(String.format("%02d", t.getMonthValue()));
                case 'c' -> b.append(t.getMonthValue());
                case 'd' -> b.append(String.format("%02d", t.getDayOfMonth()));
                case 'e' -> b.append(t.getDayOfMonth());
                case 'H' -> b.append(String.format("%02d", t.getHour()));
                case 'k' -> b.append(t.getHour());
                case 'h', 'I' -> b.append(String.format("%02d", (t.getHour() + 11) % 12 + 1));
                case 'l' -> b.append((t.getHour() + 11) % 12 + 1);
                case 'i' -> b.append(String.format("%02d", t.getMinute()));
                case 's', 'S' -> b.append(String.format("%02d", t.getSecond()));
                case 'p' -> b.append(t.getHour() < 12 ? "AM" : "PM");
                case 'M' -> b.append(t.getMonth().getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH));
                case 'b' -> b.append(t.getMonth().getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH));
                case 'W' -> b.append(t.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH));
                case 'a' -> b.append(t.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH));
                case 'j' -> b.append(String.format("%03d", t.getDayOfYear()));
                case 'w' -> b.append(t.getDayOfWeek().getValue() % 7);
                case 'T' -> b.append(String.format("%02d:%02d:%02d", t.getHour(), t.getMinute(), t.getSecond()));
                case 'r' -> b.append(String.format("%02d:%02d:%02d %s", (t.getHour() + 11) % 12 + 1, t.getMinute(), t.getSecond(), t.getHour() < 12 ? "AM" : "PM"));
                case 'f' -> b.append("000000");
                case '%' -> b.append('%');
                default -> b.append(k);
            }
        }
        return b.toString();
    }

    static long unixTime(LocalDateTime t) { return t.atZone(ZoneId.systemDefault()).toEpochSecond(); }
    static LocalDateTime fromUnix(long s) { return LocalDateTime.ofInstant(Instant.ofEpochSecond(s), ZoneId.systemDefault()); }

    static Object round(BigDecimal d, int digits) { return number(d.setScale(Math.max(digits, 0), RoundingMode.HALF_UP).setScale(digits < 0 ? digits : Math.max(digits, 0), RoundingMode.HALF_UP)); }
    static BigDecimal div(BigDecimal a, BigDecimal b) { return a.divide(b, new MathContext(24)).setScale(4, RoundingMode.HALF_UP); }
}
