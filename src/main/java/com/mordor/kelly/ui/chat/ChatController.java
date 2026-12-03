package com.mordor.kelly.ui.chat;

import com.mordor.kelly.common.Diagnostics;
import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.document.WorkspaceDocumentStore;
import com.mordor.kelly.kelsy.document.XlsxFormatHandler;
import com.mordor.kelly.kelsy.KelsyPaths;
import com.mordor.kelly.kelsy.KelsyMention;
import com.mordor.kelly.kelsy.KelsyRoomSettings;
import com.mordor.kelly.kelsy.KelsyRuntime;
import com.mordor.kelly.kelsy.KelsySendRouter;
import com.mordor.kelly.kelsy.model.AssistantMessage;
import com.mordor.kelly.kelsy.model.MessageBlock;
import com.mordor.kelly.kelsy.service.AskGrounding;
import com.mordor.kelly.kelsy.service.AssistantService;
import com.mordor.kelly.kelsy.service.CitationTurn;
import com.mordor.kelly.kelsy.service.FindQuery;
import com.mordor.kelly.kelsy.service.KnowledgePathExtractor;
import com.mordor.kelly.kelsy.service.KnowledgeStore;
import com.mordor.kelly.kelsy.service.LocalEvidence;
import com.mordor.kelly.kelsy.todo.ReminderBatch;
import com.mordor.kelly.kelsy.todo.ReminderFormat;
import com.mordor.kelly.kelsy.todo.TodoCard;
import com.mordor.kelly.kelsy.todo.TodoReminderService;
import com.mordor.kelly.kelsy.todo.TodoScanner;
import com.mordor.kelly.kelsy.todo.TodoStatus;
import com.mordor.kelly.model.AppState;
import com.mordor.kelly.model.Message;
import com.mordor.kelly.model.RoomMember;
import com.mordor.kelly.model.Sender;
import com.mordor.kelly.service.AvatarService;
import com.mordor.kelly.service.ChatHistory;
import com.mordor.kelly.service.CryptoService;
import com.mordor.kelly.service.ImageAssembler;
import com.mordor.kelly.service.ImageDraft;
import com.mordor.kelly.service.ImageWire;
import com.mordor.kelly.service.ImClient;
import com.mordor.kelly.service.MediaStore;
import com.mordor.kelly.service.PreviewJpeg;
import javafx.animation.Animation;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.IntegerBinding;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.ObservableMap;
import javafx.scene.image.Image;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 聊天业务控制器：管理消息列表、处理 IM 事件、协调 Kelsy 助手交互。
 *
 * <h3>核心职责</h3>
 * <ul>
 *   <li>将 {@link ImClient} 的事件（消息、图片、加入/离开等）转换为 {@link Message} 列表</li>
 *   <li>处理消息发送（文本/图片），包括加密转发和 Kelsy 路由</li>
 *   <li>协调 Kelsy 助手的流式回复、工具调用和引用显示</li>
 *   <li>管理聊天历史的加载、分页和内存缓存</li>
 *   <li>处理待办事项提醒的定时触发</li>
 * </ul>
 *
 * <h3>JavaFX 属性</h3>
 * <p>使用 {@link BooleanProperty} 和 {@link ObjectProperty} 实现响应式数据流：
 * UI 层通过绑定这些属性自动更新，无需手动刷新。</p>
 *
 * <h3>线程模型</h3>
 * <p>ImClient 事件在后台线程触发，通过 {@link Platform#runLater} 切换到 FX 应用线程处理。
 * 所有 UI 更新必须在 FX 线程执行。</p>
 */
public class ChatController {

    /**
     * 消息发送接口：抽象底层 IM 客户端的发送操作，便于测试注入。
     */
    public interface PeerSender {
        /** 发送文本消息 */
        void sendChat(String text) throws Exception;

        /** 发送图片消息（元数据 + 分片数据） */
        default void sendImagePayload(String metaPlaintext, List<String> chunkPlaintexts) throws Exception {
            throw new IllegalStateException("图片发送未接入");
        }
    }

    /** 应用全局状态（用户名、在线状态、头像等） */
    private final AppState state;
    /** IM 配对码（用于标识聊天房间） */
    private final String imCode;
    /** 当前用户名 */
    private final String username;
    /** 聊天历史管理器（加密存储） */
    private final ChatHistory history;
    /** 消息发送器（IM 客户端封装） */
    private final PeerSender peerSender;
    /** 媒体文件存储管理器 */
    private final MediaStore mediaStore;
    /** 接收中的图片分片组装器：mediaId → ImageAssembler */
    private final Map<String, ImageAssembler> incomingImages = new LinkedHashMap<>();
    /** 接收中的图片元数据：mediaId → Meta */
    private final Map<String, ImageWire.Meta> incomingMeta = new LinkedHashMap<>();
    /** Kelsy 房间配置（启用状态、头像、昵称） */
    private final KelsyRoomSettings settings;
    /** Kelsy 运行时实例（管理 API key、助手服务等） */
    private KelsyRuntime runtime;
    /** Kelsy 是否正在处理请求（防止重复提交） */
    private final AtomicBoolean kelsyBusy = new AtomicBoolean();
    /** 实时助手消息（流式生成中） */
    private final ObjectProperty<AssistantMessage> liveAssistant = new SimpleObjectProperty<>();
    /** 知识库面板是否可见 */
    private final BooleanProperty knowledgeVisible = new SimpleBooleanProperty(false);
    /** 助手思考过程是否可见 */
    private final BooleanProperty thinkingVisible = new SimpleBooleanProperty(true);
    /** Kelsy 助手是否启用 */
    private final BooleanProperty kelsyEnabled = new SimpleBooleanProperty(false);
    /** 知识库内存使用是否超限警告 */
    private final BooleanProperty memoryWarn = new SimpleBooleanProperty(false);
    /** 与服务器的连接是否可用（脱机模式恒为 false） */
    private final BooleanProperty online = new SimpleBooleanProperty(false);
    /** 是否正在（重新）连接 */
    private final BooleanProperty reconnecting = new SimpleBooleanProperty(false);
    /** 最近一次断开的原因 */
    private volatile String lastCloseReason = "";
    /** 当前链路状态 */
    private volatile ImClient.LinkState linkState = ImClient.LinkState.DISCONNECTED;
    /** 断线前在线的成员 ID：重连后这些成员不再重复提示「已加入」 */
    private final Set<Integer> peersBeforeDrop = new HashSet<>();
    /** 引用回合管理器：跟踪助手回复中的工具调用和引用 */
    private final CitationTurn citations = new CitationTurn();
    /** 引用源变更回调 */
    private Consumer<List<String>> onCitationSources = paths -> {};
    private Consumer<List<CitationTurn.Evidence>> onCitationEvidence=items->{};
    public void setOnCitationEvidence(Consumer<List<CitationTurn.Evidence>> listener){onCitationEvidence=listener==null?items->{}:listener;}
    /** 打开知识库文件回调 */
    private Consumer<String> onOpenKnowledge = path -> {};
    /** 刷新知识库回调 */
    private Runnable onRefreshKnowledge = () -> {};

    /** 消息列表（ObservableList：列表变化时 UI 自动更新） */
    private final ObservableList<Message> messages = FXCollections.observableArrayList();
    /** 房间成员列表 */
    private final ObservableList<RoomMember> members = FXCollections.observableArrayList();
    /** 人类成员数量绑定（排除 Kelsy 助手） */
    private final IntegerBinding humanCount = Bindings.createIntegerBinding(this::countHumans, members);
    /** 对方头像映射：userId → Image */
    private final ObservableMap<Integer, Image> peerAvatars = FXCollections.observableHashMap();
    /** 在线成员映射：userId → username */
    private final Map<Integer, String> peers = new LinkedHashMap<>();
    /** 用户名到用户 ID 的反向映射 */
    private final Map<String, Integer> lastSeenIds = new LinkedHashMap<>();
    /** 历史加载期间到达的实时消息（加载完成后合并） */
    private final List<Message> liveDuringLoad = new ArrayList<>();
    /** 历史消息是否已加载完成 */
    private boolean historyReady;
    /** 是否处于"跟随最新消息"模式 */
    private boolean followingLatest = true;
    /** 是否正在加载更早的历史消息 */
    private boolean loadingOlder;
    /** 是否已无更早的历史消息 */
    private boolean noMoreOlder;
    /** 是否已真正加载过更早历史（防止布局误触发的 setAll 清空实时消息） */
    private boolean loadedOlder;
    /** 是否为脱机模式（不连接 IM 服务器） */
    private final boolean offline;
    /** 延迟处理的待办事项路径（助手回复完成后再显示引用） */
    private List<String> deferredTodoPaths;
    /** 待办事项提醒服务 */
    private volatile TodoReminderService reminders;
    private volatile boolean controllerClosed;
    private volatile long reminderGeneration;
    private final java.util.Set<UUID> renderedReminderBatches = new java.util.HashSet<>();
    /** 提醒定时器线程池 */
    private ScheduledExecutorService reminderClock;
    /** 下一次提醒的定时任务 */
    private ScheduledFuture<?> reminderTick;

    public ChatController(AppState state) {
        this(state, createHistory(state));
    }

    ChatController(AppState state, ChatHistory history) {
        this.state = state;
        this.offline = state.offline();
        this.username = state.username();
        this.history = history;
        this.mediaStore = MediaStore.defaultStore();
        this.settings = new KelsyRoomSettings();
        this.runtime = null;
        if (state.offline()) {
            this.imCode = OFFLINE_IM_CODE;
            this.peerSender = text -> {
                throw new IllegalStateException("offline");
            };
        } else {
            this.imCode = state.client().imCode();
            this.peerSender = new PeerSender() {
                @Override
                public void sendChat(String text) {
                    state.client().sendChat(text);
                }

                @Override
                public void sendImagePayload(String metaPlaintext, List<String> chunkPlaintexts) {
                    state.client().sendImage(metaPlaintext, chunkPlaintexts);
                }
            };
            state.client().addListener(event -> {
                Diagnostics.log("chat", "queue %s fx=%s", eventName(event), Platform.isFxApplicationThread());
                Platform.runLater(() -> {
                    long t0 = System.nanoTime();
                    onEvent(event);
                    Diagnostics.log("chat", "apply %s %dms peers=%s",
                            eventName(event), Diagnostics.elapsedMs(t0), peers.values());
                });
            });
            peers.putAll(state.client().roster());
            state.client().avatars().forEach((id, png) ->
                    AvatarService.fromPngBytes(png).ifPresent(img -> peerAvatars.put(id, img)));
            state.client().roster().forEach((id, name) -> lastSeenIds.put(name, id));
            // 进入聊天时握手已经成功，链路可用
            online.set(state.client().isConnected());
            linkState = state.client().linkState();
            state.setOnline(online.get());
        }
        if (this.settings.enabled(this.imCode)) {
            try {
                this.runtime = KelsyRuntime.shared(this.username);
            } catch (UnsupportedOperationException ignored) {
                this.runtime = null;
            }
        }
        refreshPeers();
        Diagnostics.log("chat", "controller ready roster=%s header=%s offline=%s",
                peers.values(), state.peerDisplayProperty().get(), state.offline());
        history.loadInitialAsync(loaded -> Platform.runLater(() -> onHistoryLoaded(loaded)));
    }

    ChatController(String imCode, String username, ChatHistory history,
                   PeerSender peerSender, KelsyRoomSettings settings, KelsyRuntime runtime) {
        this(imCode, username, history, peerSender, settings, runtime, false);
    }

    ChatController(String imCode, String username, ChatHistory history,
                   PeerSender peerSender, KelsyRoomSettings settings, KelsyRuntime runtime,
                   boolean offline) {
        this(imCode, username, history, peerSender, settings, runtime, offline, MediaStore.defaultStore());
    }

    ChatController(String imCode, String username, ChatHistory history,
                   PeerSender peerSender, KelsyRoomSettings settings, KelsyRuntime runtime,
                   boolean offline, MediaStore mediaStore) {
        this.state = null;
        this.imCode = imCode;
        this.username = username;
        this.history = history;
        this.peerSender = peerSender;
        this.mediaStore = mediaStore == null ? MediaStore.defaultStore() : mediaStore;
        this.settings = settings;
        this.runtime = runtime;
        this.offline = offline;
        refreshPeers();
    }

    private boolean offline() {
        return state != null ? state.offline() : offline;
    }

    private static ChatHistory createHistory(AppState state) {
        if (state.offline()) {
            return new ChatHistory(
                    ChatHistory.defaultFile(OFFLINE_IM_CODE),
                    CryptoService.forArchive(OFFLINE_ARCHIVE_PASSWORD, OFFLINE_IM_CODE));
        }
        ImClient client = state.client();
        return new ChatHistory(
                ChatHistory.defaultFile(client.imCode()),
                CryptoService.forArchive(client.password(), client.imCode()));
    }

    public ObservableList<Message> getMessages() {
        return messages;
    }

    public ObservableList<RoomMember> getMembers() {
        return members;
    }

    public AppState getState() {
        return state;
    }

    public ObservableMap<Integer, Image> peerAvatars() {
        return peerAvatars;
    }

    public Integer rememberedUserId(String username) {
        return username == null ? null : lastSeenIds.get(username);
    }

    public String imCode() {
        return imCode;
    }

    public IntegerBinding humanCountProperty() {
        return humanCount;
    }

    public ObjectProperty<AssistantMessage> liveAssistantProperty() {
        return liveAssistant;
    }

    public BooleanProperty knowledgeVisibleProperty() {
        return knowledgeVisible;
    }

    public BooleanProperty thinkingVisibleProperty() {
        return thinkingVisible;
    }

    public BooleanProperty kelsyEnabledProperty() {
        return kelsyEnabled;
    }

    public boolean kelsyEnabled() {
        return kelsyEnabled.get();
    }

    /**
     * 连接是否可用。
     *
     * @return 与服务器的链路可用返回 true
     */
    public BooleanProperty onlineProperty() {
        return online;
    }

    /**
     * 是否正在（重新）连接。
     *
     * @return 正在连接返回 true
     */
    public BooleanProperty reconnectingProperty() {
        return reconnecting;
    }

    /**
     * 当前是否处于脱机模式。
     *
     * <p>脱机模式没有服务器连接，重连入口是空操作。</p>
     *
     * @return 脱机模式返回 true
     */
    public boolean offlineMode() {
        return offline();
    }

    /**
     * 手动触发重连。
     *
     * <p>复用同一个 IM 客户端实例重开连接，因此凭据、加密密钥、头像都不需要迁移。</p>
     */
    public void reconnect() {
        if (offline() || state == null || state.client() == null) {
            return;
        }
        state.client().reconnect().exceptionally(ex -> {
            Diagnostics.warn("chat", "reconnect failed: %s", rootMessage(ex));
            return null;
        });
    }

    public KnowledgeStore knowledgeStore() {
        return runtime == null ? null : runtime.store(username);
    }

    public BooleanProperty memoryWarnProperty() {
        return memoryWarn;
    }

    public void setOnCitationSources(Consumer<List<String>> onCitationSources) {
        this.onCitationSources = onCitationSources == null ? paths -> {
        } : onCitationSources;
    }

    public void setOnOpenKnowledge(Consumer<String> onOpenKnowledge) {
        this.onOpenKnowledge = onOpenKnowledge == null ? path -> {
        } : onOpenKnowledge;
    }

    public void setOnRefreshKnowledge(Runnable onRefreshKnowledge) {
        this.onRefreshKnowledge = onRefreshKnowledge == null ? () -> {
        } : onRefreshKnowledge;
    }

    public void openKnowledge(String path) {
        knowledgeVisible.set(true);
        onOpenKnowledge.accept(path);
    }

    public void refreshKnowledge() {
        onRefreshKnowledge.run();
        refreshMemoryWarn();
    }

    public Image avatarOfSecretary() {
        return AvatarService.load(settings.avatarPath(imCode)).orElse(null);
    }

    public Image avatarOf(String username) {
        if (state != null && username != null && username.equals(state.username())) {
            return state.avatar();
        }
        if (username != null && username.equals(this.username)) {
            return state != null ? state.avatar() : null;
        }
        Integer id = lastSeenIds.get(username);
        return id == null ? null : peerAvatars.get(id);
    }

    public record SendResult(boolean accepted, String hint) {
        public static SendResult ok() {
            return new SendResult(true, null);
        }

        public static SendResult reject(String hint) {
            return new SendResult(false, hint);
        }
    }

    public static final String BUSY_HINT = "秘书还在回复";
    public static final String OFFLINE_REJECT_HINT = "脱机登录，消息无法发送";
    public static final String IMAGE_TOO_LARGE_HINT = "图片超过 20MB，无法发送";
    public static final String IMAGE_BAD_HINT = "无法处理这张图片";
    public static final String OFFLINE_IM_CODE = "__offline__";
    public static final String OFFLINE_ARCHIVE_PASSWORD = "offline";

    private final DocumentSelection documents = new DocumentSelection();
    private final String personalSession = UUID.randomUUID().toString();
    private Consumer<List<DocumentSelection.Source>> onWorkbookSources = ignored -> {};

    void setOnWorkbookSources(Consumer<List<DocumentSelection.Source>> listener) {
        onWorkbookSources = listener == null ? ignored -> {} : listener;
    }

    private final java.util.Map<String, List<DocumentSelection.Source>> documentSources = new java.util.LinkedHashMap<>();

    List<DocumentSelection.Source> documentSources(String messageId) {
        return documentSources.getOrDefault(messageId, List.of());
    }

    WorkspaceDocumentStore workspaceDocuments() throws java.io.IOException {
        var store = knowledgeStore();
        if (store == null) {
            throw new IOException("Kelsy 工作区不可用");
        }
        return new WorkspaceDocumentStore(store.workspace(), List.of(new XlsxFormatHandler()));
    }

    private void confirmDocument(DocumentSelection.Batch batch, DocumentSelection.Candidate candidate) {
        if (!settings.enabled(imCode)) {
            return;
        }
        if (!kelsyBusy.compareAndSet(false, true)) {
            addSystem("请等当前回复结束后再选择文件");
            return;
        }
        java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return documents.confirm(workspaceDocuments(), batch.id(), candidate.version());
            } catch (java.io.IOException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }).whenComplete((question, error) -> onFx(() -> {
            if (controllerClosed) {
                return;
            }
            kelsyBusy.set(false);
            if (error != null) {
                addSystem(rootMessage(error));
            } else {
                addSystem("已确认文件 " + candidate.name());
                if (question != null && !question.isBlank()) {
                    startAsk("用户已确认使用「" + candidate.name() + "」。请处理这条原问题中的表内请求，无需再次查找相同文件。\n" + question);
                }
            }
        }));
    }

    private boolean confirmDocumentText(String message) {
        var batch = documents.pending();
        if (batch == null || batch.candidates().isEmpty()) {
            return false;
        }
        String value = KelsyMention.strip(message, settings.nickname(imCode)).strip();
        if (value.equals("取消选择")) {
            addSelf(message);
            documents.discardPending();
            persistAssistant("已取消文件选择。");
            return true;
        }
        if (!value.matches("^(使用|选择|确认使用|确认|用).+")) {
            return false;
        }
        String target = value.replaceFirst("^(使用|选择|确认使用|确认|用)\\s*", "").strip();
        var candidates = batch.candidates();
        for (int index = 0; index < candidates.size(); index++) {
            if (target.equals(Integer.toString(index + 1))) {
                addSelf(message);
                confirmDocument(batch, candidates.get(index));
                return true;
            }
        }
        var choices = candidates.stream().filter(candidate ->
                candidate.name().equalsIgnoreCase(target)
                || candidate.name().replaceFirst("(?i)\\.xlsx$", "").equalsIgnoreCase(target)).toList();
        if (choices.size() == 1) {
            addSelf(message);
            confirmDocument(batch, choices.getFirst());
            return true;
        }
        if (choices.size() > 1 || target.matches("[0-9]+")) {
            addSelf(message);
            persistAssistant(documentConfirmationPrompt(batch));
            return true;
        }
        return false;
    }

    private String documentConfirmationPrompt(DocumentSelection.Batch batch) {
        var prompt = new StringBuilder("你想用哪份文件回答刚才的问题？\n");
        for (int index = 0; index < batch.candidates().size(); index++) {
            var candidate = batch.candidates().get(index);
            prompt.append("\n- ").append(index + 1).append(" · ").append(candidate.name())
                    .append(" · ").append(candidate.importedAt());
            if (!candidate.matches().isEmpty()) {
                prompt.append(" · ").append(String.join("、", candidate.matches().stream().limit(3).toList()));
            }
        }
        String mention = "@" + settings.nickname(imCode);
        prompt.append("\n\n请回复「").append(mention).append(" 使用 1」");
        if (batch.candidates().size() > 1) {
            prompt.append("或其他候选对应的编号");
        }
        return prompt.append("。也可以回复「").append(mention).append(" 取消选择」。").toString();
    }

    private final Map<String, DocumentIntake> intakes = new LinkedHashMap<>();
    private Consumer<String> onIntakeTarget = ignored -> {};
    private DocumentIntake intakeTarget;

    void setOnIntakeTarget(Consumer<String> listener) {
        onIntakeTarget = listener;
    }

    DocumentIntake documentIntake(String messageId) {
        return intakes.get(messageId);
    }

    void restoreDocumentIntake(Message message, Consumer<DocumentIntake> ready, Consumer<String> failed) {
        if (message.document() == null) return;
        var reference = message.document();
        CompletableFuture.supplyAsync(() -> {
            try {
                var store = workspaceDocuments();
                store.snapshot(reference.documentId(), reference.sha256());
                return store.card(reference.documentId());
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((card, error) -> onFx(() -> {
            if (controllerClosed) return;
            if (error != null) {
                failed.accept(rootMessage(error));
                return;
            }
            var intake = intakes.computeIfAbsent(message.id(), ignored -> {
                var restored = new DocumentIntake(card, reference.question());
                restored.needsDetails.set(false);
                restored.retry.set(!reference.question().isBlank());
                return restored;
            });
            ready.accept(intake);
        }));
    }

    CompletionStage<SendResult> sendDocument(Path file, String text) {
        if (!KelsyMention.isMention(text, settings.nickname(imCode))) {
            return CompletableFuture.completedFuture(SendResult.reject("聊天文件传输暂未开放"));
        }
        if (!settings.enabled(imCode) || runtime == null || !runtime.hasApiKey()) {
            return CompletableFuture.completedFuture(SendResult.reject("请先启用并配置 Kelsy"));
        }
        if (!kelsyBusy.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(SendResult.reject(BUSY_HINT));
        }
        String question = KelsyMention.strip(text, settings.nickname(imCode));
        var completion = new CompletableFuture<SendResult>();
        addSystem("正在导入 " + file.getFileName() + "…");
        CompletableFuture.supplyAsync(() -> {
            try {
                return workspaceDocuments().importDocument(file);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((card, error) -> onFx(() -> {
            kelsyBusy.set(false);
            if (controllerClosed || error != null) {
                completion.complete(SendResult.reject(error == null ? "对话已关闭" : rootMessage(error)));
                return;
            }
            var intake = new DocumentIntake(card, question);
            var message = Message.document(UUID.randomUUID().toString(),
                    text + "\n附件：" + card.originalName(), LocalDateTime.now(), username,
                    new Message.DocumentAttachment(card.documentId(), card.sha256(), question));
            intakes.put(message.id(), intake);
            followingLatest = true;
            addMessage(message);
            selectIntake(null);
            documents.selectImported(intake.version());
            completion.complete(SendResult.ok());
            if (!question.isBlank()) {
                askIntake(intake);
            }
        }));
        return completion;
    }

    void askIntake(DocumentIntake intake) {
        if (controllerClosed || !settings.enabled(imCode) || intake.question.isBlank()
                || !kelsyBusy.compareAndSet(false, true)) {
            return;
        }
        intake.retry.set(false);
        var version = intake.version();
        CompletableFuture.runAsync(() -> {
            try {
                workspaceDocuments().snapshot(version.documentId(), version.sha256());
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((ignored, error) -> onFx(() -> {
            if (controllerClosed) {
                return;
            }
            if (error != null) {
                kelsyBusy.set(false);
                intake.feedback.set("无法使用该附件：" + rootMessage(error));
                intake.retry.set(true);
                return;
            }
            startAsk(intake.question, intake);
        }));
    }

    void selectIntake(DocumentIntake intake) {
        intakeTarget = intake;
        onIntakeTarget.accept(intake == null ? null : intake.card.get().originalName());
    }

    void skipIntake(DocumentIntake intake) {
        intake.needsDetails.set(false);
        intake.proposed.set(Map.of());
        intake.feedback.set("");
        if (intakeTarget == intake) selectIntake(null);
    }

    void saveIntake(DocumentIntake intake, Map<String, String> values) {
        if (intake.busy.get() || !intakes.containsValue(intake)) {
            return;
        }
        var previous = intake.card.get();
        intake.busy.set(true);
        CompletableFuture.supplyAsync(() -> {
            try {
                var store = workspaceDocuments();
                try {
                    return new CardSave(store.updateCard(previous.documentId(), previous.sha256(), previous.revision(), values), true);
                } catch (IOException e) {
                    var latest = store.card(previous.documentId());
                    if (previous.sha256().equals(latest.sha256()) && previous.revision() != latest.revision()) {
                        return new CardSave(latest, false);
                    }
                    throw e;
                }
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((saved, error) -> onFx(() -> {
            if (controllerClosed) return;
            intake.busy.set(false);
            if (error != null) {
                intake.feedback.set(rootMessage(error));
                return;
            }
            intake.card.set(saved.card());
            if (!saved.applied()) {
                intake.proposed.set(values);
                intake.feedback.set("资料卡已更新，请核对下方建议后重新确认");
                return;
            }
            intake.needsDetails.set(false);
            intake.proposed.set(Map.of());
            intake.feedback.set("资料卡已保存");
            if (intakeTarget == intake) selectIntake(null);
        }));
    }

    private record CardSave(WorkspaceDocumentStore.Card card, boolean applied) {}

    private boolean handleIntakeDetails(String content) {
        String text = KelsyMention.strip(content, settings.nickname(imCode));
        boolean explicit = text.matches("(?s)^(?:(?:这份文件|这份表|这张表)\\s*)?(叫|主题[是为：:]|用途[是为：:]|用于|主要记录|适用范围[是为：:]|清空).+");
        if (intakeTarget == null && !explicit) return false;
        if (text.endsWith("？") || text.endsWith("?")) return false;
        if (!explicit && text.matches("(?s).*(多少|什么|怎么|如何|有没有|哪[个些]|算一下|统计一下).*")) return false;
        var waiting = intakes.values().stream().filter(intake -> intake.needsDetails.get()).toList();
        DocumentIntake target = intakeTarget != null ? intakeTarget : waiting.size() == 1 ? waiting.getFirst() : null;
        if (target == null) {
            if (waiting.size() > 1) {
                addSystem("有多份文档待补充，请点击对应文件的「补充资料」");
                return true;
            }
            return false;
        }
        if (target.busy.get() || !kelsyBusy.compareAndSet(false, true)) {
            addSystem(BUSY_HINT);
            return true;
        }
        addSelf(content);
        proposeIntakeDetails(target, text, !explicit);
        return true;
    }

    private void proposeIntakeDetails(DocumentIntake target, String text, boolean allowQuestion) {
        var assistant = runtime == null ? null : runtime.ensureAssistant();
        if (assistant == null) {
            kelsyBusy.set(false);
            target.feedback.set("Kelsy 不可用，请重试");
            return;
        }
        target.busy.set(true);
        target.feedback.set("正在整理补充内容…");
        assistant.proposeDocumentDetails(text).whenComplete((fields, error) -> onFx(() -> {
            kelsyBusy.set(false);
            if (controllerClosed) return;
            target.busy.set(false);
            if (error != null) {
                target.feedback.set("整理资料失败：" + rootMessage(error));
                return;
            }
            if (fields.isEmpty()) {
                target.feedback.set("未识别到明确的资料字段，请补充主题或用途");
                if (allowQuestion) {
                    if (offline()) startAsk(text);
                    else startAsk(text, target);
                }
                return;
            }
            target.proposed.set(fields);
            target.feedback.set("请在文档卡片上核对并点击「保存补充」");
            if (intakeTarget == target) selectIntake(null);
        }));
    }

    public SendResult send(String content) {
        if (content == null || content.isBlank()) {
            return SendResult.reject(null);
        }
        boolean enabled = settings.enabled(imCode);
        boolean configured = enabled && runtime != null && runtime.hasApiKey();
        var route = KelsySendRouter.route(
                enabled, kelsyBusy.get(), configured, content, settings.nickname(imCode));
        return switch (route.kind()) {
            case PEER -> {
                if (offline()) {
                    yield SendResult.reject(OFFLINE_REJECT_HINT);
                }
                yield sendPeer(content);
            }
            case BUSY -> SendResult.reject(BUSY_HINT);
            case UNCONFIGURED -> {
                addSystem("尚未配置秘书 API key：" + (runtime == null
                        ? KelsyPaths.defaults().config()
                        : runtime.paths().config()));
                yield SendResult.ok();
            }
            case EMPTY_BODY, SLASH_ERROR -> {
                addSystem(route.error());
                yield SendResult.ok();
            }
            case FIND -> {
                addSelf(content);
                runFind(route.outgoing());
                yield SendResult.ok();
            }
            case ASK -> {
                if (confirmDocumentText(content) || handleIntakeDetails(content)) {
                    yield SendResult.ok();
                }
                addSelf(content);
                startAsk(route.outgoing());
                yield SendResult.ok();
            }
        };
    }

    public SendResult sendImage(ImageDraft draft) {
        if (draft == null || draft.bytes().length == 0) {
            return SendResult.reject(IMAGE_BAD_HINT);
        }
        if (!ImageWire.acceptableSize(draft.bytes().length)) {
            return SendResult.reject(IMAGE_TOO_LARGE_HINT);
        }
        if (offline()) {
            return SendResult.reject(OFFLINE_REJECT_HINT);
        }
        try {
            byte[] preview = PreviewJpeg.encode(draft.bytes());
            String mediaId = UUID.randomUUID().toString();
            MediaStore.Stored stored = mediaStore.save(imCode, mediaId, draft.bytes(), draft.mime(), preview);
            ImageWire.Meta meta = new ImageWire.Meta(
                    1,
                    mediaId,
                    draft.caption(),
                    draft.mime(),
                    draft.bytes().length,
                    ImageWire.sha256Hex(draft.bytes()),
                    ImageWire.b64(preview));
            List<byte[]> parts = ImageWire.split(draft.bytes());
            List<String> chunks = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                chunks.add(ImageWire.encodeChunk(new ImageWire.Chunk(
                        mediaId, i, parts.size(), ImageWire.b64(parts.get(i)))));
            }
            peerSender.sendImagePayload(ImageWire.encodeMeta(meta), chunks);
            followingLatest = true;
            noMoreOlder = false;
            addMessage(Message.image(
                    mediaId,
                    Sender.SELF,
                    draft.caption(),
                    LocalDateTime.now(),
                    username,
                    mediaId,
                    stored.previewRel(),
                    stored.originalRel()));
            return SendResult.ok();
        } catch (Exception e) {
            addSystem("发送失败: " + (e.getMessage() == null ? "未知错误" : e.getMessage()));
            return SendResult.ok();
        }
    }

    public Path mediaFile(String rel) {
        if (rel == null || rel.isBlank()) {
            return null;
        }
        return mediaStore.resolve(imCode, rel);
    }

    public Path mediaDir() {
        return mediaStore.dir(imCode);
    }

    public String secretaryNickname() {
        return settings.nickname(imCode);
    }

    public void enableKelsy(String avatarPath) {
        enableKelsy(avatarPath, RoomMember.SECRETARY_NAME);
    }

    public void enableKelsy(String avatarPath, String nickname) {
        settings.enable(imCode, avatarPath, nickname);
        if (runtime == null) {
            runtime = KelsyRuntime.shared(username);
        }
        kelsyEnabled.set(true);
        refreshPeers();
    }

    public void disableKelsy() {
        settings.disable(imCode);
        knowledgeVisible.set(false);
        kelsyEnabled.set(false);
        refreshPeers();
    }

    private SendResult sendPeer(String content) {
        try {
            peerSender.sendChat(content);
            addSelf(content);
        } catch (Exception e) {
            // 连接断开时不排队补发：直接提示用户，由用户决定是否重连后重发
            boolean down = state != null && state.client() != null && !state.client().isConnected();
            addSystem(down
                    ? "连接已断开，消息未发送。点击标题栏的「重连」恢复连接"
                    : "发送失败: " + (e.getMessage() == null ? "未知错误" : e.getMessage()));
        }
        return SendResult.ok();
    }

    private void addSelf(String content) {
        followingLatest = true;
        noMoreOlder = false;
        addMessage(new Message(
                UUID.randomUUID().toString(),
                Sender.SELF,
                content,
                LocalDateTime.now(),
                username));
    }

    private void startAsk(String outgoing) {
        startAsk(outgoing, null);
    }

    private void startAsk(String outgoing, DocumentIntake intake) {
        documents.discardPending();
        if (intakeTarget != null) selectIntake(null);
        citations.beginAsk();
        onWorkbookSources.accept(List.of());
        onCitationEvidence.accept(List.of());onCitationSources.accept(List.of());knowledgeVisible.set(false);onOpenKnowledge.accept(null);
        kelsyBusy.set(true);
        AssistantService assistant = runtime.ensureAssistant();
        if (assistant == null) {
            kelsyBusy.set(false);
            if (intake != null) intake.retry.set(true);
            return;
        }
        KnowledgeStore store = knowledgeStore();
        if (Platform.isFxApplicationThread()) {
            java.util.concurrent.CompletableFuture.supplyAsync(() -> AskGrounding.prepare(store, outgoing, LocalDate.now()))
                .whenComplete((grounding, error) -> onFx(() -> {
                    if (controllerClosed) return;
                    if (error != null) {
                        kelsyBusy.set(false);
                        if (intake != null) intake.retry.set(true);
                        addSystem("知识检索失败：" + rootMessage(error));
                        return;
                    }
                    sendGroundedAsk(outgoing, assistant, grounding, intake);
                }));
        } else sendGroundedAsk(outgoing, assistant, AskGrounding.prepare(store, outgoing, LocalDate.now()), intake);
    }

    private void sendGroundedAsk(String outgoing, AssistantService assistant, AskGrounding grounding, DocumentIntake intake) {
        AssistantMessage reply = AssistantMessage.streaming(Sender.ASSISTANT);
        liveAssistant.set(reply);
        String conversation = !offline() && intake != null ? intake.conversation : personalSession;
        String prompt = intake == null ? grounding.messageForModel()
                : "本轮已指定附件。请使用 describe_document、read_excel_range 或 query_excel 读取它，不要搜索其他文件。\n" + outgoing;
        var selection = intake == null ? documents : DocumentSelection.forAttachment(intake.version());
        assistant.chat(prompt, conversation, outgoing, selection,
                new AssistantService.ReplyHandler() {
            private final java.util.Set<DocumentSelection.Source> verifiedSources = new java.util.LinkedHashSet<>();

            private DocumentSelection.Batch offeredDocuments;

            @Override public void onDocumentCandidates(DocumentSelection.Batch batch) {
                onFx(() -> {
                    if (!controllerClosed) {
                        offeredDocuments = batch.candidates().isEmpty() ? null : batch;
                        if (offeredDocuments != null) {
                            pendingText.setLength(0);
                            reply.contentProperty().set("");
                        }
                    }
                });
            }

            @Override public void onDocumentSource(DocumentSelection.Source source) {
                onFx(() -> {
                    if (!controllerClosed) {
                        verifiedSources.add(source);
                    }
                });
            }

            private final StringBuilder pendingText = new StringBuilder();
            private final StringBuilder pendingThinking = new StringBuilder();
            private final PauseTransition refresh = new PauseTransition(javafx.util.Duration.millis(50));

            {
                refresh.setOnFinished(event -> flush());
            }

            private void appendDelta(StringBuilder pending, String delta) {
                if (controllerClosed || delta == null || delta.isEmpty()) {
                    return;
                }
                pending.append(delta);
                if (!Platform.isFxApplicationThread()) {
                    flush();
                } else if (refresh.getStatus() != Animation.Status.RUNNING) {
                    refresh.playFromStart();
                }
            }

            private void flush() {
                if (controllerClosed) {
                    pendingText.setLength(0);
                    pendingThinking.setLength(0);
                    return;
                }
                if (!pendingThinking.isEmpty()) {
                    reply.appendThinking(pendingThinking.toString());
                    pendingThinking.setLength(0);
                }
                if (!pendingText.isEmpty()) {
                    reply.append(pendingText.toString());
                    pendingText.setLength(0);
                }
            }

            @Override
            public void onTextDelta(String delta) {
                onFx(() -> {
                    if (offeredDocuments == null) appendDelta(pendingText, delta);
                });
            }

            @Override
            public void onTextEnd() {
                onFx(() -> {
                    flush();
                    reply.finish();
                });
            }

            @Override
            public void onThinkingDelta(String delta) {
                onFx(() -> appendDelta(pendingThinking, delta));
            }

            @Override
            public void onThinkingEnd() {
                onFx(() -> {
                    flush();
                    reply.finishThinking();
                });
            }

            @Override
            public void onToolCall(String name, String argsPreview) {onToolCall(name,name,argsPreview);}
            @Override public void onToolCall(String id,String name,String argsPreview) {
                onFx(() -> {
                    citations.beginTool(id,name);
                    if (argsPreview != null && !argsPreview.isBlank()) {
                        citations.appendToolArgs(id,argsPreview);
                    }
                    reply.addTool(0, name, argsPreview);
                });
            }

            @Override
            public void onToolArgs(String name, String delta) {onToolArgs(name,name,delta);}
            @Override public void onToolArgs(String id,String name,String delta) {
                onFx(() -> {
                    citations.appendToolArgs(id,delta);
                    for (MessageBlock b : reply.blocks()) {
                        if (b.kind() == MessageBlock.Kind.TOOL && name.equals(b.toolName())) {
                            b.appendArgs(delta);
                            break;
                        }
                    }
                    KnowledgePathExtractor.first(citations.toolArgs()).ifPresent(path -> {
                        for (MessageBlock b : reply.blocks()) {
                            if (b.kind() == MessageBlock.Kind.TOOL && name.equals(b.toolName())) {
                                b.openPathProperty().set(path);
                            }
                        }
                    });
                });
            }

            @Override
            public void onToolResult(String name, String summary) {onToolResult(name,name,summary);}
            @Override public void onToolResult(String id,String name,String summary) {
                onFx(() -> {
                    citations.appendToolResult(id,summary);
                    KnowledgePathExtractor.first(citations.toolText()).ifPresent(path -> {
                        for (MessageBlock b : reply.blocks()) {
                            if (b.kind() == MessageBlock.Kind.TOOL && name.equals(b.toolName())) {
                                if (b.openPathProperty().get().isBlank()) {
                                    b.openPathProperty().set(path);
                                }
                            }
                        }
                    });
                });
            }

            @Override public void onToolResultEnd(String id,String name,boolean success){onFx(()->citations.finishTool(id,success));}
            @Override
            public void onComplete() {
                onFx(() -> {
                    refresh.stop();
                    flush();
                    if (controllerClosed) return;
                    reply.finish();
                    liveAssistant.set(null);
                    var workbookSources = List.copyOf(verifiedSources);
                    persistAssistant(offeredDocuments == null ? reply.content()
                            : documentConfirmationPrompt(offeredDocuments), workbookSources);
                    kelsyBusy.set(false);
                    citations.finishTools();
                    boolean retrieved = citations.commitIfRetrieved();
                    Diagnostics.warn("cite", "retrieved=%s shown=%s outgoing=%s",
                            retrieved, citations.shown(), outgoing);
                    if (retrieved) {
                        knowledgeVisible.set(true);
                        onCitationEvidence.accept(citations.evidence());
                        onCitationSources.accept(citations.shown());
                        openKnowledge(citations.evidencePath());
                    }
                    if (!workbookSources.isEmpty()) {
                        knowledgeVisible.set(true);
                        onWorkbookSources.accept(workbookSources);
                    }
                    applyDeferredTodosIfNeeded(retrieved);
                    refreshKnowledge();
                });
            }

            @Override
            public void onError(Throwable error) {
                onFx(() -> {
                    refresh.stop();
                    flush();
                    if (controllerClosed) return;
                    if (intake != null) intake.retry.set(true);
                    documents.discardPending();
                    reply.append("\n[出错] " + rootMessage(error));
                    reply.finish();
                    liveAssistant.set(null);
                    persistAssistant(reply.content());
                    kelsyBusy.set(false);
                });
            }
        });
    }

    private void persistAssistant(String content) {
        persistAssistant(content, List.of());
    }

    private void persistAssistant(String content, List<DocumentSelection.Source> sources) {
        Message message = new Message(
                UUID.randomUUID().toString(),
                Sender.ASSISTANT,
                content == null ? "" : content,
                LocalDateTime.now(),
                settings.nickname(imCode));
        if (!sources.isEmpty()) {
            documentSources.put(message.id(), sources);
            if (documentSources.size() > 500) {
                documentSources.remove(documentSources.keySet().iterator().next());
            }
        }
        history.appendAsync(message);
        if (!historyReady) {
            liveDuringLoad.add(message);
        }
        // 助手回复始终显示在聊天中，不受 followingLatest 影响
        // MessageListView 会根据 followingLatest 决定是否自动滚动到底部
        messages.add(message);
        evictFromHead();
    }

    void setAsking(boolean asking) {
        kelsyBusy.set(asking);
    }

    void applyReminder(ReminderBatch batch, LocalDate today) {
        if (batch == null || batch.todos().isEmpty()) {
            return;
        }
        if (batch.uid()!=null && !renderedReminderBatches.add(batch.uid())) return;
        persistAssistant(ReminderFormat.encode(batch.todos(), today));
        List<String> paths = batch.todos().stream().map(TodoCard::relativePath).toList();
        if (kelsyBusy.get()) {
            deferredTodoPaths = paths;
            return;
        }
        showTodoSources(paths);
    }

    void finishAskWithoutRetrieval() {
        kelsyBusy.set(false);
        applyDeferredTodosIfNeeded(false);
    }

    void attachReminders(TodoReminderService service) {
        stopReminders();
        this.reminders = service;
    }

    void startReminders(TodoReminderService service) {
        attachReminders(service);
        reminderClock = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kelly-todo-reminder");
            t.setDaemon(true);
            return t;
        });
        reminderClock.execute(() -> fireRemindersAt(LocalDateTime.now()));
        scheduleNext(LocalDateTime.now());
    }

    void fireRemindersAt(LocalDateTime now) {
        TodoReminderService service = reminders;
        long generation = reminderGeneration;
        if (service == null || now == null || controllerClosed) return;
        try {
            service.evaluate(now).ifPresent(batch -> onFx(() -> {
                if (controllerClosed || reminders != service || reminderGeneration != generation) return;
                applyReminder(batch, now.toLocalDate());
                Runnable ack = () -> {
                    try {
                        service.commit(batch, now.toLocalDate());
                        if(batch.uid()!=null&&!controllerClosed&&reminders==service&&reminderGeneration==generation)java.util.concurrent.CompletableFuture.runAsync(()->fireRemindersAt(now));
                    }
                    catch (RuntimeException e) { Diagnostics.warn("todo", "Reminder acknowledgement failed: %s", e.getMessage()); }
                };
                if(Platform.isFxApplicationThread()) java.util.concurrent.CompletableFuture.runAsync(ack); else ack.run();
            }));
        } catch (RuntimeException e) { Diagnostics.warn("todo", "Reminder query failed: %s", e.getMessage()); }
    }

    public void close() {
        controllerClosed = true;
        stopReminders();
        history.close();
    }

    public void stopReminders() {
        reminderGeneration++;
        if (reminderTick != null) {
            reminderTick.cancel(false);
            reminderTick = null;
        }
        if (reminderClock != null) {
            reminderClock.shutdownNow();
            reminderClock = null;
        }
        if (reminders != null) reminders.close();
        reminders = null;
    }

    private void showTodoSources(List<String> paths) {
        citations.replaceShown(paths);onCitationEvidence.accept(List.of());
        knowledgeVisible.set(true);
        onCitationSources.accept(citations.shown());
        openKnowledge(citations.firstShown());
    }

    private void applyDeferredTodosIfNeeded(boolean retrieved) {
        List<String> deferred = deferredTodoPaths;
        deferredTodoPaths = null;
        if (!retrieved && deferred != null && !deferred.isEmpty()) {
            showTodoSources(deferred);
        }
    }

    private void scheduleNext(LocalDateTime now) {
        if (reminderClock == null) {
            return;
        }
        LocalDateTime next = TodoReminderService.nextClock(now);
        long delay = Duration.between(now, next).toMillis();
        reminderTick = reminderClock.schedule(() -> {
            LocalDateTime t = LocalDateTime.now();
            fireRemindersAt(t);
            scheduleNext(t);
        }, Math.max(delay, 0), TimeUnit.MILLISECONDS);
    }

    private void refreshMemoryWarn() {
        KnowledgeStore store = knowledgeStore();
        if (store != null) {
            memoryWarn.set(store.memoryBytes() > KnowledgeStore.MEMORY_WARN_BYTES);
        }
    }

    /** 有 FX 工具箱则切回应用线程；单测未启动工具箱时就地执行。 */
    private static void onFx(Runnable action) {
        try {
            if (Platform.isFxApplicationThread()) {
                action.run();
            } else {
                Platform.runLater(action);
            }
        } catch (IllegalStateException ignored) {
            action.run();
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable cur = error;
        while (cur != null && cur.getCause() != null && cur != cur.getCause()) {
            cur = cur.getCause();
        }
        if (cur == null) {
            return "未知错误";
        }
        String message = cur.getMessage();
        return message == null || message.isBlank() ? cur.toString() : message;
    }

    private void runFind(String query) {
        if (runtime == null) {
            return;
        }
        KnowledgeStore store = runtime.store(username);
        Runnable find = () -> {
            try {
                var hits = store.search(FindQuery.parse(query, LocalDate.now()));
                String status = store.index() == null ? "FAILED" : store.index().status().state();
                onFx(() -> { if(!controllerClosed) showFind(hits,status); });
            } catch(RuntimeException e) { onFx(() -> { if(!controllerClosed) addSystem("知识检索暂不可用：" + e.getMessage()); }); }
        };
        if(Platform.isFxApplicationThread()) java.util.concurrent.CompletableFuture.runAsync(find); else find.run();
    }

    private void showFind(List<KnowledgeStore.Hit> hits,String status) {
        citations.beginAsk();onCitationEvidence.accept(List.of());
        onWorkbookSources.accept(List.of());
        citations.addPaths(hits.stream().map(KnowledgeStore.Hit::relativePath).toList());
        if (citations.commitIfRetrieved()) {
            knowledgeVisible.set(true);
            onCitationSources.accept(citations.shown());
            openKnowledge(citations.evidencePath());
        }
        addSystem("READY".equals(status) ? formatFind(hits) : "知识索引状态：" + status + "，结果可能不完整。\n" + (hits.isEmpty()?"请稍后重试。":formatFind(hits)));
    }

    private static String formatFind(List<KnowledgeStore.Hit> hits) {
        if (hits.isEmpty()) {
            return "知识库中没有匹配";
        }
        StringBuilder sb = new StringBuilder();
        for (KnowledgeStore.Hit hit : hits) {
            sb.append(hit.relativePath()).append(':').append(hit.line())
                    .append(' ').append(hit.snippet()).append('\n');
        }
        return sb.toString().strip();
    }

    public void requestOlder() {
        if (loadingOlder || noMoreOlder || messages.isEmpty()) {
            return;
        }
        loadingOlder = true;
        followingLatest = false;
        String firstId = messages.get(0).id();
        history.loadOlderThanAsync(firstId, ChatHistory.PAGE_SIZE, older -> onFx(() -> {
            loadingOlder = false;
            applyOlderPage(older);
        }));
    }

    /** 单测灌入当前可见窗口，不写系统提示。 */
    void showSnapshot(List<Message> snapshot) {
        messages.setAll(snapshot);
        evictFromHead();
        historyReady = true;
    }

    void applyOlderPage(List<Message> older) {
        if (older == null || older.isEmpty()) {
            noMoreOlder = true;
            return;
        }
        loadedOlder = true;
        followingLatest = false;
        noMoreOlder = older.size() < ChatHistory.PAGE_SIZE;
        messages.addAll(0, older);
        while (messages.size() > ChatHistory.MEMORY_CAP) {
            messages.remove(messages.size() - 1);
        }
    }

    public void followLatest() {
        if (followingLatest) {
            return;
        }
        followingLatest = true;
        noMoreOlder = false;
        if (!ScrollFollowPolicy.shouldReloadFromDisk(loadedOlder)) {
            Diagnostics.log("chat", "followLatest resume without setAll (no older page loaded)");
            return;
        }
        loadedOlder = false;
        history.loadNewestAsync(ChatHistory.MEMORY_CAP, newest -> onFx(() -> {
            if (newest.isEmpty() && !messages.isEmpty()) {
                Diagnostics.warn("chat", "followLatest skipped empty disk over %d live msgs", messages.size());
                return;
            }
            messages.setAll(newest);
            evictFromHead();
        }));
    }

    public void stopFollowing() {
        followingLatest = false;
    }

    public boolean followingLatest() {
        return followingLatest;
    }

    void onEvent(ImClient.Event event) {
        switch (event) {
            case ImClient.Event.Chat(String username, String plaintext) ->
                    addMessage(new Message(
                            UUID.randomUUID().toString(),
                            Sender.PEER,
                            plaintext,
                            LocalDateTime.now(),
                            username));
            case ImClient.Event.Image(String username, String plaintext) ->
                    onPeerImage(username, plaintext);
            case ImClient.Event.ImageChunk(String username, String plaintext) ->
                    onPeerImageChunk(plaintext);
            case ImClient.Event.PeerJoined(int userId, String username) -> {
                lastSeenIds.put(username, userId);
                boolean firstSeen = peers.put(userId, username) == null;
                refreshPeers();
                // 断线前就在线的老成员，重连回来时不再重复提示
                if (firstSeen && !peersBeforeDrop.contains(userId)) {
                    addSystem(username + " 已加入");
                }
            }
            case ImClient.Event.PeerLeft(int userId, String username) -> {
                peers.remove(userId);
                refreshPeers();
                addSystem(username + " 已离开");
            }
            case ImClient.Event.PeerAvatar(int userId, String username, byte[] png) -> {
                lastSeenIds.put(username, userId);
                Optional<Image> img = AvatarService.fromPngBytes(png);
                if (img.isPresent()) {
                    peerAvatars.put(userId, img.get());
                    Diagnostics.log("chat", "peer avatar userId=%d user=%s", userId, username);
                } else {
                    Diagnostics.warn("chat", "peer avatar decode failed userId=%d user=%s bytes=%d",
                            userId, username, png == null ? 0 : png.length);
                }
            }
            case ImClient.Event.Closed(String reason) -> {
                // 断开原因只记录，不在这里发消息：状态迁移由 LinkStateChanged 统一处理
                lastCloseReason = reason;
                dropPeers();
            }
            case ImClient.Event.LinkStateChanged(ImClient.LinkState linkState) ->
                    onLinkState(linkState);
            case ImClient.Event.ServerError(String message) ->
                    addSystem("[错误] " + message);
            case ImClient.Event.DecryptFailed(String username) ->
                    addSystem("无法解密 " + username + " 的消息（口令是否一致？）");
            case ImClient.Event.Registered ignored -> {
                // 登录阶段已处理
            }
        }
    }

    /**
     * 处理链路状态变化。
     *
     * <p>状态迁移决定 UI 的在线图标、重连按钮的显隐，以及系统提示文案。</p>
     *
     * @param next 新的链路状态
     */
    private void onLinkState(ImClient.LinkState next) {
        ImClient.LinkState prev = linkState;
        linkState = next;
        switch (next) {
            case CONNECTED -> {
                online.set(true);
                reconnecting.set(false);
                if (prev != ImClient.LinkState.CONNECTED) {
                    addSystem("已重新连接");
                    peersBeforeDrop.clear();
                }
            }
            case CONNECTING -> {
                online.set(false);
                reconnecting.set(true);
                if (prev == ImClient.LinkState.DISCONNECTED) {
                    addSystem("正在重新连接…");
                }
            }
            case DISCONNECTED -> {
                online.set(false);
                reconnecting.set(false);
                if (prev != ImClient.LinkState.DISCONNECTED) {
                    addSystem("连接已断开" + reasonSuffix());
                }
            }
        }
        if (state != null) {
            state.setOnline(online.get());
        }
    }

    /**
     * 断开原因后缀，用于系统提示文案。
     *
     * @return 带冒号的原因描述，无原因时返回空串
     */
    private String reasonSuffix() {
        String reason = lastCloseReason;
        return reason == null || reason.isBlank() ? "" : "：" + reason;
    }

    /**
     * 断线瞬间清空成员列表。
     *
     * <p>服务端在发送 registered 之前先补发 peer_connected，所以成员必须在断连时清，
     * 不能等到重连成功才清，否则会把刚收到的新 roster 抹掉。</p>
     */
    private void dropPeers() {
        if (peers.isEmpty()) {
            return;
        }
        peersBeforeDrop.clear();
        peersBeforeDrop.addAll(peers.keySet());
        peers.clear();
        refreshPeers();
    }

    private void refreshPeers() {
        if (state != null && !state.offline()) {
            if (peers.isEmpty()) {
                state.setPeerDisplay("等待对方");
            } else {
                state.setPeerDisplay(String.join(", ", peers.values()));
            }
        }
        List<RoomMember> next = new ArrayList<>();
        next.add(new RoomMember(RoomMember.SELF_ID, username, true));
        peers.forEach((id, name) -> next.add(new RoomMember(id, name, false)));
        if (settings.enabled(imCode)) {
            next.add(1, RoomMember.kelsy(settings.nickname(imCode)));
        }
        members.setAll(next);
        kelsyEnabled.set(settings.enabled(imCode));
        refreshMemoryWarn();
    }

    private int countHumans() {
        int n = 0;
        for (RoomMember member : members) {
            if (!member.isKelsy()) {
                n++;
            }
        }
        return n;
    }

    private static String eventName(ImClient.Event event) {
        return switch (event) {
            case ImClient.Event.PeerJoined(int userId, String username) ->
                    "PeerJoined(" + userId + "," + username + ")";
            case ImClient.Event.PeerLeft(int userId, String username) ->
                    "PeerLeft(" + userId + "," + username + ")";
            case ImClient.Event.Chat(String username, String plaintext) ->
                    "Chat(" + username + ",len=" + plaintext.length() + ")";
            case ImClient.Event.Closed(String reason) -> "Closed(" + reason + ")";
            case ImClient.Event.LinkStateChanged(ImClient.LinkState linkState) ->
                    "LinkStateChanged(" + linkState + ")";
            case ImClient.Event.ServerError(String message) -> "ServerError(" + message + ")";
            case ImClient.Event.DecryptFailed(String username) -> "DecryptFailed(" + username + ")";
            case ImClient.Event.Registered(int userId, String ignored) -> "Registered(" + userId + ")";
            case ImClient.Event.PeerAvatar(int userId, String username, byte[] png) ->
                    "PeerAvatar(" + userId + "," + username + ",len=" + png.length + ")";
            case ImClient.Event.Image(String username, String plaintext) ->
                    "Image(" + username + ",len=" + plaintext.length() + ")";
            case ImClient.Event.ImageChunk(String username, String plaintext) ->
                    "ImageChunk(" + username + ",len=" + plaintext.length() + ")";
        };
    }

    private void onPeerImage(String username, String plaintext) {
        try {
            ImageWire.Meta meta = ImageWire.parseMeta(plaintext);
            byte[] jpeg = ImageWire.unb64(meta.previewJpeg());
            mediaStore.writePreview(imCode, meta.id(), jpeg);
            incomingMeta.put(meta.id(), meta);
            addMessage(Message.image(
                    meta.id(),
                    Sender.PEER,
                    meta.caption(),
                    LocalDateTime.now(),
                    username,
                    meta.id(),
                    MediaStore.previewName(meta.id()),
                    MediaStore.originalName(meta.id(), meta.mime())));
        } catch (Exception e) {
            Diagnostics.warn("chat", "peer image meta failed: %s", e.toString());
        }
    }

    private void onPeerImageChunk(String plaintext) {
        try {
            ImageWire.Chunk chunk = ImageWire.parseChunk(plaintext);
            ImageAssembler asm = incomingImages.computeIfAbsent(
                    chunk.id(), id -> new ImageAssembler(Math.max(1, chunk.n())));
            if (!asm.offer(chunk.i(), ImageWire.unb64(chunk.data()))) {
                return;
            }
            incomingImages.remove(chunk.id());
            ImageWire.Meta meta = incomingMeta.remove(chunk.id());
            byte[] original = asm.bytes();
            if (meta != null && !meta.sha256().equals(ImageWire.sha256Hex(original))) {
                Diagnostics.warn("chat", "peer image sha mismatch id=%s", chunk.id());
                return;
            }
            String mime = meta == null ? "image/png" : meta.mime();
            mediaStore.writePart(imCode, chunk.id(), original);
            mediaStore.commitOriginal(imCode, chunk.id(), mime);
            ImageViewer.originalReady(mediaStore.resolve(imCode, MediaStore.originalName(chunk.id(), mime)));
        } catch (Exception e) {
            Diagnostics.warn("chat", "peer image chunk failed: %s", e.toString());
        }
    }

    void onHistoryLoaded(List<Message> loaded) {
        List<Message> merged = new ArrayList<>(loaded);
        for (Message live : liveDuringLoad) {
            boolean already = false;
            for (Message existing : merged) {
                if (existing.id().equals(live.id())) {
                    already = true;
                    break;
                }
            }
            if (!already) {
                merged.add(live);
            }
        }
        messages.setAll(merged);
        evictFromHead();
        historyReady = true;
        if (!offline()) {
            if (peers.isEmpty()) {
                addSystem("已加入房间，等待对方连接");
            } else {
                addSystem("已与 " + String.join(", ", peers.values()) + " 连接");
            }
        }
        Diagnostics.log("chat", "history loaded n=%d unlocked=%s", loaded.size(), history.isUnlocked());
    }

    private void addMessage(Message message) {
        history.appendAsync(message);
        if (!historyReady) {
            liveDuringLoad.add(message);
            messages.add(message);
            return;
        }
        if (!followingLatest) {
            return;
        }
        if (loadedOlder) {
            loadedOlder = false;
            noMoreOlder = false;
            history.loadNewestAsync(ChatHistory.MEMORY_CAP, newest -> onFx(() -> {
                List<Message> next = new ArrayList<>(newest);
                boolean present = false;
                for (Message existing : next) {
                    if (existing.id().equals(message.id())) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    next.add(message);
                }
                messages.setAll(next);
                evictFromHead();
            }));
            return;
        }
        messages.add(message);
        evictFromHead();
    }

    private void evictFromHead() {
        while (messages.size() > ChatHistory.MEMORY_CAP) {
            messages.remove(0);
        }
    }

    private void addSystem(String text) {
        addMessage(new Message(
                UUID.randomUUID().toString(),
                Sender.SYSTEM,
                text,
                LocalDateTime.now()));
    }
}
