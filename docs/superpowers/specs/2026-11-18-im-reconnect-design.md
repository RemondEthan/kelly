# IM 断线手动重连 + 密码驻留内存 + 链路看门狗 — Design

**Date:** 2026-11-18（取代 2026-11-17 草案的自动退避方案）
**Status:** 已实施
**Owner:** user

## 1. 背景

client 是纯 WebSocket 客户端（`ImClient`），server（`kelly-server`）重启或网络异常时会把连接直接断开。client 收到关闭帧后原本只做两件事：标题栏图标变 🔴、往聊天里插一条系统消息。此后 `sendChat` 抛 `IllegalStateException("尚未注册成功")`，用户只能退出重新登录。

用户诉求：**登录时把密码信息保存到内存；之后无论什么原因断线，在聊天窗口点「重连」按钮即可恢复连接。**

## 2. 用户拍板的决定

| 决策点 | 选择 | 说明 |
|---|---|---|
| 重连策略 | **纯手动**：只有点「重连」才尝试 | 未采纳 2026-11-17 草案的自动退避重试 |
| 按钮位置 | **标题栏状态图标旁** | 离线时出现，连接中显示「重连中…」并禁用 |
| 断线期间的消息 | **拒绝并提示**，不排队补发 | 服务端是纯转发，无消息缓存，补发语义不可控 |
| 链路存活看门狗 | **加**（2026-11-18 二次确认） | 最初决定不加；确认资源开销后（复用现有保活定时器，不新增线程，内存 ~16 字节，CPU 低于可测量阈值）改为加入。覆盖静默断网场景 |

## 3. 密码驻留内存

### 3.1 现状已满足

`ImClient` 私有字段 `password`（`ImClient.java`）在 `connect()` 时写入，全程不清理；`ImClient.password()` 是 public，`ChatController.createHistory()` 还用它派生本地聊天档案密钥。因此「登录后密码保存在内存」**不需要新增任何存储**，也不落盘——`SaveLastLoginService` 故意不持久化密码的原则保持不变。

### 3.2 生命周期：随 ImClient 实例存活

密码在 `close()` 里**不能**清除。实现初期曾在 `close()` 里加 `password = ""`，被集成测试当场打脸：

> `close()` → `reconnect()` → `crypto.initialize("", padding)` 派生出错误密钥，
> 与对端（仍用真实口令派生）不一致 → 消息无法解密。

`close()` 是"断开"原语，重连必须能工作，所以凭据保留在 `close()` 中。明文生命周期即 ImClient 实例的生命周期：应用退出或切换用户时实例被丢弃，JVM 随之回收。Java `String` 不可变、无法擦除堆内残留，这与 `docs/design/encrypted-credential-vault.md` 的既有立场一致（限制明文生命周期，不宣称堆里绝无残留）。

## 4. 核心机制：连接代（epoch）隔离

### 4.1 竞态

`ImClient implements WebSocket.Listener` 时所有连接共用一个监听器实例。旧连接的迟到 `onClose` 会无条件执行 `stopKeepalive(); registered = false;` —— **停掉新连接的保活任务**，新连接必然在 90 秒空闲超时被服务端踢掉。共享的 `textBuf` 同理会串味。

### 4.2 解法

`WebSocket.Listener` 下沉为 per-connection 内部类 `SessionListener`，持自己的 epoch 和分片缓冲：

```java
private final class SessionListener implements WebSocket.Listener {
    private final long sessionEpoch;
    private final StringBuilder text = new StringBuilder();
    private boolean stale() { return sessionEpoch != epoch; }
    // onClose / onError / onText 开头都判 stale()，过期直接丢弃
}
```

`openConnection()` 先 `epochSeq.incrementAndGet()` 再 `closeSocket()`，保证旧回调立即失效。

### 4.3 close() 与 closeSocket() 的分工

| 方法 | 用途 | 阻塞 | 保留凭据 |
|---|---|---|---|
| `close()` (public) | 用户主动断开 / 应用退出 | 是（等 close 帧最多 1 秒） | **是**（重连要复用） |
| `closeSocket()` (private) | `openConnection()` 开头换连接、握手失败释放半开连接 | **否** | 是 |

`closeSocket()` 必须非阻塞：它会被 `openConnection()` 调用，后者跑在 WebSocket 的 IO 线程上，阻塞等待会死锁。

## 5. 状态机

只有三态（纯手动方案没有自动重试，不需要等待态）：

```
  connect() ──▶ CONNECTING ──registered──▶ CONNECTED
  reconnect() ──┘              │
                     onClose / onError / 握手超时
                               ▼
                          DISCONNECTED ──reconnect()──▶ CONNECTING
```

`Event` 密封接口新增 `LinkStateChanged(LinkState)`；`ChatController.onEvent` 与
`eventName` 两处穷尽 switch 由编译器强制更新。

## 6. 成员列表清理时机

服务端 `session.cpp:301` 的顺序是「先补发 `peer_connected`、后发 `registered`」，
所以成员必须在**断连时**清空（`dropPeers()`），不能等到重连成功——否则会把刚
收到的新 roster 抹掉。`peersBeforeDrop` 记录断线前的成员 ID，重连后这些成员
不再重复提示「已加入」。

## 7. UI

标题栏 `[用户名 🔴] [重连] ──── [知识库] [A↔B] [字体] [主题] [─ □ ✕]`

- `visible/managed` 绑定 `controller.onlineProperty().not()`，脱机模式永不出现
- `disable` 绑定 `controller.reconnectingProperty()`
- 文案绑定 `Bindings.when(reconnecting).then("重连中…").otherwise("重连")`

