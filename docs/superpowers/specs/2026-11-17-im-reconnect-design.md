# IM 断线重连（手动按钮 + 自动退避重试）— Design

> **已被取代**：实际实施采用了纯手动方案（无自动退避、无看门狗），并把密码驻留内存纳入设计。
> 现行设计见 `docs/superpowers/specs/2026-11-18-im-reconnect-design.md`。
> 本文档保留作为自动退避方案的决策记录。

**Date:** 2026-11-17
**Status:** 已被取代（2026-11-18 纯手动方案）
**Owner:** user

## 1. Background

当前 client 端是纯 WebSocket 客户端（`ImClient`），server 端（`kelly-server`，C++/boost.beast）重启时会把所有连接直接断开。client 收到关闭帧后**只做两件事**：

- `ChatController.onEvent`（`ChatController.java:960`）把标题栏的 🟢 变成 🔴；
- 往聊天里插一条系统消息（`Event.Closed` 的 reason）。

之后再没有任何动作：没有重连、没有退避重试、没有可以点的按钮。此后 `sendChat` 会抛 `IllegalStateException("尚未注册成功")`，聊天窗口里只会显示"发送失败: 尚未注册成功"。

用户诉求：**聊天窗口里加一个重连按钮，点一下就能重新连上**。经确认后扩展为：断线后自动按退避策略重试若干次，按钮作为手动兜底。

## 2. Goals

- server 重启后，client 能在几秒内**自动**恢复连接，用户无感。
- 聊天窗口（标题栏）提供一个**手动「重连」按钮**，任何时候可点，立即重试。
- 重连过程中 UI 有明确反馈（状态图标变红、按钮变「重连中…」并禁用）。
- 重连失败不卡死：退避重试若干次后停下来，按钮恢复可点，用户可以随时手动再试。

## 3. Non-Goals

- **不做断线期间消息的补发 / 补拉**。服务端是纯转发（`kelly-server/src/room.cpp:184` `broadcast()` 直接发给房间内其他人），没有任何消息缓存或历史队列，断线期间对方发的消息**补不回来**。这是服务端能力问题，不在本次范围。
- 不改服务端代码。现有服务端已满足重连所需的一切语义（见 §5.2）。
- 不做断线消息本地排队后重发（对方可能已经通过其他途径看到，重复语义不可控）。
- 不改登录页的连接流程与错误提示（登录失败仍然回到登录页报错，不自动重试）。

## 4. Anti-Goals

- 不做"静默无限重连"：重试必须有上限，避免服务端长期下线时客户端永远在后台空转。
- 不让重连逻辑渗进 `ChatController` / `ChatHeader` 的网络细节：重连策略、连接参数、epoch 隔离全部留在 `ImClient` 内，UI 层只反映状态。

## 5. 现状分析（已核实）

| 事实 | 位置 | 对方案的影响 |
|------|------|--------------|
| `connect(host, port, imCode, password, username)` 只保存 `username/password/imCode`，**没存 host/port** | `ImClient.java:363` | 必须补存 host/port，否则无法重连 |
| `ImClient` 自己 `implements WebSocket.Listener`，所有连接共用同一个监听器实例 | `ImClient.java:48` | 旧连接的 `onClose` 迟到会污染新连接 → 必须做 epoch 隔离 |
| `onClose` 会 `stopKeepalive()` + `registered=false` | `ImClient.java:512` | 旧连接的迟到回调会**停掉新连接的保活**，新连接随后必然超时掉线 |
| 断线后 `roster` / `avatars` 未清空 | `ImClient.java:512` | 重连时必须清空，否则成员列表出现幽灵成员 |
| 客户端注册时会带上保存的 `user_id` 声明 | `ImClient.java:384` | 服务端 `id_allocator` 持久化 `next_`（`id_allocator.cpp:16`），重启后仍认这个 id |
| 服务端注册时给新加入者补发每个在线成员的 `peer_connected` | `kelly-server/src/room.cpp:120` | 重连后成员列表能自动恢复 |
| 服务端**先**发 `peer_connected`、**后**发 `registered` | `kelly-server/src/session.cpp:301-315`（`room->join()` 在 `send(registered)` 之前） | 清空成员列表的时机必须在**断连时**，不能在"注册成功"时，否则会把刚收到的新 roster 抹掉 |
| 房间在变空时重新生成 padding，重连方从 `registered` 拿新 padding 并重新派生密钥 | `kelly-server/src/room.cpp:98`、`ImClient.java:580` | 双方都重连后密钥仍然一致（同一口令前提下） |
| 服务端重启会重发各成员头像 | `kelly-server/src/session.cpp:316` `replay_avatars` | 头像能自动恢复，不用额外处理 |

