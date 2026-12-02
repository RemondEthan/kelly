package com.mordor.kelly.kelsy.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceDocumentStoreTest {
    @TempDir Path workspace;

    private final DocumentFormatHandler format = new DocumentFormatHandler() {
        public String extension() {
            return "xlsx";
        }

        public JsonNode inspect(Path original) throws IOException {
            if (Files.size(original) == 0) {
                throw new IOException("interrupted import");
            }
            return JsonNodeFactory.instance.objectNode();
        }
    };

    @Test
    void preservesOriginalBytesAndSeparatesSameNamesAndUsers() throws Exception {
        var alice = new WorkspaceDocumentStore(workspace.resolve("alice"), List.of(format));
        var bob = new WorkspaceDocumentStore(workspace.resolve("bob"), List.of(format));
        Path upload = Files.writeString(workspace.resolve("report.xlsx"), "first");
        var first = alice.importDocument(upload);
        Files.writeString(upload, "second");
        var second = alice.importDocument(upload);

        assertNotEquals(first.documentId(), second.documentId());
        assertNotEquals(first.sha256(), second.sha256());
        Path originals = workspace.resolve("alice/.kelly-documents");
        assertArrayEquals("first".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Files.readAllBytes(originals.resolve(first.documentId().toString()).resolve("original.xlsx")));
        assertEquals(2, alice.list().size());
        assertTrue(bob.list().isEmpty());
        assertThrows(IOException.class, () -> bob.card(first.documentId()));
    }

    @Test
    void preservesEditsAndExplicitEmptyValuesAcrossRegenerationAndRestart() throws Exception {
        Path user = workspace.resolve("alice");
        var store = new WorkspaceDocumentStore(user, List.of(format));
        var card = store.importDocument(Files.writeString(workspace.resolve("export.xlsx"), "example"));
        assertFalse(card.field("description").isBlank());
        var edited = store.updateCard(card.documentId(), card.revision(),
                java.util.Map.of("topic", "回款明细", "scope", "华东", "period", ""));
        assertThrows(IOException.class, () -> store.updateCard(card.documentId(), card.revision(), java.util.Map.of()));
        store.regenerateCard(card.documentId());
        var recovered = new WorkspaceDocumentStore(user, List.of(format)).card(card.documentId());
        assertEquals(edited.userEdits(), recovered.userEdits());
        assertEquals("回款明细", recovered.field("topic"));
        assertTrue(recovered.userEdits().containsKey("period"));
    }

    @Test
    void recoversStagingDirectoriesAndNeverListsFailedImports() throws Exception {
        Path staging = Files.createDirectories(workspace.resolve("alice/.kelly-documents/.import-stale"));
        Files.writeString(staging.resolve("original.xlsx"), "partial");
        var store = new WorkspaceDocumentStore(workspace.resolve("alice"), List.of(format));
        assertFalse(Files.exists(staging));
        Path invalid = Files.createFile(workspace.resolve("failed.xlsx"));
        assertThrows(IOException.class, () -> store.importDocument(invalid));
        assertTrue(store.list().isEmpty());
        try (var files = Files.list(staging.getParent())) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().startsWith(".import-")));
        }
    }
}
