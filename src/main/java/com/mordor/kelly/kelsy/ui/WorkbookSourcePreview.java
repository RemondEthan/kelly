package com.mordor.kelly.kelsy.ui;

import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.ExcelRead;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Task;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TableRow;
import javafx.scene.layout.VBox;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

public final class WorkbookSourcePreview extends VBox {
    private static final int MAX_COLUMNS = 40;
    private static final int MAX_CELLS = 200;

    private final Callable<WorkspaceDocumentStore> store;
    private final DocumentSelection.Source source;
    private final Label title = new Label();
    private final Label status = new Label();
    private final TableView<PreviewRow> data = new TableView<>();
    private final Button next = new Button("下一页");

    public WorkbookSourcePreview(Callable<WorkspaceDocumentStore> store, DocumentSelection.Source source) {
        super(8);
        this.store = store;
        this.source = source;
        title.setText(source.sheet() + " · " + source.range());
        title.setWrapText(true);
        status.setWrapText(true);
        data.setPlaceholder(new Label("没有可显示的单元格"));
        data.setPrefSize(440, 320);
        data.setRowFactory(table -> new TableRow<>() {
            @Override protected void updateItem(PreviewRow row, boolean empty) {
                super.updateItem(row, empty);
                setStyle(!empty && row != null && row.header() ? "-fx-font-weight: bold;" : "");
            }
        });
        data.setColumnResizePolicy(TableView.UNCONSTRAINED_RESIZE_POLICY);
        getChildren().addAll(title, status, data, next);
        showPage(null);
    }

    private record Position(int row, int column) {}
    private record PreviewRow(int number, boolean header, List<String> values) {}
    private record PreviewPage(String fileName, int firstColumn, List<Double> widths,
                               List<PreviewRow> rows, Position next) {}

    private void showPage(Position position) {
        next.setDisable(true);
        status.setText("加载中…");
        Task<PreviewPage> task = new Task<>() {
            @Override protected PreviewPage call() throws Exception {
                var version = source.version();
                var documents = store.call();
                byte[] bytes = documents.snapshot(version.documentId(), version.sha256());
                var card = documents.card(version.documentId());
                try (var workbook = new XlsxFormatHandler().open(new ByteArrayInputStream(bytes))) {
                    var sheet = workbook.getSheet(source.sheet());
                    if (sheet == null) {
                        throw new IOException("原工作表不存在");
                    }
                    return readPage(sheet, card, position);
                }
            }
        };
        task.setOnSucceeded(event -> display(task.getValue()));
        task.setOnFailed(event -> {
            status.setText(task.getException().getMessage());
            data.getItems().clear();
        });
        Thread.startVirtualThread(task);
    }

    private PreviewPage readPage(XSSFSheet sheet, WorkspaceDocumentStore.Card card, Position position) {
        var bounds = ExcelRead.Bounds.of(source.range());
        int headerNumber = source.headerRow();
        if (headerNumber == 0) {
            for (var entry : card.structure().path("sheets")) {
                if (source.sheet().equals(entry.path("name").asText())) {
                    headerNumber = entry.path("headers").path(0).path("row").asInt();
                    break;
                }
            }
        }
        var header = headerNumber > 0 && headerNumber <= bounds.firstRow() + 1
                ? sheet.getRow(headerNumber - 1) : null;
        int firstColumn = bounds.firstColumn();
        int lastColumn = bounds.lastColumn();
        if (header != null && header.getFirstCellNum() >= 0) {
            firstColumn = Math.min(firstColumn, header.getFirstCellNum());
            lastColumn = Math.max(lastColumn, header.getLastCellNum() - 1);
        }
        int column = position == null ? firstColumn : position.column();
        int endColumn = Math.min(lastColumn, column + MAX_COLUMNS - 1);
        int row = position == null ? bounds.firstRow() : position.row();
        int columnsPerPage = Math.min(MAX_COLUMNS, lastColumn - firstColumn + 1);
        int endRow = Math.min(bounds.lastRow(), row + MAX_CELLS / columnsPerPage - 1);

        var formatter = new DataFormatter();
        formatter.setUseCachedValuesForFormulaCells(true);
        var widths = new ArrayList<Double>();
        for (int index = column; index <= endColumn; index++) {
            widths.add(Math.clamp((double) sheet.getColumnWidthInPixels(index) + 16, 72, 280));
        }
        var rows = new ArrayList<PreviewRow>();
        if (header != null) {
            rows.add(formatRow(header, header.getRowNum(), column, endColumn, formatter, true));
        }
        for (int index = row; index <= endRow; index++) {
            if (header == null || index != header.getRowNum()) {
                rows.add(formatRow(sheet.getRow(index), index, column, endColumn, formatter, false));
            }
        }
        Position continuation = null;
        if (endColumn < lastColumn) {
            continuation = new Position(row, endColumn + 1);
        } else if (endRow < bounds.lastRow()) {
            continuation = new Position(endRow + 1, firstColumn);
        }
        return new PreviewPage(card.originalName(), column, widths, rows, continuation);
    }

    private static PreviewRow formatRow(XSSFRow row, int index, int firstColumn, int lastColumn,
                                        DataFormatter formatter, boolean header) {
        var values = new ArrayList<String>();
        for (int column = firstColumn; column <= lastColumn; column++) {
            var cell = row == null ? null : row.getCell(column);
            values.add(cell == null ? "" : formatter.formatCellValue(cell));
        }
        return new PreviewRow(index + 1, header, values);
    }

    private void display(PreviewPage page) {
        title.setText(page.fileName() + "\n" + source.sheet() + " · " + source.range());
        TableColumn<PreviewRow, String> rowNumber = new TableColumn<>("行号");
        rowNumber.setCellValueFactory(cell -> new ReadOnlyStringWrapper(Integer.toString(cell.getValue().number())));
        rowNumber.setPrefWidth(56);
        rowNumber.setSortable(false);
        rowNumber.setReorderable(false);
        data.getColumns().clear();
        data.getColumns().add(rowNumber);
        for (int index = 0; index < page.widths().size(); index++) {
            int offset = index;
            TableColumn<PreviewRow, String> column = new TableColumn<>(
                    CellReference.convertNumToColString(page.firstColumn() + offset));
            column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().values().get(offset)));
            column.setPrefWidth(page.widths().get(offset));
            column.setSortable(false);
            column.setReorderable(false);
            data.getColumns().add(column);
        }
        data.getItems().setAll(page.rows());
        data.scrollTo(0);
        data.scrollToColumn(rowNumber);
        status.setText("");
        next.setVisible(page.next() != null);
        next.setManaged(page.next() != null);
        next.setDisable(page.next() == null);
        next.setOnAction(event -> showPage(page.next()));
    }
}
