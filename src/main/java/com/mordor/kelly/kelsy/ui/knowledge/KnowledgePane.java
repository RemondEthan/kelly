/**
 * 知识库面板组件。
 *
 * <p>显示在聊天界面右侧，展示 AI 助手本轮对话引用的知识库文件。
 * 用户可以浏览引用来源的原文内容，理解 AI 回复的信息依据。
 *
 * <p>功能：
 * <ul>
 *   <li><b>来源列表</b> - 顶部显示本轮引用的文件路径链接</li>
 *   <li><b>内容预览</b> - 主体区域显示 Markdown 渲染的知识文件内容</li>
 *   <li><b>文件导航</b> - 点击链接可跳转到其他知识文件</li>
 *   <li><b>内存警告</b> - 当 MEMORY.md 超过 8KB 时触发警告</li>
 * </ul>
 *
 * <p>数据流：
 * <pre>
 *   CitationTurn.shown() → setSources(paths) → 显示来源链接
 *   用户点击链接 → open(path) → KnowledgeStore.read() → MarkdownView 渲染
 * </pre>
 *
 * @see KnowledgeStore
 * @see CitationTurn
 */
package com.mordor.kelly.kelsy.ui.knowledge;

import com.mordor.kelly.common.Diagnostics;
import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.ui.WorkbookSourcePreview;
import com.mordor.kelly.kelsy.service.KnowledgeStore;
import com.mordor.kelly.kelsy.ui.markdown.MarkdownRenderer;
import com.mordor.kelly.kelsy.ui.markdown.MarkdownView;

import javafx.beans.property.BooleanProperty;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.VBox;

import java.util.List;
import java.util.concurrent.Callable;

/** 右侧知识库：本轮来源 + Markdown 预览。 */
public final class KnowledgePane extends BorderPane {

    /** 知识库存储实例 */
    private final KnowledgeStore store;

    /** MEMORY.md 大小警告属性（超过 8KB 时为 true） */
    private final BooleanProperty memoryWarn;

    /** 来源链接列表容器 */
    private final VBox sources = new VBox(4);

    /** 内容预览滚动容器 */
    private final ScrollPane host = new ScrollPane();

    /** 本轮引用的文件路径列表 */
    private List<String> sourcePaths = List.of();
    private List<DocumentSelection.Source> workbookSources = List.of();
    private DocumentSelection.Source currentWorkbookSource;
    private Callable<WorkspaceDocumentStore> documents;

