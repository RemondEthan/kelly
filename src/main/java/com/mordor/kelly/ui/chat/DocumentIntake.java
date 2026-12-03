package com.mordor.kelly.ui.chat;

import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;

import java.util.Map;
import java.util.UUID;

final class DocumentIntake {
    final ObjectProperty<WorkspaceDocumentStore.Card> card;
    final String question;
    final String conversation = UUID.randomUUID().toString();
    final BooleanProperty needsDetails = new SimpleBooleanProperty(true);
    final BooleanProperty retry = new SimpleBooleanProperty();
    final BooleanProperty busy = new SimpleBooleanProperty();
    final ObjectProperty<Map<String, String>> proposed = new SimpleObjectProperty<>(Map.of());
    final StringProperty feedback = new SimpleStringProperty("");

    DocumentIntake(WorkspaceDocumentStore.Card card, String question) {
        this.card = new SimpleObjectProperty<>(card);
        this.question = question;
    }

    DocumentSelection.Version version() {
        var current = card.get();
        return new DocumentSelection.Version(current.documentId(), current.sha256());
    }
}
