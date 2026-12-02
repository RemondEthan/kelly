package com.mordor.kelly.kelsy.ui;

import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Callable;

public final class WorkspaceDocumentsDialog {
    private final Dialog<Void> dialog = new Dialog<>();
    private final ListView<WorkspaceDocumentStore.Card> documents = new ListView<>();
    private final Label status = new Label("正在加载文档…");
    private final Button importButton = new Button("导入 Excel");
    private final Button regenerate = new Button("重新生成摘要");
    private final Button editButton = new Button("编辑资料卡");
    private WorkspaceDocumentStore store;

    public WorkspaceDocumentsDialog(Window owner, Path userRoot) {
        if (owner != null) {
            dialog.initOwner(owner);
        }
        dialog.setTitle("工作区文档");
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        documents.setPlaceholder(new Label("选择或拖入 .xlsx 文件"));
        documents.setCellFactory(list -> new ListCell<>() {
            @Override protected void updateItem(WorkspaceDocumentStore.Card card, boolean empty) {
                super.updateItem(card, empty);
                setText(empty || card == null ? null : card.originalName() + " · " +
                        card.field("topic") + "\n" + card.importedAt());
            }
        });
        status.setWrapText(true);
        VBox content = new VBox(8, importButton, documents, new javafx.scene.layout.HBox(8, editButton, regenerate), status);
        content.setPadding(new Insets(12));
        content.setPrefWidth(560);
        dialog.getDialogPane().setContent(content);
        importButton.setOnAction(event -> {
            FileChooser chooser = new FileChooser();
            chooser.setTitle("导入 Excel");
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Excel 工作簿", "*.xlsx", "*.XLSX"));
            var files = chooser.showOpenMultipleDialog(dialog.getOwner());
            if (files != null) {
                importFiles(files);
            }
        });
        content.setOnDragOver(event -> {
            if (!importButton.isDisabled() && event.getDragboard().hasFiles()) {
                event.acceptTransferModes(TransferMode.COPY);
            }
            event.consume();
        });
        content.setOnDragDropped(event -> {
            boolean accepted = !importButton.isDisabled() && event.getDragboard().hasFiles();
            if (accepted) {
                importFiles(event.getDragboard().getFiles());
            }
            event.setDropCompleted(accepted);
            event.consume();
        });
        editButton.setOnAction(event -> edit(documents.getSelectionModel().getSelectedItem()));
        regenerate.setOnAction(event -> {
            var selected = documents.getSelectionModel().getSelectedItem();
            if (selected != null) {
                run(() -> {
                    store.regenerateCard(selected.documentId());
                    return store.list();
                }, cards -> {
                    documents.getItems().setAll(cards);
                    cards.stream().filter(card -> card.documentId().equals(selected.documentId()))
                            .findFirst().ifPresent(documents.getSelectionModel()::select);
                    status.setText("摘要已更新");
                });
            }
        });
        documents.getSelectionModel().selectedItemProperty().addListener((obs, old, selected) -> {
            editButton.setDisable(importButton.isDisabled() || selected == null);
            regenerate.setDisable(editButton.isDisabled());
        });
        run(() -> {
            store = new WorkspaceDocumentStore(userRoot, List.of(new XlsxFormatHandler()));
            return store.list();
        }, cards -> {
            documents.getItems().setAll(cards);
            status.setText("");
        });
    }

    public void show() {
        dialog.show();
    }

    private void importFiles(List<File> files) {
        status.setText("正在导入 " + files.size() + " 个文件…");
        var failures = new java.util.ArrayList<String>();
        run(() -> {
            for (File file : files) {
                try {
                    store.importDocument(file.toPath());
                } catch (java.io.IOException e) {
                    failures.add(file.getName() + "： " + e.getMessage());
                }
            }
            return store.list();
        }, cards -> {
            documents.getItems().setAll(cards);
            String message = "已导入 " + (files.size() - failures.size()) + " 个文件";
            status.setText(failures.isEmpty() ? message : message + "\n" + String.join("\n", failures));
        });
    }

    private void edit(WorkspaceDocumentStore.Card card) {
        if (card == null) {
            return;
        }
        Dialog<ButtonType> editor = new Dialog<>();
        editor.initOwner(dialog.getDialogPane().getScene().getWindow());
        editor.setTitle(card.originalName());
        editor.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Label description = new Label(card.field("description"));
        description.setWrapText(true);
        VBox fields = new VBox(7, description);
        fields.setPrefWidth(470);
        var editors = new LinkedHashMap<String, TextField>();
        addField(fields, editors, card, "topic", "业务主题");
        addField(fields, editors, card, "grain", "每行代表什么");
        addField(fields, editors, card, "scope", "适用范围");
        addField(fields, editors, card, "period", "时间范围与口径");
        addField(fields, editors, card, "aliases", "常用叫法与用途");
        editor.getDialogPane().setContent(fields);
        editor.getDialogPane().lookupButton(ButtonType.OK).disableProperty()
                .bind(javafx.beans.binding.Bindings.createBooleanBinding(
                        () -> editors.get("topic").getText().isBlank(), editors.get("topic").textProperty()));
        if (editor.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) {
            var values = new LinkedHashMap<String, String>();
            editors.forEach((key, field) -> values.put(key, field.getText()));
            run(() -> store.updateCard(card.documentId(), card.revision(), values), updated -> {
                int index = documents.getItems().indexOf(card);
                if (index >= 0) {
                    documents.getItems().set(index, updated);
                    documents.getSelectionModel().select(index);
                }
                status.setText("资料卡已保存");
            });
        }
    }

    private static void addField(VBox fields, LinkedHashMap<String, TextField> editors,
                                 WorkspaceDocumentStore.Card card, String key, String label) {
        String origin = card.userEdits().containsKey(key) ? "（已确认）"
                : card.generated().containsKey(key) ? "（自动建议）" : "";
        TextField field = new TextField(card.field(key));
        Label title = new Label(label + origin);
        title.setLabelFor(field);
        fields.getChildren().addAll(title, field);
        editors.put(key, field);
    }

    private <T> void run(Callable<T> work, java.util.function.Consumer<T> onSuccess) {
        importButton.setDisable(true);
        editButton.setDisable(true);
        regenerate.setDisable(true);
        Task<T> task = new Task<>() {
            @Override protected T call() throws Exception {
                return work.call();
            }
        };
        task.setOnSucceeded(event -> {
            onSuccess.accept(task.getValue());
            restoreButtons();
        });
        task.setOnFailed(event -> {
            status.setText(task.getException().getMessage());
            restoreButtons();
        });
        Thread.startVirtualThread(task);
    }

    private void restoreButtons() {
        importButton.setDisable(store == null);
        editButton.setDisable(documents.getSelectionModel().getSelectedItem() == null);
        regenerate.setDisable(editButton.isDisabled());
    }
}