    /** 当前正在预览的文件路径 */
    private String currentPath;
    private long openGeneration;
    private long sourcesGeneration;
    private java.util.Map<String,com.mordor.kelly.kelsy.service.CitationTurn.Evidence> verified=java.util.Map.of();
    public void setEvidence(java.util.List<com.mordor.kelly.kelsy.service.CitationTurn.Evidence> items){
        verified=items.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(com.mordor.kelly.kelsy.service.CitationTurn.Evidence::reference,e->e));
    }

    /**
     * 创建知识库面板。
     *
     * @param store      知识库存储实例
     * @param memoryWarn MEMORY.md 大小警告属性
     */
    public KnowledgePane(KnowledgeStore store, BooleanProperty memoryWarn) {
        this.store = store;
        this.memoryWarn = memoryWarn;
        getStyleClass().add("knowledge-pane");
        sources.getStyleClass().add("knowledge-sources");
        host.setFitToWidth(true);
        host.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        host.setVbarPolicy(ScrollPane.ScrollBarPolicy.ALWAYS);
        host.getStyleClass().add("knowledge-host");
        host.setMinWidth(0);
        host.setMinHeight(0);
        host.setPrefHeight(1);
        host.setMaxHeight(Double.MAX_VALUE);
        setTop(sources);
        setCenter(host);
        showEmpty();
    }

    /**
     * 设置本轮引用的来源文件列表。
     * 在顶部生成可点击的文件路径链接。
     *
     * @param paths 引用的文件路径列表
     */
    public void setSources(List<String> paths) {
        long generation = ++sourcesGeneration;
        sourcePaths = paths == null ? List.of() : List.copyOf(paths);
        sources.getChildren().clear();
        for (String path : sourcePaths) {
            Hyperlink link = new Hyperlink(shortName(path));
            link.getStyleClass().add("knowledge-source");
            if (path.equals(currentPath)) {
                link.getStyleClass().add("knowledge-source-active");
            }
            link.setOnAction(e -> open(path));
            sources.getChildren().add(link);
            if (path.startsWith("todo:")) {
                link.setText("待办事项");
                java.util.concurrent.CompletableFuture.supplyAsync(() -> todoLabel(path))
                        .thenAccept(title -> javafx.application.Platform.runLater(() -> {
                            if (generation == sourcesGeneration) link.setText(title);
                        }));
            }
        }
        for (var source : workbookSources) {
            var link = new Hyperlink(source.sheet() + " · " + source.range());
            link.getStyleClass().add("knowledge-source");
            if (source.equals(currentWorkbookSource)) {
                link.getStyleClass().add("knowledge-source-active");
            }
            link.setOnAction(event -> openWorkbookSource(source));
            sources.getChildren().add(link);
        }
        // 检查 MEMORY.md 大小，超过阈值时触发警告
        memoryWarn.set(store.memoryBytes() > KnowledgeStore.MEMORY_WARN_BYTES);
    }

    public void setWorkbookSources(List<DocumentSelection.Source> items, Callable<WorkspaceDocumentStore> documents) {
        workbookSources = List.copyOf(items);
        this.documents = documents;
        if (workbookSources.isEmpty()) {
            if (currentWorkbookSource != null) showEmpty();
            setSources(sourcePaths);
        } else {
            openWorkbookSource(workbookSources.getFirst());
        }
    }

    private void openWorkbookSource(DocumentSelection.Source source) {
        openGeneration++;
        currentPath = null;
        currentWorkbookSource = source;
        host.setContent(new WorkbookSourcePreview(documents, source));
        host.setVvalue(0);
        setSources(sourcePaths);
    }

    /**
     * 刷新当前预览内容。
     */
    public void refresh() {
        if (currentPath != null) {
            open(currentPath);
        } else {
            memoryWarn.set(store.memoryBytes() > KnowledgeStore.MEMORY_WARN_BYTES);
        }
    }

    /**
     * 打开并预览指定的知识文件。
     *
     * @param relativePath 相对于工作空间的文件路径
     */
    public void open(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            showEmpty();
            return;
        }
        currentWorkbookSource = null;
        currentPath = relativePath;
        var evidence=verified.get(relativePath);
        java.util.function.Supplier<KnowledgeStore.Read> readDocument=()->evidence==null?store.read(relativePath):store.read(relativePath,evidence.path(),evidence.hash(),evidence.version());
        long generation=++openGeneration;
        if(javafx.application.Platform.isFxApplicationThread()) {
            host.setContent(new Label("正在读取…"));
            java.util.concurrent.CompletableFuture.supplyAsync(readDocument)
                .whenComplete((read,error) -> javafx.application.Platform.runLater(() -> {
                    if(generation!=openGeneration)return;
                    render(relativePath,error==null?read:new KnowledgeStore.Read.Rejected(error.getMessage()));
                }));
        } else render(relativePath,readDocument.get());
    }

    private void render(String relativePath,KnowledgeStore.Read read) {
        Diagnostics.warn("cite", "open %s -> %s @ %s", relativePath, read.getClass().getSimpleName(),
                store.workspace());
        switch (read) {
            case KnowledgeStore.Read.Ok ok -> {
                try {
                    host.setContent(
                            new MarkdownView(MarkdownRenderer.parse(ok.markdown()), this::open));
                } catch (RuntimeException e) {
                    host.setContent(new Label("Markdown 无法解析，已显示原文\n\n" + ok.markdown()));
                }
            }
            case KnowledgeStore.Read.Missing ignored ->
                    host.setContent(new Label("文件不存在"));
            case KnowledgeStore.Read.TooLarge ignored ->
                    host.setContent(new Label("文件过大，未渲染"));
            case KnowledgeStore.Read.Rejected r ->
                    host.setContent(new Label(r.reason()));
        }
        setSources(sourcePaths);
    }

    /**
     * 显示空状态提示。
     */
    private void showEmpty() {
        openGeneration++;
        currentPath = null;
        currentWorkbookSource = null;
        host.setContent(new Label("本轮没有引用原文"));
    }

    /**
     * 从完整路径中提取短文件名（用于链接显示）。
     */
    private static String shortName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /** Resolve task titles off the UI thread; keep the opaque reference for navigation. */
    private String todoLabel(String reference) {
        try {
            String title = store.todos().get(java.util.UUID.fromString(reference.substring(5))).title();
            return title == null || title.isBlank() ? "待办事项" : title;
        } catch (RuntimeException e) {
            return "待办事项（不可用）";
        }
    }
}