## 6. 方案选型

| 方案 | 说明 | 结论 |
|------|------|------|
| **A. 纯手动按钮** | 只加按钮，点一下重连 | 满足原始诉求但 server 重启后用户必须自己发现并点击，体感差 |
| **B. 手动 + 有限自动退避重试** ← 采用 | 断线后自动按 1/2/4/8/15 秒重试，最多 5 次；按钮作为手动兜底 | 覆盖"自动恢复"和"用户干预"两个场景，且重试有上限 |
| **C. 无限重试** | 一直重试直到成功 | 服务端长期下线时客户端永久后台重试，不可预期 |
| **D. 断线消息排队重发** | 本地缓存断线期间的消息，重连后补发 | 需要服务端配合确认送达，重复/漏发语义无法保证，超出范围 |

### 按钮位置

| 位置 | 结论 |
|------|------|
| **标题栏，🟢/🔴 状态图标旁** ← 采用 | 与现有状态指示同处一组，离线时图标变红、旁边冒出「重连」，不遮挡消息区 |
| 聊天区顶部横幅 | 更醒目，但占用消息区、与现有 header 风格割裂 |
| 输入栏旁 | 输入栏已很挤，且发消息与连接状态是两件事 |

## 7. 详细设计

### 7.1 `service/ImClient.java`

**新增公开类型**

```java
public enum LinkState { DISCONNECTED, CONNECTING, CONNECTED, RETRY_WAIT }
```

**新增事件**（`sealed interface Event` 增加一个成员）

```java
record LinkStateChanged(LinkState state, int attempt, long delayMs) implements Event {}
```

- `CONNECTING`：`attempt=0` 表示手动/首次连接，`attempt=n` 表示第 n 次自动重试。
- `RETRY_WAIT`：`attempt=n` 表示第 n 次重试将在 `delayMs` 毫秒后发起。
- `CONNECTED` / `DISCONNECTED`：终态，`attempt` 为已用重试次数。

**新增字段**

```java
private volatile String host = "";
private volatile int port;
private final AtomicLong epochSeq = new AtomicLong();
private volatile long epoch;                       // 当前连接代号
private volatile LinkState linkState = LinkState.DISCONNECTED;
private volatile boolean autoReconnect;             // 是否允许自动重试
private final ScheduledExecutorService retryExec =
        Executors.newSingleThreadScheduledExecutor(r -> daemon("kelly-retry", r));
private ScheduledFuture<?> retryTask;
private volatile int retryAttempt;
private static final int[] RETRY_DELAYS_MS = {1000, 2000, 4000, 8000, 15000};
```

**方法拆分**

```java
public CompletableFuture<Void> connect(String host, int port, String imCode,
                                       String password, String username) {
    this.host = host; this.port = port;
    this.imCode = imCode; this.password = password; this.username = username;
    this.autoReconnect = false;          // 登录阶段不自动重试
    return openConnection();
}

public CompletableFuture<Void> reconnect() {
    if (host.isBlank()) {
        return CompletableFuture.failedFuture(new IllegalStateException("未记录服务器地址"));
    }
    cancelRetry();
    retryAttempt = 0;                    // 手动重连重置退避计数
    autoReconnect = true;
    return openConnection();
}

public boolean isConnected() { return linkState == LinkState.CONNECTED; }
```

`openConnection()` 承担真正的建连：

