package com.mordor.kelly.kelsy.document;

import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

public final class ExcelQuery {
    private ExcelQuery() {}

    public record Filter(String column, String type, String operator, String value) {}
    public record Request(String sheet, int headerRow, String range, List<Filter> filters,
                          String groupColumn, String sumColumn, boolean descending, int limit) {}
    public record Group(String label, int count, BigDecimal sum) {}
    public record Result(int scannedRows, int matchedRows, int filterBlank, int filterInvalid,
                         int amountBlank, int amountInvalid, int formulaCacheMissing, List<Group> groups,
                         boolean truncated) {}

    private static final class GroupTotals {
        int count;
        BigDecimal sum = BigDecimal.ZERO;
    }

    public static Result execute(XSSFSheet sheet, Request request) throws IOException {
        var bounds = ExcelRead.Bounds.of(request.range());
        if (request.headerRow() < 1 || request.headerRow() > bounds.firstRow()
                || request.limit() < 1 || request.limit() > 100 || request.filters().size() > 8) {
            throw new IOException("表头必须在数据范围之前，每次最多返回 100 组");
        }
        if (bounds.lastRow() - bounds.firstRow() > 200000) {
            throw new IOException("目标范围过大，未完成统计");
        }
        int groupColumn = column(request.groupColumn(), bounds);
        int sumColumn = column(request.sumColumn(), bounds);
        var filters = new ArrayList<Predicate>();
        for (Filter filter : request.filters()) {
            int index = column(filter.column(), bounds);
            if (index < 0 || !List.of("eq", "ne", "lt", "lte", "gt", "gte", "contains").contains(filter.operator())
                    || (filter.operator().equals("contains") && !filter.type().equals("text"))) {
                throw new IOException("不支持的筛选条件");
            }
            filters.add(new Predicate(index, filter, typed(filter.value(), filter.type())));
        }
        var groups = new LinkedHashMap<String, GroupTotals>();
        int scanned = 0, matched = 0, filterBlank = 0, filterInvalid = 0;
        int amountBlank = 0, amountInvalid = 0, missing = 0;
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        for (int rowNumber = bounds.firstRow(); rowNumber <= bounds.lastRow(); rowNumber++) {
            if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) {
                throw new IOException("查询超时，未完成统计");
            }
            scanned++;
            XSSFRow row = sheet.getRow(rowNumber);
            if (row == null) {
                continue;
            }
            boolean matches = true;
            for (Predicate predicate : filters) {
                var value = ExcelRead.cell(row.getCell(predicate.column()), "");
                if (value.value() == null || value.value().toString().isBlank()) {
                    if (value.kind().equals("FORMULA_CACHE_MISSING")) {
                        missing++;
                    }
                    filterBlank++;
                    matches = false;
                    continue;
                }
                try {
                    matches &= predicate.matches(value);
                } catch (IllegalArgumentException | java.time.DateTimeException e) {
                    filterInvalid++;
                    matches = false;
                }
            }
            if (!matches) {
                continue;
            }
            matched++;
            String label = "";
            if (groupColumn >= 0) {
                var value = ExcelRead.cell(row.getCell(groupColumn), "");
                if (value.kind().equals("FORMULA_CACHE_MISSING")) {
                    missing++;
                }
                label = value.value() == null ? "(空白)" : value.value().toString();
            }
            var totals = groups.computeIfAbsent(label, key -> new GroupTotals());
            totals.count++;
            if (groups.size() > 20000) {
                throw new IOException("分组过多，未完成统计");
            }
            if (sumColumn >= 0) {
                var amount = ExcelRead.cell(row.getCell(sumColumn), "");
                if (amount.value() == null || amount.value().toString().isBlank()) {
                    if (amount.kind().equals("FORMULA_CACHE_MISSING")) {
                        missing++;
                    }
                    amountBlank++;
                } else {
                    try {
                        if (!List.of("TEXT", "NUMBER").contains(amount.kind())) {
                            throw new NumberFormatException();
                        }
                        totals.sum = totals.sum.add(decimal(amount.value().toString()));
                    } catch (NumberFormatException e) {
                        amountInvalid++;
                    }
                }
            }
        }
        if (groupColumn < 0 && groups.isEmpty()) {
            groups.put("", new GroupTotals());
        }
        var order = sumColumn < 0 ? Comparator.comparingInt(Group::count) : Comparator.comparing(Group::sum);
        if (request.descending()) {
            order = order.reversed();
        }
        var result = groups.entrySet().stream()
                .map(entry -> new Group(entry.getKey(), entry.getValue().count, entry.getValue().sum))
                .sorted(order.thenComparing(Group::label)).limit(request.limit()).toList();
        return new Result(scanned, matched, filterBlank, filterInvalid, amountBlank, amountInvalid, missing,
                result, groups.size() > result.size());
    }

    private record Predicate(int column, Filter filter, Object expected) {
        boolean matches(ExcelRead.Cell cell) {
            if (cell.kind().equals("ERROR")) {
                throw new IllegalArgumentException("无效的单元格");
            }
            String raw = cell.value().toString();
            Object actual = typed(raw, filter.type());
            int comparison = switch (filter.type()) {
                case "number" -> ((BigDecimal) actual).compareTo((BigDecimal) expected);
                case "date" -> ((LocalDate) actual).compareTo((LocalDate) expected);
                default -> ((String) actual).compareTo((String) expected);
            };
            return switch (filter.operator()) {
                case "eq" -> comparison == 0;
                case "ne" -> comparison != 0;
                case "lt" -> comparison < 0;
                case "lte" -> comparison <= 0;
                case "gt" -> comparison > 0;
                case "gte" -> comparison >= 0;
                default -> raw.contains((String) expected);
            };
        }
    }

    private static Object typed(String value, String type) {
        return switch (type) {
            case "number" -> decimal(value);
            case "date" -> LocalDate.parse(value.contains("T") ? value.substring(0, value.indexOf('T')) : value.strip());
            case "text" -> value;
            default -> throw new IllegalArgumentException("筛选类型必须为 text、number 或 date");
        };
    }

    private static BigDecimal decimal(String value) {
        BigDecimal result = new BigDecimal(value.strip());
        if (result.precision() > 64 || Math.abs((long) result.scale()) > 100) {
            throw new NumberFormatException("数值超出支持范围");
        }
        return result;
    }

    private static int column(String name, ExcelRead.Bounds bounds) throws IOException {
        if (name == null || name.isBlank()) {
            return -1;
        }
        if (!name.matches("[A-Za-z]{1,3}")) {
            throw new IOException("请使用列坐标");
        }
        int column = CellReference.convertColStringToIndex(name);
        if (column < bounds.firstColumn() || column > bounds.lastColumn()) {
            throw new IOException("列不在查询范围内");
        }
        return column;
    }
}