断线期间发消息：提示「连接已断开，消息未发送。点击标题栏的「重连」恢复连接」。

## 8. 链路存活看门狗

**解决「无论什么原因断线」里最难的一类：静默断网。**

| 断线原因 | 无看门狗 | 有看门狗 |
|---|---|---|
| 服务端进程被杀/重启 | ✅ TCP RST/FIN，秒级检测 | ✅ 同左 |
| **拔网线/路由器重启** | ❌ TCP 要等分钟级重传超时，期间界面 🟢、按钮不出现 | ✅ ~20 秒判定链路已死，按钮出现 |

### 机制

复用 `ImClient` 现有的 5 秒保活定时器（`startKeepalive()`），**不新增线程**：

```java
// 每个 SessionListener 回调（onOpen/onText/onBinary/onPing/onPong）在 stale 检查通过后：
touchInbound();   // lastInboundNanos = System.nanoTime()

// 保活 tick（每 5 秒一次，单线程复用）：
runKeepaliveTick() {
    if (!registered) return;
    checkLinkIdle();                       // CONNECTED 且静默 >= 20s → handleSessionLost("连接超时")
    if (linkState != CONNECTED) return;    // 刚被判死，本轮不再发送
    sendPing();
    sendEncrypted("text", KEEPALIVE);
}
```

- 阈值 20 秒 = 连续漏 3 个 pong（客户端每 5 秒发 ping，服务端按 RFC 6455 必回 pong；
  服务端自身的 `keep_alive_pings` 也会触发客户端 `onPing`），容忍一次抖动或一次 GC 停顿
- 只在 `CONNECTED` 状态检查：握手阶段有自己的 12 秒超时，CONNECTING 期间不适用静默判定
- 时钟用 `System.nanoTime()`（单调，不受 NTP 跳变影响）
- 密码生命周期不受影响：`handleSessionLost` 不清口令，重连照常可用

### 资源开销

内存 ~16 字节（1 个 volatile long + 1 个 volatile int）；线程 0（复用现有调度器）；
CPU ≈ 每分钟 12 次 nanoTime+比较（< 1µs/分钟）；网络 0（不新增流量，只读已有 pong）。

## 9. 已知限制

| 限制 | 原因 |
|---|---|
| 笔记本深度休眠期间 nanoTime 可能不走 | 唤醒后若连接仍在（服务端早已 90 秒超时踢掉），TCP FIN 会触发 onClose 检测；若 nanoTime 正常累计，看门狗在唤醒后首个 tick 即判死。两种路径都能到 DISCONNECTED |
| 断线期间的消息无法补回 | 服务端纯转发、无缓存，属于服务端能力缺口 |
| 极低概率的解密失败 | 服务端在房间变空时重新生成 padding；双方恰好在房间变空的时间差内先后重连，可能拿到不同 padding |
| 重连后本端 user_id 可能变化 | 仅影响成员列表里的数字标识 |

## 10. 测试

| 测试 | 覆盖点 |
|---|---|
| `ImClientReconnectTest`（15 用例，无服务端） | stale epoch 的 onClose/onError/onText 不影响新连接；当前连接断开发 Closed + DISCONNECTED；重连无地址时立即失败；close() 保留口令；ping/pong 契约；**看门狗**：阈值内不判死 / 超阈值判死且原因「连接超时」/ 握手阶段不判死 / 已关闭不再判死 / 入站帧重新计时 |
| `ImClientReconnectIT`（3 用例，起真实 kserver） | 杀服务端 → DISCONNECTED → 重启 → reconnect() → CONNECTED 且能收发加密消息；服务端不在时重连失败保持 DISCONNECTED；**断开重连后与对端密钥一致**（回归上文的清口令 bug） |
| `ChatControllerReconnectTest`（7 用例） | 状态迁移 → online/reconnecting 属性；系统消息序列「连接已断开 → 正在重新连接… → 已重新连接」；Closed 事件不重复发消息；脱机模式重连是空操作 |

`StubWebSocket` 用于给 `SessionListener` 传非 null 的 socket（stale `onText` 会 `abort()`）。

测试接缝：`currentEpoch()`、`newSessionListener(long)`、`beginConnectionForTest(long)`（设 epoch 并进入 CONNECTING）、`markConnectedForTest(long)`（模拟已注册活跃链路，含 crypto 初始化）、`backdateInboundForTest(long)`（回拨入站时钟）、`runKeepaliveTick()` / `checkLinkIdle()`。

## 11. 实施状态

已完成并验证：

- [x] `ImClient`：epoch 隔离、host/port 留存、`LinkState`、`reconnect()`、`close()`/`closeSocket()` 拆分
- [x] `ImClient`：链路存活看门狗（复用保活定时器，阈值 20 秒，仅在 CONNECTED 检查）
- [x] `ChatController`：`online`/`reconnecting` 属性、`onLinkState`、`dropPeers()`、断线消息提示
- [x] `ChatHeader`：重连按钮
- [x] 单元测试 15 + UI 测试 7 + 集成测试 3，全部通过
- [x] 端到端探针验证：连接 → 断开 → 重连 → 加密通信恢复

已知未解决：`ImageViewerTest.fitsResizedViewportAndSupportsZoomAndActualSize`
在整包测试中偶发超时——**基线（不含本次改动）同样偶发**（3 次中 2 次），
属既有的 JavaFX 布局时序 flaky，与本功能无关。