```java
private CompletableFuture<Void> openConnection() {
    cancelRetry();
    final long myEpoch = epochSeq.incrementAndGet();
    this.epoch = myEpoch;
    closeSocket();                        // 只释放旧 socket，保留凭据
    this.closed = false;
    this.registered = false;
    this.handshake = new CompletableFuture<>();
    roster.clear(); avatars.clear();      // 清掉幽灵成员/头像
    setState(LinkState.CONNECTING, retryAttempt, 0);

    URI uri = URI.create("ws://" + host + ":" + port + "/");
    http.newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .buildAsync(uri, new SessionListener(myEpoch))
            .thenAccept(ws -> {
                if (myEpoch != epoch) { ws.abort(); return; }   // 已被更新的连接取代
                this.socket = ws;
                int claimed = savedUserIds.get(imCode, username);
                enqueueSend(Protocol.register(imCode, username, claimed), false);
            })
            .exceptionally(ex -> {
                if (myEpoch == epoch) {
                    handshake.completeExceptionally(unwrap(ex));
                }
                return null;
            });

    handshake.whenComplete((v, err) -> {
        if (myEpoch != epoch) return;      // 旧连接的迟到回调，丢弃
        if (err != null) {
            closeSocket();
            scheduleRetry();
        } else {
            retryAttempt = 0;
            autoReconnect = true;          // 建立过会话之后才允许自动重试
            setState(LinkState.CONNECTED, 0, 0);
        }
    });
    return handshake.orTimeout(12, TimeUnit.SECONDS);
}
```

**退避重试**

```java
private final AtomicBoolean retryPending = new AtomicBoolean();

private void scheduleRetry() {
    if (!autoReconnect) {
        // 登录阶段失败 / 用户主动关闭：不重试，但连接确实已经死了
        setState(LinkState.DISCONNECTED, retryAttempt, 0);
        return;
    }
    if (retryAttempt >= RETRY_DELAYS_MS.length) {
        setState(LinkState.DISCONNECTED, retryAttempt, 0);   // 放弃，交给用户手动
        return;
    }
    if (!retryPending.compareAndSet(false, true)) return;    // 已有重试在排队，幂等
    int attempt = retryAttempt + 1;
    long delay = RETRY_DELAYS_MS[attempt - 1];
    retryAttempt = attempt;
    setState(LinkState.RETRY_WAIT, attempt, delay);
    retryTask = retryExec.schedule(() -> {
        retryTask = null;
        retryPending.set(false);
        openConnection();
    }, delay, TimeUnit.MILLISECONDS);
}
```

`scheduleRetry()` 必须幂等：一次断连会同时触发 `handleSessionLost()` 和 `handshake.whenComplete` 的失败分支，两条路径都会调它，`retryPending` 的 CAS 保证只排一次程。`cancelRetry()` 里要把 `retryPending` 复位。

**epoch 隔离（本次改动的关键）**

把 `WebSocket.Listener` 从 `ImClient` 本身挪到内部类 `SessionListener`，每个连接一个实例，持有自己的 `epoch` 和 `textBuf`：

```java
private final class SessionListener implements WebSocket.Listener {
    private final long sessionEpoch;
    private final StringBuilder text = new StringBuilder();

    SessionListener(long sessionEpoch) { this.sessionEpoch = sessionEpoch; }
    private boolean stale() { return sessionEpoch != epoch; }

    @Override public void onOpen(WebSocket ws) {
        if (stale()) { ws.abort(); return; }
        ws.request(1);
    }
    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        if (stale()) { ws.abort(); return null; }
        text.append(data);
        if (last) { handleRaw(text.toString()); text.setLength(0); }
        ws.request(1);
        return CompletableFuture.completedFuture(null);
    }
    @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
        if (stale()) return null;         // 旧连接：不碰新连接的状态
        handleSessionLost(reason == null || reason.isBlank() ? "连接已断开" : reason);
        return CompletableFuture.completedFuture(null);
    }
    @Override public void onError(WebSocket ws, Throwable error) {
        if (stale()) return;
        handleSessionLost(error == null || error.getMessage() == null
                ? "WebSocket 错误" : error.getMessage());
    }
    // onPing / onPong / onBinary 同样加 stale() 判断
}
```

`handleSessionLost(reason)`：

```java
private void handleSessionLost(String reason) {
    stopKeepalive();
    registered = false;
    closed = true;
    if (!handshake.isDone()) handshake.completeExceptionally(new IllegalStateException(reason));
    emit(new Event.Closed(reason));
    scheduleRetry();                     // 依据 autoReconnect 决定是否退避重试
}
```

**`close()` 语义调整**

```java
public void close() {                    // 用户主动关闭 / 应用退出
    autoReconnect = false;
    cancelRetry();
    closeSocket();
    closed = true;
    registered = false;
    roster.clear(); avatars.clear();
    setState(LinkState.DISCONNECTED, 0, 0);
    if (!handshake.isDone()) handshake.completeExceptionally(new IllegalStateException("连接已关闭"));
}
```

