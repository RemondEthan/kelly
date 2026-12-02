package com.mordor.kelly.kelsy.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class WorkspaceDocumentStore {
    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Object IMPORT_LOCK = new Object();
    private final Path userRoot;
    private final Path root;
    private final List<DocumentFormatHandler> formats;

    public record Card(int schemaVersion, UUID documentId, String originalName, String format,
                       String sha256, String importedAt, JsonNode structure,
                       Map<String, String> generated, Map<String, String> userEdits, long revision) {
        public String field(String name) {
            return userEdits.getOrDefault(name, generated.getOrDefault(name, ""));
        }
    }

    public WorkspaceDocumentStore(Path userRoot, List<DocumentFormatHandler> formats) throws IOException {
        this.userRoot = userRoot.toAbsolutePath().normalize();
        this.root = this.userRoot.resolve(".kelly-documents");
        this.formats = List.copyOf(formats);
        if (Files.isSymbolicLink(this.userRoot)) {
            throw new IOException("用户工作区不能是符号链接");
        }
        Files.createDirectories(root);
        withImportLock(() -> {
            try (var entries = Files.list(root)) {
                for (Path entry : entries.filter(path -> path.getFileName().toString().startsWith(".import-")).toList()) {
                    removeTree(entry);
                }
            }
            return null;
        });
    }

    public Card importDocument(Path source) throws IOException {
        String name = source.getFileName().toString();
        DocumentFormatHandler format = formats.stream()
                .filter(handler -> name.toLowerCase(Locale.ROOT).endsWith("." + handler.extension()))
                .findFirst().orElseThrow(() -> new IOException("不支持的文件格式"));
        return withImportLock(() -> {
            UUID id = UUID.randomUUID();
            Path staging = Files.createTempDirectory(root, ".import-");
            try {
                byte[] snapshot = readBounded(source, MAX_FILE_BYTES);
                Path original = staging.resolve("original." + format.extension());
                Files.write(original, snapshot, StandardOpenOption.CREATE_NEW);
                JsonNode structure = format.inspect(original);
                String title = name.substring(0, name.length() - format.extension().length() - 1).strip();
                if (title.isEmpty()) {
                    title = name;
                }
                Card card = new Card(1, id, name, format.extension(), digest(snapshot), Instant.now().toString(),
                        structure, suggestions(title, structure), Map.of(), 1);
                JSON.writeValue(staging.resolve("card.json").toFile(), card);
                Files.move(staging, root.resolve(id.toString()), StandardCopyOption.ATOMIC_MOVE);
                return card;
            } finally {
                if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
                    removeTree(staging);
                }
            }
        });
    }

    public List<Card> list() throws IOException {
        checkRoot();
        try (var entries = Files.list(root)) {
            var cards = new java.util.ArrayList<Card>();
            for (Path entry : entries.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
                try {
                    UUID id = UUID.fromString(entry.getFileName().toString());
                    cards.add(card(id));
                } catch (IllegalArgumentException | IOException ignored) {
                    // An incomplete or unreadable entry is not a published document.
                }
            }
            return cards.stream().sorted(Comparator.comparing(Card::importedAt).reversed()).toList();
        }
    }

    public Card card(UUID id) throws IOException {
        Path directory = directory(id);
        Card card = JSON.readValue(readBounded(directory.resolve("card.json"), MAX_FILE_BYTES), Card.class);
        if (!id.equals(card.documentId()) || formats.stream().noneMatch(handler -> handler.extension().equals(card.format()))
                || !Files.isRegularFile(directory.resolve("original." + card.format()), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("文档已删除或资料卡无效");
        }
        return card;
    }

    Path indexPath() throws IOException {
        checkRoot();
        Path path = root.resolve("search.sqlite");
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("文档检索索引不可用");
        }
        return path;
    }

    public byte[] snapshot(UUID id, String expectedHash) throws IOException {
        return withImportLock(() -> {
            Card card = card(id);
            Path original = directory(id).resolve("original." + card.format());
            byte[] bytes = readBounded(original, MAX_FILE_BYTES);
            if (!expectedHash.equals(card.sha256()) || !expectedHash.equals(digest(bytes))) {
                throw new IOException("文件版本已变化，请重新导入并确认");
            }
            return bytes;
        });
    }

    boolean isCurrent(Card card) {
        try {
            snapshot(card.documentId(), card.sha256());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public Card updateCard(UUID id, long expectedRevision, Map<String, String> values) throws IOException {
        return updateCard(id, null, expectedRevision, values);
    }

    public Card updateCard(UUID id, String expectedHash, long expectedRevision, Map<String, String> values) throws IOException {
        return withImportLock(() -> {
            Card previous = card(id);
            if (expectedHash != null && (!expectedHash.equals(previous.sha256())
                    || !expectedHash.equals(digest(readBounded(directory(id).resolve("original." + previous.format()), MAX_FILE_BYTES))))) {
                throw new IOException("文件版本已变化，请重新导入");
            }
            if (previous.revision() != expectedRevision) {
                throw new IOException("资料卡已更新，请重新打开后保存");
            }
            var edits = new java.util.LinkedHashMap<>(previous.userEdits());
            for (var entry : values.entrySet()) {
                if (!List.of("topic", "grain", "scope", "period", "aliases").contains(entry.getKey())
                        || entry.getValue() == null || entry.getValue().length() > 1000) {
                    throw new IOException("资料卡字段无效或超过长度限制");
                }
                edits.put(entry.getKey(), entry.getValue().strip());
            }
            if (edits.getOrDefault("topic", previous.field("topic")).isBlank()) {
                throw new IOException("请填写业务主题");
            }
            Card updated = new Card(previous.schemaVersion(), id, previous.originalName(), previous.format(),
                    previous.sha256(), previous.importedAt(), previous.structure(), previous.generated(),
                    Map.copyOf(edits), previous.revision() + 1);
            saveCard(updated);
            return updated;
        });
    }

    public Card regenerateCard(UUID id) throws IOException {
        return withImportLock(() -> {
            Card previous = card(id);
            String title = previous.originalName().substring(0,
                    previous.originalName().length() - previous.format().length() - 1).strip();
            if (title.isEmpty()) {
                title = previous.originalName();
            }
            Card updated = new Card(previous.schemaVersion(), id, previous.originalName(), previous.format(),
                    previous.sha256(), previous.importedAt(), previous.structure(), suggestions(title, previous.structure()),
                    previous.userEdits(), previous.revision() + 1);
            saveCard(updated);
            return updated;
        });
    }

    private void saveCard(Card card) throws IOException {
        Path directory = directory(card.documentId());
        Path temporary = Files.createTempFile(directory, ".card-", ".json");
        try {
            JSON.writeValue(temporary.toFile(), card);
            Files.move(temporary, directory.resolve("card.json"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Map<String, String> suggestions(String title, JsonNode structure) {
        var names = new java.util.ArrayList<String>();
        var columns = new java.util.LinkedHashSet<String>();
        var dateFields = new java.util.LinkedHashSet<String>();
        for (JsonNode sheet : structure.path("sheets")) {
            names.add(sheet.path("name").asText());
            JsonNode header = sheet.path("headers").path(0);
            for (JsonNode column : header.path("columns")) {
                String name = column.path("name").asText();
                columns.add(name);
                if (name.contains("日期") || name.contains("时间") || "DATE".equals(column.path("type").asText())) {
                    dateFields.add(name);
                }
            }
        }
        var fields = new java.util.LinkedHashMap<String, String>();
        String primary = names.isEmpty() ? "" : names.getFirst();
        boolean generic = primary.matches("(?i)(sheet|工作表|表)\\s*\\d*");
        fields.put("topic", primary.isBlank() || generic ? title : primary);
        fields.put("description", names.isEmpty() ? title : "包含 " + names.size() + " 张工作表：" +
                String.join("、", names.stream().limit(5).toList()) + (columns.isEmpty() ? "" :
                "；识别到的字段包括 " + String.join("、", columns.stream().limit(8).toList())));
        if (!dateFields.isEmpty()) {
            fields.put("period", "候选日期列：" + String.join("、", dateFields.stream().limit(5).toList()));
        }
        if (columns.stream().anyMatch(name -> name.contains("发票号"))) {
            fields.put("grain", "可能按发票记录，请确认");
        } else if (columns.stream().anyMatch(name -> name.contains("订单号"))) {
            fields.put("grain", "可能按订单记录，请确认");
        }
        return Map.copyOf(fields);
    }

    private Path directory(UUID id) throws IOException {
        checkRoot();
        Path directory = root.resolve(id.toString());
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("工作区文档不存在");
        }
        return directory;
    }

    private void checkRoot() throws IOException {
        if (Files.isSymbolicLink(userRoot) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !root.toRealPath().equals(userRoot.toRealPath().resolve(".kelly-documents"))) {
            throw new IOException("文档目录不可用");
        }
    }

    private <T> T withImportLock(IoOperation<T> operation) throws IOException {
        synchronized (IMPORT_LOCK) {
            checkRoot();
            try (var channel = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                return operation.run();
            }
        }
    }

    private static byte[] readBounded(Path path, int maximum) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("文件不存在或不是普通文件");
        }
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(maximum + 1);
            if (bytes.length > maximum) {
                throw new IOException("文件超过大小限制");
            }
            return bytes;
        }
    }

    private static String digest(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void removeTree(Path path) throws IOException {
        try (var entries = Files.walk(path)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }

    @FunctionalInterface
    private interface IoOperation<T> {
        T run() throws IOException;
    }
}
