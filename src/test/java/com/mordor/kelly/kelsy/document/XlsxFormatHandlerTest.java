package com.mordor.kelly.kelsy.document;

import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class XlsxFormatHandlerTest {
    @TempDir Path directory;
    private final XlsxFormatHandler handler = new XlsxFormatHandler();

    @Test
    void readsMultipleSheetsAndPreservesDuplicateColumnCoordinates() throws Exception {
        Path path = directory.resolve("report.xlsx");
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(path)) {
            var header = workbook.createSheet("回款").createRow(0);
            header.createCell(0).setCellValue("金额");
            header.createCell(2).setCellValue("金额");
            workbook.createSheet("对账");
            workbook.write(out);
        }
        var sheets = handler.inspect(path).path("sheets");
        assertEquals(2, sheets.size());
        var columns = sheets.get(0).path("headers").get(0).path("columns");
        assertEquals("金额", columns.get(0).path("name").asText());
        assertEquals("C", columns.get(1).path("column").asText());
        assertEquals("对账", sheets.get(1).path("name").asText());
    }

    @Test
    void rejectsInvalidProtectedAndOversizedPackages() throws Exception {
        Path text = Files.writeString(directory.resolve("wrong.xlsx"), "not an XLSX");
        assertTrue(assertThrows(IOException.class, () -> handler.inspect(text)).getMessage().contains("类型"));
        Path corrupt = directory.resolve("corrupt.xlsx");
        try (var zip = new ZipOutputStream(Files.newOutputStream(corrupt))) {
            zip.putNextEntry(new ZipEntry("not-an-office-package"));
            zip.write(42);
        }
        assertThrows(IOException.class, () -> handler.inspect(corrupt));

        Path encrypted = directory.resolve("encrypted.xlsx");
        try (var workbook = new XSSFWorkbook(); var filesystem = new POIFSFileSystem()) {
            workbook.createSheet("保密");
            var encryptor = new EncryptionInfo(EncryptionMode.agile).getEncryptor();
            encryptor.confirmPassword("test-only");
            try (var data = encryptor.getDataStream(filesystem)) {
                workbook.write(data);
            }
            try (var out = Files.newOutputStream(encrypted)) {
                filesystem.writeFilesystem(out);
            }
        }
        assertTrue(assertThrows(IOException.class, () -> handler.inspect(encrypted)).getMessage().contains("密码"));

        Path large = directory.resolve("large.xlsx");
        try (var zip = new ZipOutputStream(Files.newOutputStream(large))) {
            zip.putNextEntry(new ZipEntry("oversized.xml"));
            byte[] buffer = new byte[1024 * 1024];
            for (int i = 0; i < 49; i++) {
                zip.write(buffer);
            }
        }
        assertTrue(assertThrows(IOException.class, () -> handler.inspect(large)).getMessage().contains("解压大小"));
    }
}
