package com.mordor.kelly.kelsy.document;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceDocumentFlowTest {
    @TempDir Path root;

    @Test
    void findsByBusinessAliasAndComputesFromConfirmedVersion() throws Exception {
        Path original = root.resolve("export_0712.xlsx");
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(original)) {
            var sheet = workbook.createSheet("回款明细");
            var head = sheet.createRow(0);
            head.createCell(0).setCellValue("客户");
            head.createCell(1).setCellValue("到账日期");
            head.createCell(2).setCellValue("实收金额");
            for (int i = 1; i <= 300; i++) {
                var row = sheet.createRow(i);
                row.createCell(0).setCellValue("客户甲");
                row.createCell(1).setCellValue("2026-05-01");
                row.createCell(2).setCellValue(3.5);
            }
            var bad = sheet.createRow(301);
            bad.createCell(0).setCellValue("客户甲");
            bad.createCell(1).setCellValue("2026-05-01");
            bad.createCell(2).setCellFormula("1+1");
            var outside = sheet.createRow(302);
            outside.createCell(0).setCellValue("客户甲");
            outside.createCell(1).setCellValue("2026-07-01");
            outside.createCell(2).setCellValue(800);
            workbook.write(out);
        }
        var format = new XlsxFormatHandler();
        Path user = root.resolve("alice");
        var store = new WorkspaceDocumentStore(user, List.of(format));
        var card = store.importDocument(original);
        store.updateCard(card.documentId(), card.revision(), Map.of("aliases", "月结到账表", "scope", "华东直营"));

        var storeAfterRestart = new WorkspaceDocumentStore(user, List.of(format));
        var hits = new DocumentSearch(storeAfterRestart).search("帮我找一下华东直营的月结到账表");
        assertEquals(List.of(card.documentId()), hits.stream().map(hit -> hit.card().documentId()).toList());
        assertTrue(hits.getFirst().matches().stream().anyMatch(reason -> reason.contains("月结到账表")));
        assertEquals(card.documentId(), new DocumentSearch(store).search("实收金额").getFirst().card().documentId());
        Files.delete(user.resolve(".kelly-documents/search.sqlite"));
        assertEquals(card.documentId(), new DocumentSearch(store).search("月结到账表").getFirst().card().documentId());

        var version = new DocumentSelection.Version(card.documentId(), card.sha256());
        var choice = new DocumentSelection.Candidate(version, card.originalName(), card.importedAt(), hits.getFirst().matches());
        var selection = new DocumentSelection();
        var old = selection.offer(List.of(choice), "旧问题");
        var batch = selection.offer(List.of(choice), "算二季度总额");
        assertNull(selection.confirmed());
        assertThrows(IOException.class, () -> selection.confirm(store, old.id(), version));
        assertEquals("算二季度总额", selection.confirm(store, batch.id(), version));
        assertNull(new DocumentSelection().confirmed());

        byte[] snapshot = store.snapshot(version.documentId(), version.sha256());
        try (var workbook = format.open(new ByteArrayInputStream(snapshot))) {
            var sheet = workbook.getSheet("回款明细");
            var page = ExcelRead.page(sheet, ExcelRead.Bounds.of("A1:C303"), null, 3);
            assertEquals("A2", page.nextCell());
            assertEquals("A2", ExcelRead.page(sheet, ExcelRead.Bounds.of("A1:C303"), page.nextCell(), 3).cells().getFirst().address());
            var request = new ExcelQuery.Request("回款明细", 1, "A2:C303",
                    List.of(new ExcelQuery.Filter("B", "date", "gte", "2026-04-01"),
                            new ExcelQuery.Filter("B", "date", "lt", "2026-07-01")), "A", "C", true, 3);
            var result = ExcelQuery.execute(sheet, request);
            assertEquals(302, result.scannedRows());
            assertEquals(301, result.matchedRows());
            assertEquals(0, new BigDecimal("1050").compareTo(result.groups().getFirst().sum()));
            assertEquals(1, result.formulaCacheMissing());
            assertThrows(IOException.class, () -> ExcelQuery.execute(sheet, new ExcelQuery.Request(
                    "回款明细", 1, "A2:C250000", List.of(), null, "C", true, 1)));
        }
        Path managed = user.resolve(".kelly-documents").resolve(card.documentId().toString()).resolve("original.xlsx");
        Files.writeString(managed, "changed");
        assertThrows(IOException.class, () -> store.snapshot(version.documentId(), version.sha256()));
        assertTrue(new DocumentSearch(store).search("月结到账表").isEmpty());
    }

    @Test
    void rejectsManagedSymlink() throws Exception {
        Path upload = root.resolve("example.xlsx");
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(upload)) {
            workbook.createSheet("资料");
            workbook.write(out);
        }
        var store = new WorkspaceDocumentStore(root.resolve("bob"), List.of(new XlsxFormatHandler()));
        var card = store.importDocument(upload);
        Path managed = root.resolve("bob/.kelly-documents").resolve(card.documentId().toString()).resolve("original.xlsx");
        Files.delete(managed);
        try {
            Files.createSymbolicLink(managed, upload);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symbolic links unavailable");
        }
        assertThrows(IOException.class, () -> store.snapshot(card.documentId(), card.sha256()));
    }
}
