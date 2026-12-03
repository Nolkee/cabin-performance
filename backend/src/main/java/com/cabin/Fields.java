package com.cabin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

final class Fields {
    static final String RULE_SET = "CABIN-1.1";

    private Fields() {}

    static Map<String, Object> row(Object... entries) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
        return result;
    }

    static String str(Map<String, ?> row, String field) {
        Object value = row.get(field);
        return value == null ? "" : value.toString();
    }

    static String required(Map<String, ?> row, String field) {
        String value = str(row, field);
        check(!value.isBlank(), 422, "REQUIRED", field + " 必填");
        return value;
    }

    static int number(Map<String, ?> row, String field) {
        try {
            return Integer.parseInt(required(row, field));
        } catch (NumberFormatException e) {
            throw bad("INVALID_NUMBER", field + " 须为整数");
        }
    }

    static BigDecimal money(Map<String, ?> row, String field) {
        try {
            return new BigDecimal(required(row, field)).setScale(2, RoundingMode.UNNECESSARY);
        } catch (NumberFormatException | ArithmeticException e) {
            throw bad("INVALID_POINTS", field + " 须为最多两位小数的十进制数");
        }
    }

    static String decimal(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static LocalDate date(Map<String, ?> row, String field) {
        try {
            return LocalDate.parse(required(row, field));
        } catch (DateTimeParseException e) {
            throw bad("INVALID_DATE", field + " 日期无效");
        }
    }

    static OffsetDateTime time(Map<String, ?> row, String field) {
        try {
            return OffsetDateTime.parse(required(row, field)).atZoneSameInstant(Cabin.ZONE).toOffsetDateTime();
        } catch (DateTimeParseException e) {
            throw bad("INVALID_DATE", field + " 须为带时区的日期时间");
        }
    }

    static String id() {
        return UUID.randomUUID().toString();
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void lock(Map<String, ?> saved, Map<String, ?> command) {
        check(number(saved, "version") == number(command, "expected_version"), 409, "VERSION_CONFLICT", "资源版本已变化，请刷新");
    }

    static void check(boolean condition, int status, String code, String message) {
        if (!condition) throw new Problem(status, code, message);
    }

    static Problem bad(String code, String message) {
        return new Problem(422, code, message);
    }

    static void allow(boolean allowed) {
        check(allowed, 403, "FORBIDDEN", "当前身份无权执行此操作");
    }

    static final class Problem extends RuntimeException {
        final int status;
        final String code;

        Problem(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
