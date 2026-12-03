package com.mordor.kelly.kelsy.ui;

import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import javafx.application.Platform;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TableView;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "kelly.test.javafx", matches = "true")
class WorkspaceDocumentsUiTest {
    @TempDir Path workspace;

    @Test
    void showsFailedImportsAndOpensSourcePreview() throws Exception {
        Path user = workspace.resolve("alice");
        Path original = workbook(workspace.resolve("first/report.xlsx"), "回款");
        Path sameName = workbook(workspace.resolve("second/report.xlsx"), "对账");
        Path invalid = Files.writeString(workspace.resolve("invalid.xlsx"), "wrong format");
        try {
            Platform.startup(() -> Platform.setImplicitExit(false));
        } catch (IllegalStateException ignored) {
            // JavaFX may already be running in this test JVM.
        }
        Stage owner = fx(() -> {
            Stage stage = new Stage();
            stage.setScene(new javafx.scene.Scene(new javafx.scene.layout.Pane(), 400, 240));
            stage.show();
            return stage;
        });
        try {
            var window = fx(() -> {
                var documents = new WorkspaceDocumentsDialog(owner, user);
                documents.show();
                return documents;
            });
            Dialog<?> dialog = field(window, "dialog", Dialog.class);
            ListView<?> list = field(window, "documents", ListView.class);
            Label status = field(window, "status", Label.class);
            var importFiles = WorkspaceDocumentsDialog.class.getDeclaredMethod("importFiles", List.class);
            importFiles.setAccessible(true);
            waitFor(() -> fxUnchecked(() -> status.getText().isEmpty()));
            fx(() -> {
                importFiles.invoke(window, List.of(original.toFile(), sameName.toFile(), invalid.toFile()));
                return null;
            });
            waitFor(() -> fxUnchecked(() -> list.getItems().size() == 2 && status.getText().contains("invalid.xlsx")));
            assertEquals(2, fx(() -> list.getItems().stream().map(WorkspaceDocumentStore.Card.class::cast)
                    .map(WorkspaceDocumentStore.Card::documentId).distinct().count()));
            fx(() -> {
                dialog.close();
                return null;
            });

            var store = new WorkspaceDocumentStore(user, List.of(new XlsxFormatHandler()));
            var card = store.list().stream().filter(entry -> "回款".equals(
                    entry.structure().path("sheets").path(0).path("name").asText())).findFirst().orElseThrow();
            var version = new DocumentSelection.Version(card.documentId(), card.sha256());
            var source = new DocumentSelection.Source(version, "回款", "B2");
            fx(() -> {
                WorkbookSourceDialog.open(owner, () -> store, source);
                return null;
            });
            waitFor(() -> fxUnchecked(() -> Window.getWindows().stream().filter(Window::isShowing)
                    .filter(visible -> visible.getScene() != null)
                    .flatMap(visible -> visible.getScene().getRoot().lookupAll(".table-view").stream())
                    .map(node -> (TableView<?>) node)
                    .anyMatch(view -> view.getItems().size() == 2 && view.getColumns().size() == 3
                            && "金额".equals(view.getColumns().get(2).getCellData(0))
                            && "2".equals(view.getColumns().getFirst().getCellData(1))
                            && "".equals(view.getColumns().get(1).getCellData(1))
                            && "42.00".equals(view.getColumns().get(2).getCellData(1)))));
            Path managed = user.resolve(".kelly-documents").resolve(card.documentId().toString()).resolve("original.xlsx");
            Files.writeString(managed, "changed");
            fx(() -> {
                WorkbookSourceDialog.open(owner, () -> store, source);
                return null;
            });
            waitFor(() -> fxUnchecked(() -> Window.getWindows().stream().filter(Window::isShowing)
                    .filter(visible -> visible.getScene() != null)
                    .flatMap(visible -> visible.getScene().getRoot().lookupAll(".label").stream())
                    .filter(Label.class::isInstance).map(Label.class::cast)
                    .anyMatch(label -> label.getText().contains("文件版本已变化"))));
        } finally {
            fx(() -> {
                for (Window shown : List.copyOf(Window.getWindows())) {
                    shown.hide();
                }
                return null;
            });
        }
    }

    private static Path workbook(Path path, String sheetName) throws Exception {
        Files.createDirectories(path.getParent());
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(path)) {
            var sheet = workbook.createSheet(sheetName);
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("项目");
            header.createCell(1).setCellValue("金额");
            var amount = sheet.createRow(1).createCell(1);
            amount.setCellValue(42);
            var style = workbook.createCellStyle();
            style.setDataFormat(workbook.createDataFormat().getFormat("0.00"));
            amount.setCellStyle(style);
            workbook.write(out);
        }
        return path;
    }

    private static <T> T field(Object target, String name, Class<T> type) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(target));
    }

    private static <T> T fx(Callable<T> step) throws Exception {
        var task = new FutureTask<>(step);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static boolean fxUnchecked(Callable<Boolean> step) {
        try {
            return fx(step);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void waitFor(BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!ready.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                fail("JavaFX did not reach the expected state");
            }
            Thread.sleep(20);
        }
    }
}
