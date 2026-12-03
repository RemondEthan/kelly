package com.mordor.kelly.kelsy.ui;

import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.stage.Window;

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
        dialog.getDialogPane().setContent(new WorkbookSourcePreview(store, source));
        dialog.show();
    }
}
