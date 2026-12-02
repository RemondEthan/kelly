package com.mordor.kelly.kelsy.document;

import com.mordor.kelly.kelsy.service.CjkNgrams;

import java.io.IOException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class DocumentSearch {
    public record Candidate(WorkspaceDocumentStore.Card card, List<String> matches) {}

    private final WorkspaceDocumentStore store;

    public DocumentSearch(WorkspaceDocumentStore store) {
        this.store = store;
    }

    public List<Candidate> search(String query) throws IOException {
        var terms = tokens(query);
        if (query.length() > 400 || terms.isEmpty()) {
            throw new IllegalArgumentException("请输入有效的文件线索");
        }
        var cards = store.list();
        var documents = new LinkedHashMap<String, Candidate>();
        for (var card : cards) {
            var match = fields(card).entrySet().stream()
                    .filter(entry -> tokens(entry.getValue()).stream().anyMatch(terms::contains))
                    .map(entry -> entry.getKey() + "：" + shorten(entry.getValue(), 200)).toList();
            if (!match.isEmpty()) {
                documents.put(card.documentId().toString(), new Candidate(card, match));
            }
        }
        var path = store.indexPath();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + path)) {
            try (var sql = db.createStatement()) {
                sql.execute("PRAGMA busy_timeout = 3000");
                sql.execute("CREATE TABLE IF NOT EXISTS indexed_cards(id TEXT PRIMARY KEY, revision INTEGER, hash TEXT)");
                sql.execute("CREATE VIRTUAL TABLE IF NOT EXISTS docs USING fts5(id UNINDEXED, title, context, structure)");
            }
            synchronize(db, cards);
            try (var find = db.prepareStatement("SELECT id FROM docs WHERE docs MATCH ? ORDER BY bm25(docs, 0, 7, 4, 2), id")) {
                find.setString(1, String.join(" OR ", terms.stream().map(term -> "\"" + term + "\"").toList()));
                try (var rows = find.executeQuery()) {
                    var results = new java.util.ArrayList<Candidate>();
                    while (results.size() < 8 && rows.next()) {
                        var candidate = documents.get(rows.getString(1));
                        if (candidate != null && store.isCurrent(candidate.card())) {
                            results.add(candidate);
                        }
                    }
                    return List.copyOf(results);
                }
            }
        } catch (SQLException e) {
            return documents.values().stream().filter(candidate -> store.isCurrent(candidate.card())).limit(8).toList();
        }
    }

    private static void synchronize(java.sql.Connection db, List<WorkspaceDocumentStore.Card> cards) throws SQLException {
        db.setAutoCommit(false);
        var indexed = new LinkedHashMap<String, String>();
        try (var query = db.createStatement(); var rows = query.executeQuery("SELECT id, revision, hash FROM indexed_cards")) {
            while (rows.next()) {
                indexed.put(rows.getString(1), rows.getLong(2) + ":" + rows.getString(3));
            }
        }
        try (var delete = db.prepareStatement("DELETE FROM docs WHERE id=?");
             var removeState = db.prepareStatement("DELETE FROM indexed_cards WHERE id=?");
             var insert = db.prepareStatement("INSERT INTO docs VALUES(?,?,?,?)");
             var setState = db.prepareStatement("INSERT OR REPLACE INTO indexed_cards VALUES(?,?,?)")) {
            for (var card : cards) {
                String id = card.documentId().toString();
                if ((card.revision() + ":" + card.sha256()).equals(indexed.remove(id))) {
                    continue;
                }
                delete.setString(1, id);
                delete.executeUpdate();
                insert.setString(1, id);
                insert.setString(2, index(card.originalName() + " " + card.field("topic") + " " + card.field("aliases")));
                insert.setString(3, index(card.field("scope") + " " + card.field("period") +
                        " " + card.field("grain") + " " + card.field("description")));
                insert.setString(4, index(structure(card)));
                insert.executeUpdate();
                setState.setString(1, id);
                setState.setLong(2, card.revision());
                setState.setString(3, card.sha256());
                setState.executeUpdate();
            }
            for (String id : indexed.keySet()) {
                delete.setString(1, id);
                delete.executeUpdate();
                removeState.setString(1, id);
                removeState.executeUpdate();
            }
        }
        db.commit();
    }

    private static String index(String value) {
        return CjkNgrams.forIndex(clean(value));
    }

    private static Map<String, String> fields(WorkspaceDocumentStore.Card card) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("原文件名", card.originalName());
        fields.put("业务主题", card.field("topic"));
        fields.put("常用叫法与用途", card.field("aliases"));
        fields.put("适用范围", card.field("scope"));
        fields.put("时间范围与口径", card.field("period"));
        fields.put("每行代表什么", card.field("grain"));
        fields.put("工作表与列名", structure(card));
        fields.put("简介", card.field("description"));
        return fields;
    }

    private static String structure(WorkspaceDocumentStore.Card card) {
        var names = new java.util.StringJoiner(" ");
        for (var sheet : card.structure().path("sheets")) {
            names.add(sheet.path("name").asText());
            for (var header : sheet.path("headers")) {
                for (var column : header.path("columns")) {
                    names.add(column.path("name").asText());
                }
            }
        }
        return names.toString();
    }

    private static List<String> tokens(String input) {
        return Arrays.stream(CjkNgrams.forQuery(clean(input))
                        .toLowerCase(Locale.ROOT).split("\\s+"))
                .filter(value -> !value.isBlank()).distinct().limit(100).toList();
    }

    private static String clean(String value) {
        return value.replaceAll("[^\\p{L}\\p{N}]+", " ").toLowerCase(Locale.ROOT);
    }

    private static String shorten(String value, int limit) {
        return value.length() > limit ? value.substring(0, limit) + "…" : value;
    }
}
