package com.mordor.kelly.kelsy.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipInputStream;

public final class XlsxFormatHandler implements DocumentFormatHandler {
    private static final long MAX_EXPANDED_BYTES = 48L * 1024 * 1024;
    private static final int MAX_SHEETS = 100;

    @Override public String extension() {
        return "xlsx";
    }

    @Override public JsonNode inspect(Path original) throws IOException {
        try (var in = Files.newInputStream(original)) {
            return inspect(in);
        }
    }

    public JsonNode inspect(InputStream source) throws IOException {
        try (var workbook = open(source)) {
            var result = JsonNodeFactory.instance.objectNode();
            var sheets = result.putArray("sheets");
            for (var sheet : workbook) {
                var entry = sheets.addObject();
                entry.put("name", sheet.getSheetName());
                entry.put("lastRow", sheet.getLastRowNum() + 1);
                var headers = entry.putArray("headers");
                for (var row : sheet) {
                    if (row.getRowNum() >= 20 || !headers.isEmpty()) {
                        break;
                    }
                    var columns = JsonNodeFactory.instance.arrayNode();
                    for (var cell : row) {
                        if (cell.getCellType() != CellType.STRING || columns.size() >= 100) {
                            continue;
                        }
                        String label = cell.getStringCellValue().strip();
                        if (label.isEmpty()) {
                            continue;
                        }
                        var column = columns.addObject();
                        column.put("column", CellReference.convertNumToColString(cell.getColumnIndex()));
                        column.put("name", label.substring(0, Math.min(label.length(), 160)));
                        var nextRow = sheet.getRow(row.getRowNum() + 1);
                        var sample = nextRow == null ? null : nextRow.getCell(cell.getColumnIndex());
                        if (sample != null) {
                            var type = sample.getCellType();
                            boolean date = type == CellType.NUMERIC && DateUtil.isCellDateFormatted(sample);
                            column.put("type", date ? "DATE" : type.name());
                        }
                    }
                    if (!columns.isEmpty()) {
                        var candidate = headers.addObject();
                        candidate.put("row", row.getRowNum() + 1);
                        candidate.set("columns", columns);
                    }
                }
            }
            return result;
        }
    }

    public XSSFWorkbook open(InputStream source) throws IOException {
        byte[] bytes = source.readNBytes(16 * 1024 * 1024 + 1);
        if (bytes.length > 16 * 1024 * 1024) {
            throw new IOException("文件超过大小限制");
        }
        FileMagic magic = FileMagic.valueOf(bytes);
        if (magic == FileMagic.OLE2) {
            try (var filesystem = new POIFSFileSystem(new java.io.ByteArrayInputStream(bytes))) {
                if (filesystem.getRoot().hasEntry("EncryptedPackage")) {
                    throw new IOException("工作簿受密码保护");
                }
            }
        }
        if (magic != FileMagic.OOXML) {
            throw new IOException("实际文件类型不是 XLSX");
        }

        long expanded = 0;
        int count = 0;
        byte[] buffer = new byte[8192];
        try (var zip = new ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            while (zip.getNextEntry() != null) {
                if (++count > 2000) {
                    throw new IOException("工作簿超过条目数量限制");
                }
                for (int n; (n = zip.read(buffer)) != -1;) {
                    expanded += n;
                    if (expanded > MAX_EXPANDED_BYTES) {
                        throw new IOException("工作簿超过解压大小限制");
                    }
                }
            }
        }

        try {
            var workbook = new XSSFWorkbook(new java.io.ByteArrayInputStream(bytes));
            if (workbook.isMacroEnabled() || workbook.getNumberOfSheets() > MAX_SHEETS) {
                workbook.close();
                throw new IOException("工作簿含宏或超过工作表数量限制");
            }
            return workbook;
        } catch (EncryptedDocumentException e) {
            throw new IOException("工作簿受密码保护", e);
        } catch (RuntimeException e) {
            throw new IOException("工作簿损坏、内容格式不支持或超过解析限制", e);
        }
    }
}
