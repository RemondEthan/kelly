package com.mordor.kelly.kelsy.document;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class ExcelRead {
    private ExcelRead() {}

    public record Bounds(int firstRow, int lastRow, int firstColumn, int lastColumn) {
        public static Bounds of(String range) {
            String[] endpoints = range.split(":", -1);
            if (endpoints.length > 2 || !range.matches("[A-Za-z]{1,3}[1-9][0-9]{0,6}(:[A-Za-z]{1,3}[1-9][0-9]{0,6})?")) {
                throw new IllegalArgumentException("请使用 A1:H20 形式的范围");
            }
            var first = new CellReference(endpoints[0]);
            var last = new CellReference(endpoints[endpoints.length - 1]);
            if (last.getRow() < first.getRow() || last.getCol() < first.getCol()
                    || last.getRow() >= 1048576 || last.getCol() >= 16384) {
                throw new IllegalArgumentException("表格范围无效");
            }
            return new Bounds(first.getRow(), last.getRow(), first.getCol(), last.getCol());
        }
    }

    public record Cell(String address, String kind, Object value) {}
    public record Page(List<Cell> cells, boolean truncated, String nextCell) {}

    public static Page page(XSSFSheet sheet, Bounds bounds, String cursor, int limit) throws IOException {
        if (limit < 1 || limit > 200) {
            throw new IOException("每页允许读取 1 至 200 个单元格");
        }
        int row = bounds.firstRow();
        int column = bounds.firstColumn();
        if (cursor != null && !cursor.isBlank()) {
            Bounds continuation = Bounds.of(cursor);
            row = continuation.firstRow();
            column = continuation.firstColumn();
            if (row < bounds.firstRow() || row > bounds.lastRow()
                    || column < bounds.firstColumn() || column > bounds.lastColumn()
                    || continuation.firstRow() != continuation.lastRow()
                    || continuation.firstColumn() != continuation.lastColumn()) {
                throw new IOException("分页位置不在指定范围内");
            }
        }
        var cells = new ArrayList<Cell>();
        for (; row <= bounds.lastRow(); row++, column = bounds.firstColumn()) {
            var data = sheet.getRow(row);
            for (; column <= bounds.lastColumn(); column++) {
                if (cells.size() == limit) {
                    return new Page(List.copyOf(cells), true, new CellReference(row, column).formatAsString());
                }
                String address = new CellReference(row, column).formatAsString();
                Cell value = cell(data == null ? null : data.getCell(column), address);
                if (value.value() instanceof String text && text.length() > 300) {
                    value = new Cell(address, value.kind() + "_TRUNCATED", text.substring(0, 300));
                }
                cells.add(value);
            }
        }
        return new Page(List.copyOf(cells), false, null);
    }

    static Cell cell(XSSFCell cell, String address) {
        if (cell == null) {
            return new Cell(address, "BLANK", null);
        }
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            if (!cell.getCTCell().isSetV() || cell.getRawValue() == null || cell.getRawValue().isEmpty()) {
                return new Cell(address, "FORMULA_CACHE_MISSING", null);
            }
            type = cell.getCachedFormulaResultType();
        }
        return switch (type) {
            case NUMERIC -> DateUtil.isCellDateFormatted(cell)
                    ? new Cell(address, "DATE", cell.getLocalDateTimeCellValue().toString())
                    : new Cell(address, "NUMBER", new BigDecimal(cell.getRawValue()));
            case BOOLEAN -> new Cell(address, "BOOLEAN", cell.getBooleanCellValue());
            case STRING -> new Cell(address, "TEXT", cell.getStringCellValue());
            case ERROR -> new Cell(address, "ERROR", cell.getErrorCellValue());
            default -> new Cell(address, "BLANK", null);
        };
    }

    public static Map<String, Object> source(DocumentSelection.Version version, String sheet, String range) {
        return Map.of("documentId", version.documentId(), "sha256", version.sha256(),
                "sheet", sheet, "range", range);
    }
}