`closeSocket()` 是内部辅助：**非阻塞**地关 socket（把 close 帧丢给 `sendExec`），不动凭据、不改 `autoReconnect`、不发 `DISCONNECTED`。它会在两条路径被调用：`openConnection()` 开头（换连接）和握手失败时（释放半开连接）——这两处都跑在 WebSocket 的 IO 线程上，不能阻塞。公开的 `close()` 则在 `closeSocket()` 之后额外等最多 1 秒，保证退出时 close 帧发完（保持现有行为）。

### 7.2 `ui/chat/ChatController.java`

**新增状态**

```java
private final BooleanProperty online = new SimpleBooleanProperty(false);
private final BooleanProperty reconnecting = new SimpleBooleanProperty(false);
private volatile ImClient.LinkState linkState = ImClient.LinkState.DISCONNECTED;
private volatile String lastCloseReason = "";
private final Set<Integer> peersBeforeDrop = new HashSet<>();
```

构造函数里初始化 `online.set(!offline())`（进入聊天时客户端已经握手成功），并镜像到 `state.setOnline(...)`。

**事件处理**

`onEvent` 的 switch 增加一个分支：

```java
case ImClient.Event.LinkStateChanged(ImClient.LinkState s, int attempt, long delayMs) ->
        onLinkState(s, attempt, delayMs);
```

`Event.Closed` 分支改为只记录原因（不再立刻插系统消息，避免重试期间刷屏）：

```java
case ImClient.Event.Closed(String reason) -> lastCloseReason = reason;
```

`onLinkState`：

```java
private void onLinkState(ImClient.LinkState next, int attempt, long delayMs) {
    ImClient.LinkState prev = linkState;
    linkState = next;
    switch (next) {
        case CONNECTED -> {
            online.set(true);
            reconnecting.set(false);
            if (prev != CONNECTED) addSystem("已重新连接");
        }
        case CONNECTING -> {
            online.set(false);
            reconnecting.set(true);
            if (prev == DISCONNECTED) addSystem("正在重新连接…");
        }
        case RETRY_WAIT -> {
            online.set(false);
            reconnecting.set(true);
            if (prev == CONNECTED) {
                addSystem("连接已断开" + reasonSuffix() + "，正在重连…");
                dropPeers();             // 断连瞬间清成员，见 §7.3
            }
        }
        case DISCONNECTED -> {
            online.set(false);
            reconnecting.set(false);
            if (prev != DISCONNECTED) addSystem("重连失败" + reasonSuffix());
        }
    }
    if (state != null) state.setOnline(online.get());
}
```

`reasonSuffix()` = `lastCloseReason.isBlank() ? "" : "：" + lastCloseReason`。

**成员列表的清理时机（对应 §5 的服务端时序）**

服务端是"先 `peer_connected`、后 `registered`"，所以 `peers` 必须在**断连时**清空，不能等到重连成功时清：

```java
private void dropPeers() {
    peersBeforeDrop.clear();
    peersBeforeDrop.addAll(peers.keySet());
    peers.clear();
    refreshPeers();
}
```

`PeerJoined` 分支里，判断是否要提示"X 已加入"：

```java
case ImClient.Event.PeerJoined(int userId, String username) -> {
    lastSeenIds.put(username, userId);
    boolean firstSeen = peers.put(userId, username) == null;
    refreshPeers();
    if (firstSeen && !peersBeforeDrop.contains(userId)) {
        addSystem(username + " 已加入");   // 断线重连回来的老成员不重复提示
    }
}
```

重连成功后 `peersBeforeDrop.clear()`。

**公开重连入口**

```java
public void reconnect() {
    if (offline() || state == null || state.client() == null) return;
    state.client().reconnect();
}

public BooleanProperty onlineProperty() { return online; }
public BooleanProperty reconnectingProperty() { return reconnecting; }
```

**断线时发消息的提示**（`sendPeer` 的 catch 分支）

```java
} catch (Exception e) {
    boolean down = state != null && state.client() != null && !state.client().isConnected();
    addSystem(down ? "连接已断开，消息未发送（正在重连…）"
                    : "发送失败: " + (e.getMessage() == null ? "未知错误" : e.getMessage()));
}
```

### 7.3 `ui/chat/ChatHeader.java`

在标题（用户名 + 🟢/🔴）之后、弹性 spacer 之前插入按钮：

