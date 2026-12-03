package com.mordor.kelly.kelsy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mordor.kelly.kelsy.document.DocumentSearch;
import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.ExcelQuery;
import com.mordor.kelly.kelsy.document.ExcelRead;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class DocumentAgentTool implements AgentTool {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> TEXT = Map.of("type", "string");
    private static final Map<String, String> INT = Map.of("type", "integer");
    private static final XlsxFormatHandler XLSX = new XlsxFormatHandler();

    record Turn(DocumentSelection selection, String question, AssistantService.ReplyHandler handler) {}

    private final Path userRoot;
    private final String userId;
    private final String name;

    private DocumentAgentTool(Path userRoot, String userId, String name) {
        this.userRoot = userRoot;
        this.userId = userId;
        this.name = name;
    }

    static void install(Toolkit toolkit, Path root, String userId) {
        for (String name : List.of("search_documents", "describe_document", "read_excel_range", "query_excel")) {
            toolkit.registerAgentTool(new DocumentAgentTool(root, userId, name));
        }
    }

    @Override public String getName() {
        return name;
    }

    @Override public String getDescription() {
        return switch (name) {
            case "search_documents" -> "Find personal workspace documents by key business terms. Search first for a find/switch request and wait for explicit user confirmation. Never reuse the old file for a new find request.";
            case "describe_document" -> "Inspect the confirmed spreadsheet sheets, candidate headers, and column coordinates.";
            case "read_excel_range" -> "Read the confirmed workbook at a sheet and A1 range with a nextCell cursor.";
            default -> "Compute full-range filter/group/count/sum on the confirmed workbook. Specify actual column letters and data-only A1 range. Filters are ANDed; types: text, number, date (ISO); operators: eq, ne, lt, lte, gt, gte, contains. Ask about ambiguous columns or periods before computing.";
        };
    }

    @Override public Map<String, Object> getParameters() {
        return switch (name) {
            case "search_documents" -> schema(Map.of("query", TEXT), "query");
            case "describe_document" -> schema(Map.of());
            case "read_excel_range" -> schema(Map.of("sheet", TEXT, "range", TEXT, "cursor", TEXT, "limit", INT),
                    "sheet", "range");
            default -> schema(Map.of("sheet", TEXT, "range", TEXT, "headerRow", INT, "groupColumn", TEXT,
                    "sumColumn", TEXT, "descending", Map.of("type", "boolean"), "limit", INT,
                    "filters", Map.of("type", "array", "items", schema(Map.of("column", TEXT,
                            "type", TEXT, "operator", TEXT, "value", TEXT), "column", "type", "operator", "value"))),
                    "sheet", "range", "headerRow");
        };
    }

    private static Map<String, Object> schema(Map<String, ?> properties, String... required) {
        return Map.of("type", "object", "properties", properties, "required", List.of(required), "additionalProperties", false);
    }

    @Override public boolean isReadOnly() {
        return true;
    }

    @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(() -> {
            var context = param == null ? null : param.getRuntimeContext();
            var turn = context == null ? null : context.get(Turn.class);
            if (turn == null || !userId.equals(context.getUserId())) {
                return ToolResultBlock.text("此对话无权访问个人工作区文档");
            }
            try {
                var store = new WorkspaceDocumentStore(userRoot, List.of(XLSX));
                return ToolResultBlock.text(JSON.writeValueAsString(execute(store, turn, param.getInput() == null ? Map.of() : param.getInput())));
            } catch (IOException | IllegalArgumentException | ClassCastException | java.time.DateTimeException e) {
                return ToolResultBlock.text("工作区文档操作失败：" + e.getMessage());
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private Object execute(WorkspaceDocumentStore store, Turn turn, Map<String, Object> input) throws IOException {
        if (name.equals("search_documents")) {
            if (turn.selection().isAttachment()) {
                throw new IOException("本轮已指定附件，请直接查看或查询该附件");
            }
            var found = new DocumentSearch(store).search((String) input.getOrDefault("query", ""));
            var choices = found.stream().map(result -> {
                var card = result.card();
                return new DocumentSelection.Candidate(new DocumentSelection.Version(card.documentId(), card.sha256()),
                        card.originalName(), card.importedAt(), result.matches());
            }).toList();
            turn.handler().onDocumentCandidates(turn.selection().offer(choices, turn.question()));
            return Map.of("status", choices.isEmpty() ? "NO_MATCH" : "WAITING_FOR_USER_CONFIRMATION", "candidates", choices);
        }
        var version = turn.selection().confirmed();
        if (version == null) {
            throw new IOException("请先确认要读取的候选文件");
        }
        byte[] bytes;
        try {
            bytes = store.snapshot(version.documentId(), version.sha256());
        } catch (IOException e) {
            turn.selection().invalidate(version);
            throw e;
        }
        if (name.equals("describe_document")) {
            var card = store.card(version.documentId());
            return Map.of("structure", XLSX.inspect(new ByteArrayInputStream(bytes)),
                    "timeConvention", card.userEdits().getOrDefault("period", ""),
                    "rowGrain", card.userEdits().getOrDefault("grain", ""));
        }
        String sheetName = (String) input.get("sheet");
        String range = (String) input.get("range");
        if (sheetName == null || range == null) {
            throw new IllegalArgumentException("需要指定工作表和范围");
        }
        try (var workbook = XLSX.open(new ByteArrayInputStream(bytes))) {
            var sheet = workbook.getSheet(sheetName);
            if (sheet == null) {
                throw new IOException("找不到指定的工作表");
            }
            var source = new DocumentSelection.Source(version, sheetName, range);
            var result = new LinkedHashMap<String, Object>();
            if (name.equals("read_excel_range")) {
                int limit = integer(input, "limit", 100);
                var page = ExcelRead.page(sheet, ExcelRead.Bounds.of(range), (String) input.get("cursor"), limit);
                result.put("page", page);
                if (!page.cells().isEmpty()) {
                    var first = ExcelRead.Bounds.of(page.cells().getFirst().address());
                    var last = ExcelRead.Bounds.of(page.cells().getLast().address());
                    var bounds = ExcelRead.Bounds.of(range);
                    String pageRange = first.firstRow() == last.firstRow()
                            ? page.cells().getFirst().address() + ":" + page.cells().getLast().address()
                            : new org.apache.poi.ss.util.CellReference(first.firstRow(), bounds.firstColumn()).formatAsString()
                            + ":" + new org.apache.poi.ss.util.CellReference(last.lastRow(), bounds.lastColumn()).formatAsString();
                    source = new DocumentSelection.Source(version, sheetName, pageRange);
                }
            } else {
                var filters = JSON.readerForListOf(ExcelQuery.Filter.class)
                        .<List<ExcelQuery.Filter>>readValue(JSON.writeValueAsString(input.getOrDefault("filters", List.of())));
                var request = new ExcelQuery.Request(sheetName, integer(input, "headerRow", 0), range, filters,
                        (String) input.get("groupColumn"), (String) input.get("sumColumn"),
                        Boolean.TRUE.equals(input.getOrDefault("descending", true)), integer(input, "limit", 20));
                result.put("result", ExcelQuery.execute(sheet, request));
                source = new DocumentSelection.Source(version, sheetName, range, request.headerRow());
                result.put("criteria", request);
                result.put("policy", "空白及不可转换的筛选值不匹配，空白、无效金额及缺少缓存的公式值不计入求和。");
            }
            if (!version.equals(turn.selection().confirmed())) {
                throw new IOException("文件选择已变化，请确认后重试");
            }
            result.put("source", ExcelRead.source(version, sheetName, source.range()));
            turn.handler().onDocumentSource(source);
            return result;
        }
    }

    private static int integer(Map<String, Object> input, String key, int fallback) {
        Object value = input.get(key);
        return value == null ? fallback : Integer.parseInt(value.toString());
    }
}
