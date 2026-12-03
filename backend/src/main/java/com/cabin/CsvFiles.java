package com.cabin;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;

final class CsvFiles {
    private CsvFiles() {}

    record Line(long rowNumber, Map<String, Object> data) {}

    static List<Line> parse(String contents) {
        if (contents.startsWith("\uFEFF")) contents = contents.substring(1);
        try (var parser = CSVFormat.DEFAULT.withFirstRecordAsHeader().parse(new StringReader(contents))) {
            var result = new ArrayList<Line>();
            for (var record : parser) {
                Fields.check(record.isConsistent(), 422, "INVALID_CSV", "第 " + (record.getRecordNumber() + 1) + " 行列数不符");
                result.add(new Line(record.getRecordNumber() + 1, new LinkedHashMap<>(record.toMap())));
            }
            return result;
        } catch (IOException | IllegalArgumentException | IllegalStateException e) {
            throw Fields.bad("INVALID_CSV", "CSV 结构无效");
        }
    }

    static String print(List<Map<String, Object>> rows, List<String> columns) {
        var output = new StringWriter();
        output.write('\uFEFF');
        try (var printer = new CSVPrinter(output, CSVFormat.DEFAULT.withHeader(columns.toArray(String[]::new)))) {
            for (var row : rows) {
                var cells = columns.stream().map(column -> safe(row.get(column))).toList();
                printer.printRecord(cells);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return output.toString();
    }

    private static Object safe(Object value) {
        if (!(value instanceof String string) || string.isEmpty()) return value;
        if (string.matches("-?[0-9]+(\\.[0-9]{1,2})?")) return string;
        String visible = string.stripLeading();
        if (!visible.isEmpty() && "=+-@".indexOf(visible.charAt(0)) >= 0) return "'" + string;
        if (string.startsWith("\t") || string.startsWith("\r") || string.startsWith("\n")) return "'" + string;
        return string;
    }
}