```java
Button reconnect = new Button();
reconnect.getStyleClass().add("header-button");
reconnect.setTooltip(new Tooltip("重新连接服务器"));
reconnect.textProperty().bind(Bindings.when(controller.reconnectingProperty())
        .then("重连中…").otherwise("重连"));
reconnect.disableProperty().bind(controller.reconnectingProperty());
reconnect.visibleProperty().bind(controller.onlineProperty().not());
reconnect.managedProperty().bind(controller.onlineProperty().not());
reconnect.setOnAction(e -> controller.reconnect());
```

效果：

```
┌───────────────────────────────────────────────────────────────┐
│ ksw 🔴 [↻ 重连]         [知识库]  ksw ↔ 小明   [A] [🌙] [─ □ ✕] │
└───────────────────────────────────────────────────────────────┘
```

脱机模式（`offline`）下 `online` 恒为 false，按钮会一直显示——因此 `ChatController.onlineProperty()` 在脱机模式下必须返回 false 且按钮额外受 `offline` 约束：`ChatController` 暴露 `public boolean offline()`，`ChatHeader` 用 `controller.offline()` 决定 `visible` 是否额外 `bind(false)`。

### 7.4 状态机总览

```
                 ┌──────────────────────────────────────────┐
                 │            ImClient.LinkState            │
                 └──────────────────────────────────────────┘

  connect() ──▶ CONNECTING ──registered──▶ CONNECTED
                     │                        │
       握手失败/超时  │                        │ onClose / onError
                     ▼                        ▼
                 RETRY_WAIT ◀──失败──(第 n 次重试，仍是 CONNECTING)
                     │  ▲
       退避到点      │  │ 成功
                     ▼  │
                 CONNECTING ──registered──▶ CONNECTED
                     │
        5 次用尽     ▼
                 DISCONNECTED ──reconnect()（手动按钮）──▶ CONNECTING
```

UI 映射：

| LinkState | 图标 | 按钮 | 按钮文字 |
|-----------|------|------|----------|
| CONNECTED | 🟢 | 隐藏 | — |
| CONNECTING | 🔴 | 显示 | 重连中…（禁用） |
| RETRY_WAIT | 🔴 | 显示 | 重连中…（禁用） |
| DISCONNECTED | 🔴 | 显示 | 重连（可点） |

## 8. 聊天窗口系统消息序列

一次"server 重启 → 自动恢复"的完整消息流（不会刷屏）：

```
连接已断开：连接已断开，正在重连…
已重新连接
```

重试全部失败：

```
连接已断开：xxx，正在重连…
重连失败：xxx
```

用户手动点重连：

```
正在重新连接…
已重新连接
```

## 9. 错误处理

| 场景 | 处理 |
|------|------|
| 连接被拒（server 没起） | `buildAsync` 立即异常 → `handshake` 异常完成 → `scheduleRetry()` → 1 秒后重试 |
| 握手超时（12 秒） | `handshake.orTimeout` → 同上；同时 `closeSocket()` 释放半开连接 |
| 旧连接的迟到 `onClose` | epoch 不匹配 → 直接忽略，**不影响新连接的保活与 registered 状态** |
| 服务端返回 `error` 消息 | 现有逻辑：`handshake.completeExceptionally` → 走重试路径 |
| 重试 5 次仍失败 | 进入 `DISCONNECTED`，按钮恢复可点，聊天里提示"重连失败" |
| 用户手动点重连 | 取消待执行的自动重试，`retryAttempt` 归零，立即尝试一次 |
| 应用退出 | `close()` → `autoReconnect=false` → 不会触发任何重连 |
| 脱机模式 | `ChatController.reconnect()` 直接返回，不触碰 `state.client()`（null） |
| 头像/成员在重连后恢复 | 服务端 `replay_avatars` + `peer_connected` 自动补齐，客户端无需额外处理 |

## 10. 测试

### 10.1 单元测试（不起服务端）

| 测试类 | 验证点 |
|--------|--------|
| `ImClientReconnectTest` | ① 旧 epoch 的 `onClose`/`onError`/`onText` 不改变新连接状态；② 退避序列为 1/2/4/8/15 秒且第 6 次不再排程；③ 重试成功后 `retryAttempt` 归零；④ 手动 `reconnect()` 取消待执行的自动重试并立即尝试；⑤ `close()` 后不再排程重试 |
| `ChatControllerReconnectTest` | ① `Closed` → 记录原因但不发消息；② `LinkStateChanged` 状态迁移 → `online`/`reconnecting` 属性正确；③ 系统消息序列（断线→重连中→已重连）符合 §8；④ 重连后老成员不重复提示"已加入"；⑤ 脱机模式下 `reconnect()` 是 no-op |

