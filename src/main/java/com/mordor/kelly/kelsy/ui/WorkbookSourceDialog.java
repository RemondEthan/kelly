package com.mordor.kelly.kelsy.ui;

import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.ExcelRead;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import javafx.concurrent.Task;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.io.ByteArrayInputStream;
import java.util.concurrent.Callable;

public final class WorkbookSourceDialog {
    private WorkbookSourceDialog() {}

    public static void open(Window owner, Callable<WorkspaceDocumentStore> store, DocumentSelection.Source source) {
        Dialog<Void> dialog = new Dialog<>();
        if (owner != null) {
            dialog.initOwner(owner);
        }
        dialog.setTitle(source.sheet() + " · " + source.range());
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        Label status = new Label();
        TextArea data = new TextArea();
        data.setEditable(false);
        data.setPrefColumnCount(53);
        Button next = new Button("下一页");
        VBox pane = new VBox(8, status, data, next);
        dialog.getDialogPane().setContent(pane);
        showPage(store, source, null, status, data, next);
        dialog.show();
    }

    private static void showPage(Callable<WorkspaceDocumentStore> store, DocumentSelection.Source source, String cursor,
                                 Label status, TextArea data, Button next) {
        next.setDisable(true);
        status.setText("加载中…");
        Task<ExcelRead.Page> task = new Task<>() {
            @Override protected ExcelRead.Page call() throws Exception {
                var version = source.version();
                byte[] bytes = store.call().snapshot(version.documentId(), version.sha256());
                try (var workbook = new XlsxFormatHandler().open(new ByteArrayInputStream(bytes))) {
                    var sheet = workbook.getSheet(source.sheet());
                    if (sheet == null) {
                        throw new java.io.IOException("原工作表不存在");
                    }
                    return ExcelRead.page(sheet, ExcelRead.Bounds.of(source.range()), cursor, 100);
                }
            }
        };
        task.setOnSucceeded(event -> {
            var page = task.getValue();
            data.setText(String.join("\n", page.cells().stream().map(cell ->
                    cell.address() + "\t" + (cell.value() == null ? cell.kind() : cell.value())).toList()));
            status.setText(page.truncated() ? "还有后续单元格" : "");
            next.setDisable(!page.truncated());
            next.setOnAction(action -> showPage(store, source, page.nextCell(), status, data, next));
        });
        task.setOnFailed(event -> {
            status.setText(task.getException().getMessage());
            data.clear();
        });
        Thread.startVirtualThread(task);
    }
}
