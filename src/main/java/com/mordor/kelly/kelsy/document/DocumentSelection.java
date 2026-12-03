package com.mordor.kelly.kelsy.document;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

public final class DocumentSelection {
    public record Version(UUID documentId, String sha256) {}
    public record Candidate(Version version, String name, String importedAt, List<String> matches) {}
    public record Batch(UUID id, List<Candidate> candidates) {}
    public record Source(Version version, String sheet, String range, int headerRow) {
        public Source(Version version, String sheet, String range) {
            this(version, sheet, range, 0);
        }
    }

    private final boolean attached;
    private Batch pending;

    public DocumentSelection() {
        attached = false;
    }

    private DocumentSelection(Version version) {
        attached = true;
        confirmed = version;
    }

    public static DocumentSelection forAttachment(Version version) {
        return new DocumentSelection(java.util.Objects.requireNonNull(version));
    }

    public boolean isAttachment() {
        return attached;
    }

    private String question;
    private Version confirmed;

    public synchronized void selectImported(Version version) {
        if (attached) {
            throw new IllegalStateException("本轮附件不可更换");
        }
        confirmed = java.util.Objects.requireNonNull(version);
        pending = null;
        question = null;
    }

    public synchronized Batch offer(List<Candidate> candidates, String question) {
        confirmed = null;
        pending = new Batch(UUID.randomUUID(), List.copyOf(candidates));
        this.question = question;
        return pending;
    }

    public synchronized Version confirmed() {
        return confirmed;
    }

    public synchronized Batch pending() {
        return pending;
    }

    public synchronized void discardPending() {
        pending = null;
        question = null;
    }

    public synchronized String confirm(WorkspaceDocumentStore store, UUID batchId, Version version) throws IOException {
        if (pending == null || !pending.id().equals(batchId)
                || pending.candidates().stream().noneMatch(candidate -> candidate.version().equals(version))) {
            throw new IOException("候选已过期，请重新找文件");
        }
        store.snapshot(version.documentId(), version.sha256());
        confirmed = version;
        pending = null;
        String resume = question;
        question = null;
        return resume;
    }

    public synchronized void invalidate(Version version) {
        if (version.equals(confirmed)) {
            confirmed = null;
        }
    }
}