为可测性，`ImClient` 需要暴露 package-private 的测试接缝：`currentEpoch()`、`newSessionListener(long epoch)`、`nextRetryDelayMs(int attempt)`、`retryAttempt()`。

### 10.2 集成测试（`@EnabledIf` 有服务端二进制）

新增 `ImClientReconnectIT`：起服务端 → client 连接 → 杀掉服务端 → 断言 client 进入 `RETRY_WAIT`/`CONNECTING` → 重启服务端 → 断言 client 在 ~20 秒内自动回到 `CONNECTED`，且能与第二个 client 正常收发加密消息。

服务端二进制查找路径扩展：环境变量 `KSERVER_BIN` → 现有 `server/{build,dist,cmake-build-debug}/kserver` → `../kelly-server/dist/kserver`（本仓库布局）。

### 10.3 手动验证

1. 起服务端，两个 client 登录互相发消息。
2. 杀掉服务端 → 观察 client：🔴 + 「重连」按钮 + 聊天里"连接已断开…正在重连…"。
3. 5 秒内重启服务端 → 观察 client 自动变 🟢，聊天里"已重新连接"，双方能继续发消息。
4. 杀掉服务端后**不**重启，点「重连」→ "正在重新连接…"；再启动服务端 → "已重新连接"。
5. 杀掉服务端超过 5 次重试（>30 秒）→ 聊天里"重连失败"，按钮恢复可点。

## 11. 改动文件清单

修改：

- `src/main/java/com/mordor/kelly/service/ImClient.java`（连接参数留存、epoch 隔离、状态机、退避重试、`reconnect()`）
- `src/main/java/com/mordor/kelly/ui/chat/ChatController.java`（`online`/`reconnecting` 属性、状态迁移、成员清理、系统消息、手动重连入口）
- `src/main/java/com/mordor/kelly/ui/chat/ChatHeader.java`（重连按钮）
- `src/main/java/com/mordor/kelly/service/ImClient.java` 的 `Event` 密封接口新增成员 → 需同步更新 `ChatController.onEvent` 与 `eventName` 两处穷尽 switch
- `src/test/java/com/mordor/kelly/service/ImClientIT.java`（服务端二进制查找路径扩展）

新增：

- `src/test/java/com/mordor/kelly/service/ImClientReconnectTest.java`
- `src/test/java/com/mordor/kelly/service/ImClientReconnectIT.java`
- `src/test/java/com/mordor/kelly/ui/chat/ChatControllerReconnectTest.java`

服务端 `kelly-server`：**不改**。

## 12. 已知限制

| 限制 | 说明 |
|------|------|
| 断线期间的消息无法补回 | 服务端无消息缓存，属于服务端能力缺口，本次不改服务端 |
| 极低概率的解密失败 | 服务端在"房间变空"时重新生成 padding。若双方恰好在房间变空的时间差内先后重连，可能拿到不同 padding → "无法解密"提示。服务端已用 `evict_username` 缓解同用户名抢占，跨端时序问题概率极低 |
| 重连后本端 `user_id` 可能变化 | 服务端 `id_counter` 文件丢失时会分配新 id，只影响成员列表里的数字标识，不影响功能 |
| 重连期间的本地历史不刷新 | 客户端聊天历史是本地加密文件，重连不重新拉取（本来也没有服务端历史可拉） |

## 13. 实施顺序

1. `ImClient`：加 host/port 留存、`LinkState`、`LinkStateChanged` 事件、`SessionListener` epoch 隔离、退避重试、`reconnect()`、`close()` 语义拆分。
2. `ImClient` 单元测试：epoch 隔离 + 退避序列 + 手动重连取消自动重试。
3. `ChatController`：`online`/`reconnecting` 属性、状态迁移、成员清理、系统消息、`reconnect()`。
4. `ChatHeader`：重连按钮（可见性/禁用/文字绑定）。
5. `ChatController` 单元测试。
6. 集成测试 `ImClientReconnectIT` + 手动验证清单。
