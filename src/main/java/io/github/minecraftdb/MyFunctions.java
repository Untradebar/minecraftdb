package io.github.minecraftdb;

import io.github.minecraftdb.MyAst.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Scalar and aggregate functions in MySQL semantics. */
final class MyFunctions {
    private MyFunctions() {}

    static Object call(MyEngine eng, Func f, MyEngine.Env env) {
        String n = f.name();
        if (MyEngine.AGG.contains(n)) return aggregate(eng, f, env);
        // lazy functions first
        switch (n) {
            case "IF": { arity(f, 3); Boolean t = MyValues.truth(eng.eval(f.args().get(0), env)); return eng.eval(f.args().get(Boolean.TRUE.equals(t) ? 1 : 2), env); }
            case "IFNULL": { arity(f, 2); Object a = eng.eval(f.args().get(0), env); return a != null ? a : eng.eval(f.args().get(1), env); }
            case "COALESCE": { for (Expr e : f.args()) { Object v = eng.eval(e, env); if (v != null) return v; } return null; }
            default: break;
        }
        List<Object> a = new ArrayList<>(f.args().size());
        for (Expr e : f.args()) a.add(e instanceof Interval iv ? iv : eng.eval(e, env));
        switch (n) {
            // ----- information
            case "DATABASE": case "SCHEMA": return env.ses.db;
            case "VERSION": return MyEngine.VERSION;
            case "USER": case "CURRENT_USER": case "SESSION_USER": case "SYSTEM_USER": return "minecraft@localhost";
            case "CONNECTION_ID": return env.ses.id;
            case "FOUND_ROWS": return env.ses.foundRows < 0 ? 0L : env.ses.foundRows;
            case "ROW_COUNT": return env.ses.rowCount;
            case "LAST_INSERT_ID": { if (!a.isEmpty()) { env.ses.lastInsertId = MyValues.lng(a.get(0)); return a.get(0); } return env.ses.lastInsertId; }
            case "CHARSET": return "utf8mb4";
            case "COLLATION": return "utf8mb4_unicode_ci";
            case "UUID": return UUID.randomUUID().toString();
            case "SLEEP": return 0L;
            case "GET_LOCK": case "RELEASE_LOCK": case "IS_FREE_LOCK": return 1L;
            case "ROW": throw new MyAst.MyError(1241, "21000", "Operand should contain 1 column(s)");
            case "BINARY": return a.get(0);
            // ----- strings
            case "CONCAT": { StringBuilder b = new StringBuilder(); for (Object o : a) { if (o == null) return null; b.append(MyValues.str(o)); } return b.toString(); }
            case "CONCAT_WS": {
                if (a.get(0) == null) return null;
                String sep = MyValues.str(a.get(0)); StringJoiner j = new StringJoiner(sep);
                for (Object o : a.subList(1, a.size())) if (o != null) j.add(MyValues.str(o));
                return j.toString();
            }
            case "LOWER": case "LCASE": return nul(a, 0) ? null : MyValues.str(a.get(0)).toLowerCase(Locale.ROOT);
            case "UPPER": case "UCASE": return nul(a, 0) ? null : MyValues.str(a.get(0)).toUpperCase(Locale.ROOT);
            case "LENGTH": case "OCTET_LENGTH": return nul(a, 0) ? null : (long) MyValues.str(a.get(0)).getBytes(StandardCharsets.UTF_8).length;
            case "CHAR_LENGTH": case "CHARACTER_LENGTH": return nul(a, 0) ? null : (long) MyValues.str(a.get(0)).codePointCount(0, MyValues.str(a.get(0)).length());
            case "SUBSTRING": {
                if (nul(a, 0) || nul(a, 1)) return null;
                int[] cp = MyValues.str(a.get(0)).codePoints().toArray();
                long pos = MyValues.lng(a.get(1));
                long len = a.size() > 2 ? (a.get(2) == null ? -1 : MyValues.lng(a.get(2))) : Long.MAX_VALUE;
                if (len < 0 || pos == 0) return "";
                int start = (int) (pos > 0 ? pos - 1 : cp.length + pos);
                if (start < 0 || start >= cp.length) return "";
                int end = (int) Math.min(cp.length, start + Math.min(len, Integer.MAX_VALUE));
                return new String(cp, start, end - start);
            }
            case "LEFT": { if (nul(a, 0) || nul(a, 1)) return null; String s = MyValues.str(a.get(0)); int k = (int) Math.max(0, Math.min(s.length(), MyValues.lng(a.get(1)))); return s.substring(0, k); }
            case "RIGHT": { if (nul(a, 0) || nul(a, 1)) return null; String s = MyValues.str(a.get(0)); int k = (int) Math.max(0, Math.min(s.length(), MyValues.lng(a.get(1)))); return s.substring(s.length() - k); }
            case "SUBSTRING_INDEX": {
                if (nul(a, 0) || nul(a, 1) || nul(a, 2)) return null;
                String s = MyValues.str(a.get(0)), d = MyValues.str(a.get(1)); long c = MyValues.lng(a.get(2));
                if (d.isEmpty() || c == 0) return "";
                if (c > 0) { int idx = -1; for (long k = 0; k < c; k++) { idx = s.indexOf(d, idx + (k == 0 ? 0 : d.length())); if (idx < 0) return s; } return s.substring(0, idx); }
                int idx = s.length(); for (long k = 0; k < -c; k++) { idx = s.lastIndexOf(d, idx - 1); if (idx < 0) return s; }
                return s.substring(idx + d.length());
            }
            case "REPLACE": { if (nul(a, 0) || nul(a, 1) || nul(a, 2)) return null; String from = MyValues.str(a.get(1)); return from.isEmpty() ? MyValues.str(a.get(0)) : MyValues.str(a.get(0)).replace(from, MyValues.str(a.get(2))); }
            case "TRIM": {
                if (nul(a, 2) || nul(a, 1)) return null;
                String mode = MyValues.str(a.get(0)), rem = MyValues.str(a.get(1)), s = MyValues.str(a.get(2));
                if (rem.isEmpty()) return s;
                if (!mode.equals("TRAILING")) while (s.startsWith(rem)) s = s.substring(rem.length());
                if (!mode.equals("LEADING")) while (s.endsWith(rem)) s = s.substring(0, s.length() - rem.length());
                return s;
            }
            case "LTRIM": return nul(a, 0) ? null : MyValues.str(a.get(0)).replaceAll("^ +", "");
            case "RTRIM": return nul(a, 0) ? null : MyValues.str(a.get(0)).replaceAll(" +$", "");
            case "LOCATE": case "INSTR": case "POSITION": {
                Object sub = n.equals("INSTR") ? a.get(1) : a.get(0), str = n.equals("INSTR") ? a.get(0) : a.get(1);
                if (sub == null || str == null) return null;
                int from = a.size() > 2 && !n.equals("INSTR") ? (int) MyValues.lng(a.get(2)) - 1 : 0;
                return (long) MyValues.str(str).toLowerCase(Locale.ROOT).indexOf(MyValues.str(sub).toLowerCase(Locale.ROOT), Math.max(0, from)) + 1;
            }
            case "REVERSE": return nul(a, 0) ? null : new StringBuilder(MyValues.str(a.get(0))).reverse().toString();
            case "REPEAT": { if (nul(a, 0) || nul(a, 1)) return null; return MyValues.str(a.get(0)).repeat((int) Math.max(0, Math.min(100000, MyValues.lng(a.get(1))))); }
            case "SPACE": return nul(a, 0) ? null : " ".repeat((int) Math.max(0, Math.min(100000, MyValues.lng(a.get(0)))));
            case "LPAD": case "RPAD": {
                if (nul(a, 0) || nul(a, 1) || nul(a, 2)) return null;
                String s = MyValues.str(a.get(0)), p = MyValues.str(a.get(2)); int len = (int) MyValues.lng(a.get(1));
                if (len <= s.length()) return s.substring(0, Math.max(0, len));
                if (p.isEmpty()) return null;
                StringBuilder pad = new StringBuilder(); while (pad.length() < len - s.length()) pad.append(p);
                String padding = pad.substring(0, len - s.length());
                return n.equals("LPAD") ? padding + s : s + padding;
            }
            case "ASCII": case "ORD": return nul(a, 0) || MyValues.str(a.get(0)).isEmpty() ? (nul(a, 0) ? null : 0L) : (long) MyValues.str(a.get(0)).codePointAt(0);
            case "CHAR": { StringBuilder b = new StringBuilder(); for (Object o : a) if (o != null) b.appendCodePoint((int) MyValues.lng(o)); return b.toString(); }
            case "HEX": { if (nul(a, 0)) return null; Object v = a.get(0); if (MyValues.isNum(v)) return Long.toHexString(MyValues.lng(v)).toUpperCase(Locale.ROOT); return HexFormat.of().withUpperCase().formatHex(MyValues.str(v).getBytes(StandardCharsets.UTF_8)); }
            case "UNHEX": { if (nul(a, 0)) return null; try { return new String(HexFormat.of().parseHex(MyValues.str(a.get(0))), StandardCharsets.UTF_8); } catch (IllegalArgumentException e) { return null; } }
            case "MD5": return nul(a, 0) ? null : digest("MD5", MyValues.str(a.get(0)));
            case "SHA1": case "SHA": return nul(a, 0) ? null : digest("SHA-1", MyValues.str(a.get(0)));
            case "SHA2": return nul(a, 0) ? null : digest("SHA-" + (a.size() > 1 && a.get(1) != null && MyValues.lng(a.get(1)) != 0 ? MyValues.lng(a.get(1)) : 256), MyValues.str(a.get(0)));
            case "FIELD": { if (a.get(0) == null) return 0L; for (int k = 1; k < a.size(); k++) { Integer c = MyValues.compare(a.get(0), a.get(k)); if (c != null && c == 0) return (long) k; } return 0L; }
            case "FIND_IN_SET": { if (nul(a, 0) || nul(a, 1)) return null; String[] parts = MyValues.str(a.get(1)).split(",", -1); for (int k = 0; k < parts.length; k++) if (MyValues.textCompare(parts[k], MyValues.str(a.get(0))) == 0) return (long) k + 1; return 0L; }
            case "ELT": { if (nul(a, 0)) return null; long k = MyValues.lng(a.get(0)); return k >= 1 && k < a.size() ? a.get((int) k) : null; }
            case "STRCMP": { if (nul(a, 0) || nul(a, 1)) return null; return (long) Integer.signum(MyValues.textCompare(MyValues.str(a.get(0)), MyValues.str(a.get(1)))); }
            case "QUOTE": return nul(a, 0) ? "NULL" : "'" + MyValues.str(a.get(0)).replace("\\", "\\\\").replace("'", "\\'") + "'";
            case "FORMAT": {
                if (nul(a, 0)) return null;
                int d = a.size() > 1 ? (int) MyValues.lng(a.get(1)) : 0;
                java.text.DecimalFormat df = new java.text.DecimalFormat("#,##0" + (d > 0 ? "." + "0".repeat(d) : ""), java.text.DecimalFormatSymbols.getInstance(Locale.US));
                return df.format(MyValues.num(a.get(0)).setScale(Math.max(0, d), RoundingMode.HALF_UP));
            }
            case "INET_ATON": return null;
            case "JSON_EXTRACT": case "JSON_UNQUOTE": case "JSON_VALID": return json(n, a);
            // ----- numbers
            case "ABS": return nul(a, 0) ? null : a.get(0) instanceof Long l ? (Object) Math.abs(l) : MyValues.number(MyValues.num(a.get(0)).abs());
            case "CEIL": case "CEILING": return nul(a, 0) ? null : MyValues.number(MyValues.num(a.get(0)).setScale(0, RoundingMode.CEILING));
            case "FLOOR": return nul(a, 0) ? null : MyValues.number(MyValues.num(a.get(0)).setScale(0, RoundingMode.FLOOR));
            case "ROUND": return nul(a, 0) ? null : MyValues.round(MyValues.num(a.get(0)), a.size() > 1 ? (int) MyValues.lng(a.get(1)) : 0);
            case "TRUNCATE": { if (nul(a, 0)) return null; int d = (int) MyValues.lng(a.get(1)); return MyValues.number(MyValues.num(a.get(0)).setScale(d, RoundingMode.DOWN)); }
            case "MOD": { if (nul(a, 0) || nul(a, 1)) return null; BigDecimal y = MyValues.num(a.get(1)); return y.signum() == 0 ? null : MyValues.number(MyValues.num(a.get(0)).remainder(y)); }
            case "SIGN": return nul(a, 0) ? null : (long) MyValues.num(a.get(0)).signum();
            case "RAND": return a.isEmpty() ? new Random().nextDouble() : new Random(MyValues.lng(a.get(0))).nextDouble();
            case "PI": return new BigDecimal("3.141593");
            case "POW": case "POWER": { if (nul(a, 0) || nul(a, 1)) return null; return Math.pow(MyValues.num(a.get(0)).doubleValue(), MyValues.num(a.get(1)).doubleValue()); }
            case "SQRT": { if (nul(a, 0)) return null; double d = MyValues.num(a.get(0)).doubleValue(); return d < 0 ? null : Math.sqrt(d); }
            case "LN": case "LOG": { if (nul(a, 0)) return null; double d = MyValues.num(a.get(a.size() - 1)).doubleValue(); if (d <= 0) return null; return a.size() == 2 ? Math.log(d) / Math.log(MyValues.num(a.get(0)).doubleValue()) : Math.log(d); }
            case "LOG10": { if (nul(a, 0)) return null; double d = MyValues.num(a.get(0)).doubleValue(); return d <= 0 ? null : Math.log10(d); }
            case "EXP": return nul(a, 0) ? null : Math.exp(MyValues.num(a.get(0)).doubleValue());
            case "GREATEST": case "LEAST": {
                Object best = null;
                for (Object o : a) { if (o == null) return null; if (best == null || (n.equals("GREATEST") ? MyValues.compare(o, best) > 0 : MyValues.compare(o, best) < 0)) best = o; }
                return best;
            }
            case "NULLIF": { Integer c = MyValues.compare(a.get(0), a.get(1)); return c != null && c == 0 ? null : a.get(0); }
            case "ISNULL": return MyValues.bool(a.get(0) == null);
            case "CONV": { if (nul(a, 0)) return null; try { return Long.toString(Long.parseLong(MyValues.str(a.get(0)), (int) MyValues.lng(a.get(1))), (int) MyValues.lng(a.get(2))).toUpperCase(Locale.ROOT); } catch (NumberFormatException e) { return "0"; } }
            case "BIT_COUNT": return nul(a, 0) ? null : (long) Long.bitCount(MyValues.lng(a.get(0)));
            // ----- dates
            case "NOW": case "SYSDATE": case "LOCALTIMESTAMP": return MyValues.now();
            case "UTC_TIMESTAMP": return LocalDateTime.now(java.time.ZoneOffset.UTC).withNano(0).format(MyValues.DT);
            case "UTC_DATE": return java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString();
            case "CURDATE": return java.time.LocalDate.now().toString();
            case "CURTIME": case "UTC_TIME": return java.time.LocalTime.now().withNano(0).toString();
            case "UNIX_TIMESTAMP": { if (a.isEmpty()) return System.currentTimeMillis() / 1000; LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null ? (a.get(0) == null ? null : 0L) : MyValues.unixTime(t); }
            case "FROM_UNIXTIME": { if (nul(a, 0)) return null; LocalDateTime t = MyValues.fromUnix(MyValues.lng(a.get(0))); return a.size() > 1 ? MyValues.dateFormat(t, MyValues.str(a.get(1))) : MyValues.fmt(t); }
            case "DATE": { LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null ? zeroDatePart(a.get(0), true) : t.toLocalDate().toString(); }
            case "TIME": { if (nul(a, 0)) return null; String s = MyValues.str(a.get(0)); int sp = s.indexOf(' '); return sp >= 0 ? s.substring(sp + 1) : s; }
            case "YEAR": case "MONTH": case "DAY": case "DAYOFMONTH": case "HOUR": case "MINUTE": case "SECOND": case "DAYOFWEEK": case "DAYOFYEAR": case "WEEKDAY": case "QUARTER": case "WEEK": case "YEARWEEK": {
                LocalDateTime t = MyValues.dateTime(a.get(0));
                if (t == null) return a.get(0) == null ? null : n.equals("YEAR") || n.equals("MONTH") || n.equals("DAY") || n.equals("DAYOFMONTH") ? 0L : null;
                return switch (n) {
                    case "YEAR" -> (long) t.getYear(); case "MONTH" -> (long) t.getMonthValue(); case "DAY", "DAYOFMONTH" -> (long) t.getDayOfMonth();
                    case "HOUR" -> (long) t.getHour(); case "MINUTE" -> (long) t.getMinute(); case "SECOND" -> (long) t.getSecond();
                    case "DAYOFWEEK" -> (long) (t.getDayOfWeek().getValue() % 7 + 1); case "WEEKDAY" -> (long) (t.getDayOfWeek().getValue() - 1);
                    case "DAYOFYEAR" -> (long) t.getDayOfYear(); case "QUARTER" -> (long) ((t.getMonthValue() - 1) / 3 + 1);
                    case "WEEK" -> (long) week(t, a.size() > 1 ? (int) MyValues.lng(a.get(1)) : 0);
                    default -> (long) (t.getYear() * 100 + week(t, 0));
                };
            }
            case "MONTHNAME": { LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null ? null : t.getMonth().getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH); }
            case "DAYNAME": { LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null ? null : t.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH); }
            case "DATE_FORMAT": { LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null || a.get(1) == null ? null : MyValues.dateFormat(t, MyValues.str(a.get(1))); }
            case "STR_TO_DATE": return nul(a, 0) ? null : MyValues.fmt(MyValues.dateTime(a.get(0)));
            case "LAST_DAY": { LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null ? null : t.toLocalDate().withDayOfMonth(t.toLocalDate().lengthOfMonth()).toString(); }
            case "DATEDIFF": { LocalDateTime x = MyValues.dateTime(a.get(0)), y = MyValues.dateTime(a.get(1)); return x == null || y == null ? null : ChronoUnit.DAYS.between(y.toLocalDate(), x.toLocalDate()); }
            case "TO_DAYS": { LocalDateTime t = MyValues.dateTime(a.get(0)); return t == null ? null : t.toLocalDate().toEpochDay() + 719528; }
            case "TIMESTAMPDIFF": {
                LocalDateTime x = MyValues.dateTime(a.get(1)), y = MyValues.dateTime(a.get(2));
                if (x == null || y == null) return null;
                return switch (MyValues.str(a.get(0))) {
                    case "SECOND" -> ChronoUnit.SECONDS.between(x, y); case "MINUTE" -> ChronoUnit.MINUTES.between(x, y); case "HOUR" -> ChronoUnit.HOURS.between(x, y);
                    case "DAY" -> ChronoUnit.DAYS.between(x, y); case "WEEK" -> ChronoUnit.WEEKS.between(x, y); case "MONTH" -> ChronoUnit.MONTHS.between(x, y);
                    case "QUARTER" -> ChronoUnit.MONTHS.between(x, y) / 3; case "YEAR" -> ChronoUnit.YEARS.between(x, y);
                    default -> throw new MyAst.MyError(1064, "42000", "unsupported unit");
                };
            }
            case "TIMESTAMPADD": { LocalDateTime t = MyValues.dateTime(a.get(2)); return t == null || a.get(1) == null ? null : MyValues.fmt(MyValues.addInterval(t, MyValues.lng(a.get(1)), MyValues.str(a.get(0)))); }
            case "DATE_ADD": case "DATE_SUB": {
                Object base = a.get(0); LocalDateTime t = MyValues.dateTime(base);
                if (t == null) return null;
                long amount; String unit;
                if (a.get(1) instanceof Interval iv) { Object v = eng.eval(iv.amount(), env); if (v == null) return null; amount = MyValues.lng(v); unit = iv.unit(); }
                else { amount = MyValues.lng(a.get(1)); unit = "DAY"; }
                if (n.equals("DATE_SUB")) amount = -amount;
                LocalDateTime r = MyValues.addInterval(t, amount, unit);
                boolean dateOnly = MyValues.str(base).trim().length() <= 10 && Set.of("DAY", "WEEK", "MONTH", "QUARTER", "YEAR").contains(unit);
                return dateOnly ? r.toLocalDate().toString() : MyValues.fmt(r);
            }
            case "CONVERT_TZ": return a.get(0);
            case "EXTRACT": { LocalDateTime t = MyValues.dateTime(a.get(1)); if (t == null) return null; return call(eng, new Func(MyValues.str(a.get(0)).equals("DAY") ? "DAY" : MyValues.str(a.get(0)), List.of(new Lit(MyValues.fmt(t))), false, false, null, null), env); }
            default: throw new MyAst.MyError(1305, "42000", "FUNCTION " + n.toLowerCase(Locale.ROOT) + " does not exist in MinecraftDB");
        }
    }

    private static Object zeroDatePart(Object v, boolean date) {
        if (v == null) return null;
        String s = MyValues.str(v);
        return s.startsWith("0000-00-00") ? "0000-00-00" : null;
    }
    private static int week(LocalDateTime t, int mode) {
        java.time.temporal.WeekFields wf = (mode % 2 == 0) ? java.time.temporal.WeekFields.SUNDAY_START : java.time.temporal.WeekFields.ISO;
        return t.get(wf.weekOfYear());
    }
    private static String digest(String alg, String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance(alg).digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { return null; }
    }
    private static Object json(String n, List<Object> a) {
        if (nul(a, 0)) return null;
        String s = MyValues.str(a.get(0));
        try {
            com.google.gson.JsonElement e = com.google.gson.JsonParser.parseString(s);
            if (n.equals("JSON_VALID")) return 1L;
            if (n.equals("JSON_UNQUOTE")) return e.isJsonPrimitive() ? e.getAsString() : s;
            String path = MyValues.str(a.get(1));
            if (!path.startsWith("$")) return null;
            for (String part : path.substring(1).split("\\.")) {
                if (part.isEmpty()) continue;
                if (e == null || !e.isJsonObject()) return null;
                e = e.getAsJsonObject().get(part.replace("\"", ""));
            }
            return e == null ? null : e.toString();
        } catch (RuntimeException ex) { return n.equals("JSON_VALID") ? 0L : null; }
    }
    private static boolean nul(List<Object> a, int i) { return i >= a.size() || a.get(i) == null; }
    private static void arity(Func f, int n) { if (f.args().size() != n) throw new MyAst.MyError(1582, "42000", "Incorrect parameter count in the call to native function '" + f.name() + "'"); }

    static Object aggregate(MyEngine eng, Func f, MyEngine.Env env) {
        List<Object[][]> group = env.group;
        if (group == null) group = Collections.singletonList(env.tuple); // aggregate in a non-grouped context: the current tuple only
        if (f.star()) return (long) group.size();
        List<Object> vals = new ArrayList<>();
        List<Object[]> sortKeys = new ArrayList<>();
        for (Object[][] t : group) {
            MyEngine.Env e = eng.new Env(env.sources, t, null, env.outer, env.ses);
            Object v;
            if (f.name().equals("GROUP_CONCAT") || f.name().equals("COUNT") && f.args().size() > 1) {
                StringBuilder b = new StringBuilder(); boolean isNull = false;
                for (Expr x : f.args()) { Object o = eng.eval(x, e); if (o == null) { isNull = true; break; } b.append(MyValues.str(o)); }
                v = isNull ? null : b.toString();
            } else v = eng.eval(f.args().get(0), e);
            if (v == null) continue;
            vals.add(v);
            if (f.order() != null) { Object[] k = new Object[f.order().size()]; for (int i = 0; i < k.length; i++) k[i] = eng.eval(f.order().get(i).e(), e); sortKeys.add(k); }
        }
        if (f.distinct()) {
            Set<Object> seen = new HashSet<>(); List<Object> d = new ArrayList<>(); List<Object[]> dk = new ArrayList<>();
            for (int i = 0; i < vals.size(); i++) if (seen.add(MyValues.groupKey(vals.get(i)))) { d.add(vals.get(i)); if (!sortKeys.isEmpty()) dk.add(sortKeys.get(i)); }
            vals = d; sortKeys = dk;
        }
        switch (f.name()) {
            case "COUNT": return (long) vals.size();
            case "MIN": case "MAX": {
                Object best = null;
                for (Object o : vals) if (best == null || (f.name().equals("MIN") ? MyValues.compare(o, best) < 0 : MyValues.compare(o, best) > 0)) best = o;
                return best;
            }
            case "SUM": case "AVG": {
                if (vals.isEmpty()) return null;
                BigDecimal s = BigDecimal.ZERO; for (Object o : vals) s = s.add(MyValues.num(o));
                return f.name().equals("SUM") ? MyValues.number(s) : MyValues.div(s, BigDecimal.valueOf(vals.size()));
            }
            case "BIT_AND": { long r = -1; for (Object o : vals) r &= MyValues.lng(o); return r; }
            case "BIT_OR": { long r = 0; for (Object o : vals) r |= MyValues.lng(o); return r; }
            case "GROUP_CONCAT": {
                if (vals.isEmpty()) return null;
                List<Integer> idx = new ArrayList<>(); for (int i = 0; i < vals.size(); i++) idx.add(i);
                if (f.order() != null && !sortKeys.isEmpty()) {
                    List<Object[]> keys = sortKeys;
                    idx.sort((x, y) -> { for (int k = 0; k < f.order().size(); k++) { int r = MyValues.order(keys.get(x)[k], keys.get(y)[k]); if (r != 0) return f.order().get(k).desc() ? -r : r; } return 0; });
                }
                StringJoiner j = new StringJoiner(f.separator() == null ? "," : f.separator());
                for (int i : idx) j.add(MyValues.str(vals.get(i)));
                String s = j.toString();
                return s.length() > 1024 ? s.substring(0, 1024) : s;
            }
            default: {
                if (vals.isEmpty()) return null;
                double mean = 0; for (Object o : vals) mean += MyValues.num(o).doubleValue(); mean /= vals.size();
                double var = 0; for (Object o : vals) { double d = MyValues.num(o).doubleValue() - mean; var += d * d; } var /= vals.size();
                return f.name().equals("VARIANCE") ? var : Math.sqrt(var);
            }
        }
    }
}
