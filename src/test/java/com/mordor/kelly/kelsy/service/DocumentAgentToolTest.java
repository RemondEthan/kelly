package com.mordor.kelly.kelsy.service;

import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentAgentToolTest {
    @TempDir Path root;

    @Test
    void documentDetailsOnlyAcceptAllowedFieldsGroundedInUserText() throws Exception {
        var fields = LocalAssistantService.documentDetails(
                "{\"topic\":\"华东到账表\",\"aliases\":\"月结对账\",\"scope\":\"自行猜测\",\"documentId\":\"月结对账\"}",
                "叫华东到账表，用于月结对账");
        assertEquals(Map.of("topic", "华东到账表", "aliases", "月结对账"), fields);
    }

    @Test
    void gatesToolsAndOnlyEmitsSourcesForConfirmedWorkbooks() throws Exception {
        Path path = root.resolve("export.xlsx");
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(path)) {
            var sheet = workbook.createSheet("回款");
            sheet.createRow(0).createCell(0).setCellValue("金额");
            sheet.createRow(1).createCell(0).setCellValue(21);
            workbook.write(out);
        }
        var store = new WorkspaceDocumentStore(root, List.of(new XlsxFormatHandler()));
        var card = store.importDocument(path);
        store.updateCard(card.documentId(), card.revision(), Map.of("aliases", "月结回款"));
        Toolkit tools = new Toolkit();
        DocumentAgentTool.install(tools, root, "alice");
        var capture = new Capture();
        var selection = new DocumentSelection();
        var context = RuntimeContext.builder().userId("alice").sessionId("personal").build();
        var stranger = RuntimeContext.builder().userId("bob").sessionId("shared").build();
        var shared = RuntimeContext.builder().userId("alice").sessionId("shared").build();
        var turn = new DocumentAgentTool.Turn(selection, "合计回款", capture);
        context.put(DocumentAgentTool.Turn.class, turn);
        stranger.put(DocumentAgentTool.Turn.class, turn);
        Map<String, Object> search = Map.of("query", "月结回款");
        Map<String, Object> read = Map.of("sheet", "回款", "range", "A2");
        assertTrue(call(tools, "search_documents", shared, search).contains("无权"));
        assertTrue(call(tools, "search_documents", stranger, search).contains("无权"));
        assertTrue(call(tools, "search_documents", context, search).contains("WAITING_FOR_USER_CONFIRMATION"));
        assertTrue(call(tools, "read_excel_range", context, read).contains("请先确认"));
        assertNull(capture.source);
        var candidate = capture.batch.candidates().getFirst();
        assertEquals("合计回款", selection.confirm(store, capture.batch.id(), candidate.version()));
        assertTrue(call(tools, "read_excel_range", context, read).contains("21"));
        assertEquals(card.documentId(), capture.source.version().documentId());
        assertTrue(call(tools, "read_excel_range", shared, read).contains("无权"));
        var fixed = RuntimeContext.builder().userId("alice").sessionId("personal").build();
        fixed.put(DocumentAgentTool.Turn.class, new DocumentAgentTool.Turn(
                DocumentSelection.forAttachment(candidate.version()), "算一下", capture));
        assertTrue(call(tools, "search_documents", fixed, search).contains("已指定附件"));
        assertTrue(call(tools, "read_excel_range", fixed, read).contains("21"));
        assertTrue(call(tools, "query_excel", context, Map.of("sheet", "回款", "range", "A2",
                "headerRow", 1, "sumColumn", "A", "filters", List.of())).contains("\"sum\":21"));
    }

    private static String call(Toolkit tools, String name, RuntimeContext runtime, Map<String, Object> arguments) {
        var result = tools.getTool(name).callAsync(ToolCallParam.builder().input(arguments).runtimeContext(runtime).build()).block();
        return ((TextBlock) result.getOutput().getFirst()).getText();
    }

    private static final class Capture implements AssistantService.ReplyHandler {
        DocumentSelection.Batch batch;
        DocumentSelection.Source source;

        public void onDocumentCandidates(DocumentSelection.Batch value) { batch = value; }
        public void onDocumentSource(DocumentSelection.Source value) { source = value; }
        public void onTextDelta(String delta) {}
        public void onToolCall(String name, String args) {}
        public void onComplete() {}
        public void onError(Throwable error) {}
    }
}
