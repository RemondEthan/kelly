package com.mordor.kelly.ui.chat;

import com.mordor.kelly.kelsy.KelsyPaths;
import com.mordor.kelly.kelsy.KelsyRoomSettings;
import com.mordor.kelly.kelsy.KelsyRoomSettingsTest.MemoryPrefs;
import com.mordor.kelly.kelsy.KelsyRuntime;
import com.mordor.kelly.kelsy.document.DocumentSelection;
import com.mordor.kelly.kelsy.service.AssistantService;
import com.mordor.kelly.kelsy.todo.ReminderBatch;
import com.mordor.kelly.kelsy.todo.ReminderSlot;
import com.mordor.kelly.kelsy.todo.TodoCard;
import com.mordor.kelly.kelsy.todo.TodoReminderService;
import com.mordor.kelly.kelsy.todo.TodoStatus;
import com.mordor.kelly.model.Message;
import com.mordor.kelly.model.RoomMember;
import com.mordor.kelly.model.Sender;
import com.mordor.kelly.service.ChatHistory;
import com.mordor.kelly.service.CryptoService;
import com.mordor.kelly.service.ImClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatControllerKelsyTest {

    @TempDir Path tmp;

    private ChatHistory history;
    private KelsyRuntime runtime;
    private DocumentSelection turnDocuments;

    @AfterEach
    void tearDown() throws Exception {
        if (history != null) {
            history.flush(2, TimeUnit.SECONDS);
            history.close();
        }
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void routesAttachmentOnlyToMentionedKelsyAndPersistsItsVersion() throws Exception {
        routesAttachmentOnlyToMentionedKelsyAndPersistsItsVersion(true);
    }

    @Test
    void importsOnlineAttachmentLocallyAndPersistsItsVersion() throws Exception {
        routesAttachmentOnlyToMentionedKelsyAndPersistsItsVersion(false);
    }

    private void routesAttachmentOnlyToMentionedKelsyAndPersistsItsVersion(boolean offline) throws Exception {
        var peer = new ArrayList<String>();
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var controller = controller(peer, asked, true, true, offline, (text, reply) -> reply.onComplete());
        controller.enableKelsy("", "Ada");
        Path path = tmp.resolve("report.xlsx");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var out = Files.newOutputStream(path)) {
            var sheet = workbook.createSheet("回款");
            sheet.createRow(0).createCell(0).setCellValue("金额");
            sheet.createRow(1).createCell(0).setCellValue(42);
            workbook.write(out);
        }
        assertFalse(controller.sendDocument(path, "给对方").toCompletableFuture().get(5, TimeUnit.SECONDS).accepted());
        assertTrue(controller.workspaceDocuments().list().isEmpty());
        assertTrue(peer.isEmpty());
        assertTrue(controller.sendDocument(path, "@Ada").toCompletableFuture().get(5, TimeUnit.SECONDS).accepted());
        assertTrue(asked.isEmpty());
        var message = controller.getMessages().stream().filter(m -> m.document() != null).findFirst().orElseThrow();
        var restored = com.mordor.kelly.service.HistoryCodec.decode(com.mordor.kelly.service.HistoryCodec.encode(message));
        assertEquals(message.document(), restored.document());
        var intake = controller.documentIntake(message.id());
        var update = java.util.Map.of("topic", "华东到账", "aliases", "月结对账");
        var targetNames = new ArrayList<String>();
        controller.setOnIntakeTarget(targetNames::add);
        controller.selectIntake(intake);
        assertEquals("report.xlsx", targetNames.getLast());
        String details = "这份表叫华东到账，用于月结对账";
        assertEquals(!offline, controller.send(details).accepted());
        assertEquals("report.xlsx", targetNames.getLast());
        assertTrue(intake.proposed.get().isEmpty());
        assertTrue(controller.send("@Ada " + details).accepted());
        assertNull(targetNames.getLast());
        assertEquals(update, intake.proposed.get());
        assertEquals(offline ? List.of() : List.of(details), peer);
        var store = controller.workspaceDocuments();
        var card = store.card(message.document().documentId());
        store.updateCard(card.documentId(), card.revision(), java.util.Map.of("scope", "华东直营"));
        controller.saveIntake(intake, update);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (intake.card.get().revision() != 2 && System.nanoTime() < until) {
            drainFx();
            Thread.sleep(25);
        }
        assertEquals(update, intake.proposed.get());
        assertEquals("华东直营", intake.card.get().field("scope"));
        assertEquals(card.field("topic"), store.card(card.documentId()).field("topic"));
        controller.saveIntake(intake, intake.proposed.get());
        until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (store.card(card.documentId()).revision() == 2 && System.nanoTime() < until) {
            drainFx();
            Thread.sleep(25);
        }
        assertEquals("华东到账", controller.workspaceDocuments().card(message.document().documentId()).field("topic"));
        assertEquals(message.document().documentId(), new com.mordor.kelly.kelsy.document.DocumentSearch(
                controller.workspaceDocuments()).search("月结对账").getFirst().card().documentId());

        Path invalid = Files.writeString(tmp.resolve("invalid.xlsx"), "invalid");
        assertFalse(controller.sendDocument(invalid, "@Ada 算一下总额").toCompletableFuture().get(5, TimeUnit.SECONDS).accepted());
        assertTrue(asked.isEmpty());
        assertEquals(1, controller.workspaceDocuments().list().size());
    }

    @Test
    void attachmentQuestionCanRetryWithoutImportingAgain() throws Exception {
        attachmentQuestionCanRetryWithoutImportingAgain(true);
    }

    @Test
    void onlineAttachmentQuestionCanRetryWithoutSendingToPeer() throws Exception {
        attachmentQuestionCanRetryWithoutImportingAgain(false);
    }

    private void attachmentQuestionCanRetryWithoutImportingAgain(boolean offline) throws Exception {
        var peer = new ArrayList<String>();
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var source = new java.util.concurrent.atomic.AtomicReference<DocumentSelection.Source>();
        var shown = new java.util.concurrent.CompletableFuture<List<DocumentSelection.Source>>();
        var controller = controller(peer, asked, true, true, offline,
                (text, reply) -> {
                    if (asked.size() == 1) {
                        reply.onError(new IllegalStateException("test failure"));
                    } else {
                        reply.onDocumentSource(source.get());
                        reply.onDocumentSource(source.get());
                        reply.onTextDelta("计算结果");
                        reply.onComplete();
                    }
                });
        Path path = tmp.resolve("retry.xlsx");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var out = Files.newOutputStream(path)) {
            workbook.createSheet("回款").createRow(0).createCell(0).setCellValue("金额");
            workbook.write(out);
        }
        assertTrue(controller.sendDocument(path, "@tars 统计金额").toCompletableFuture().get(5, TimeUnit.SECONDS).accepted());
        var message = controller.getMessages().stream().filter(m -> m.document() != null).findFirst().orElseThrow();
        var intake = controller.documentIntake(message.id());
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!intake.retry.get() && System.nanoTime() < until) {
            drainFx();
            Thread.sleep(20);
        }
        assertTrue(intake.retry.get());
        source.set(new DocumentSelection.Source(intake.version(), "回款", "A1"));
        controller.setOnWorkbookSources(sources -> {
            if (!sources.isEmpty()) shown.complete(sources);
        });
        controller.askIntake(intake);
        until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (controller.getMessages().stream().noneMatch(m -> m.content().equals("计算结果"))
                && System.nanoTime() < until) {
            drainFx();
            Thread.sleep(20);
        }
        assertEquals(2, asked.size());
        assertEquals(List.of(source.get()), shown.get(5, TimeUnit.SECONDS));
        assertTrue(controller.knowledgeVisibleProperty().get());
        assertTrue(controller.getMessages().stream().anyMatch(m -> m.content().equals("计算结果")));
        assertTrue(peer.isEmpty());
        assertTrue(asked.stream().allMatch(question -> question.contains("本轮已指定附件")));
        assertEquals(1, controller.workspaceDocuments().list().size());
    }

    @Test
    void onlineMentionCanFindConfirmAndReadWorkspaceDocumentLocally() throws Exception {
        var peer = new ArrayList<String>();
        var asked = new ArrayList<String>();
        var candidates = new java.util.concurrent.atomic.AtomicReference<List<DocumentSelection.Candidate>>();
        var shown = new java.util.concurrent.CompletableFuture<List<DocumentSelection.Source>>();
        var controller = controller(peer, asked, true, true, false, (text, reply) -> {
            if (turnDocuments.confirmed() == null) {
                reply.onDocumentCandidates(turnDocuments.offer(candidates.get(), "统计回款"));
            } else {
                reply.onDocumentSource(new DocumentSelection.Source(turnDocuments.confirmed(), "回款", "A1"));
            }
            reply.onComplete();
        });
        Path path = tmp.resolve("回款.xlsx");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var out = Files.newOutputStream(path)) {
            workbook.createSheet("回款").createRow(0).createCell(0).setCellValue("金额");
            workbook.write(out);
        }
        var card = controller.workspaceDocuments().importDocument(path);
        var version = new DocumentSelection.Version(card.documentId(), card.sha256());
        var other = controller.workspaceDocuments().importDocument(path);
        candidates.set(List.of(
                new DocumentSelection.Candidate(new DocumentSelection.Version(other.documentId(), other.sha256()),
                        other.originalName(), other.importedAt(), List.of("旧表候选")),
                new DocumentSelection.Candidate(version, card.originalName(), card.importedAt(), List.of("目标表候选"))));
        controller.setOnWorkbookSources(sources -> {
            if (!sources.isEmpty()) shown.complete(sources);
        });

        assertTrue(controller.send("@tars 统计回款").accepted());
        assertNull(turnDocuments.confirmed());
        assertFalse(shown.isDone());
        assertTrue(controller.getMessages().stream().anyMatch(message -> message.sender() == Sender.ASSISTANT
                && message.content().contains("2 · 回款.xlsx") && message.content().contains("@tars 使用 1")));
        assertTrue(controller.send("使用 2").accepted());
        assertEquals(List.of("使用 2"), peer);
        assertNull(turnDocuments.confirmed());
        assertTrue(controller.send("@tars 使用 回款.xlsx").accepted());
        assertNull(turnDocuments.confirmed());
        assertTrue(controller.send("@tars 使用 2").accepted());
        assertEquals(List.of(new DocumentSelection.Source(version, "回款", "A1")), shown.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("使用 2"), peer);
    }

    @Test
    void mentionDoesNotCallPeerWhenEnabled() throws Exception {
        List<String> peer = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(peer, asked, true, true);
        assertTrue(c.send("@tars 你好").accepted());
        assertTrue(peer.isEmpty());
        assertEquals(List.of("你好"), asked);
        var last = c.getMessages().getLast();
        assertEquals(Sender.SELF, last.sender());
        assertEquals("@tars 你好", last.content());
    }

    @Test
    void disabledMentionGoesToPeer() throws Exception {
        List<String> peer = new ArrayList<>();
        ChatController c = controller(peer, new ArrayList<>(), false, true);
        assertTrue(c.send("@tars 你好").accepted());
        assertEquals(List.of("@tars 你好"), peer);
    }

    @Test
    void busyMentionRejectedKeepsNoPeerCall() throws Exception {
        List<String> peer = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(peer, asked, true, true);
        c.send("@tars 第一问");
        assertTrue(asked.getFirst().contains("第一问"));
        asked.clear();
        ChatController.SendResult busy = c.send("@tars 第二问");
        assertFalse(busy.accepted());
        assertEquals(ChatController.BUSY_HINT, busy.hint());
        assertTrue(asked.isEmpty());
        assertTrue(peer.isEmpty());
    }

    @Test
    void peerStillSendsWhileBusy() throws Exception {
        List<String> peer = new ArrayList<>();
        ChatController c = controller(peer, new ArrayList<>(), true, true);
        c.send("@tars 第一问");
        assertTrue(c.send("普通").accepted());
        assertEquals(List.of("普通"), peer);
    }

    @Test
    void enableAddsKelsyWithoutChangingHumanCount() throws Exception {
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), false, true);
        assertEquals("ROOM", c.imCode());
        assertEquals(1, c.humanCountProperty().get());
        assertTrue(c.getMembers().stream().noneMatch(RoomMember::isKelsy));
        c.enableKelsy("");
        assertTrue(c.getMembers().stream().anyMatch(RoomMember::isKelsy));
        assertEquals(2, c.getMembers().size());
        assertEquals(1, c.humanCountProperty().get());
        assertEquals(RoomMember.SECRETARY_NAME, RoomMember.kelsy().username());
        assertNull(c.avatarOf(RoomMember.SECRETARY_NAME));
        assertNull(c.avatarOf("kelsy"));
        c.disableKelsy();
        assertTrue(c.getMembers().stream().noneMatch(RoomMember::isKelsy));
        assertEquals(1, c.getMembers().size());
        assertEquals(1, c.humanCountProperty().get());
    }

    @Test
    void enabledCtorIncludesKelsyInMembersNotHumanCount() throws Exception {
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), true, true);
        assertEquals(2, c.getMembers().size());
        assertEquals(1, c.humanCountProperty().get());
    }

    @Test
    void customNickMentionAsksAndTarsGoesPeer() throws Exception {
        List<String> peer = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(peer, asked, false, true);
        c.enableKelsy("", "Ada");
        assertEquals("Ada", c.secretaryNickname());
        assertTrue(c.getMembers().stream().anyMatch(m -> m.isKelsy() && "Ada".equals(m.username())));
        assertTrue(c.send("@Ada 你好").accepted());
        assertEquals(List.of("你好"), asked);
        assertTrue(peer.isEmpty());
        asked.clear();
        assertTrue(c.send("@tars 你好").accepted());
        assertEquals(List.of("@tars 你好"), peer);
    }

    @Test
    void offlinePeerIsRejectedWithoutCallingSender() throws Exception {
        List<String> peer = new ArrayList<>();
        ChatController c = controller(peer, new ArrayList<>(), false, true, true);
        assertEquals(ChatController.OFFLINE_IM_CODE, c.imCode());
        ChatController.SendResult r = c.send("普通");
        assertFalse(r.accepted());
        assertEquals(ChatController.OFFLINE_REJECT_HINT, r.hint());
        assertTrue(peer.isEmpty());
        assertTrue(c.getMessages().isEmpty());
    }

    @Test
    void offlineMentionWithoutTarsIsRejected() throws Exception {
        List<String> peer = new ArrayList<>();
        ChatController c = controller(peer, new ArrayList<>(), false, true, true);
        ChatController.SendResult r = c.send("@tars 你好");
        assertFalse(r.accepted());
        assertEquals(ChatController.OFFLINE_REJECT_HINT, r.hint());
        assertTrue(peer.isEmpty());
    }

    @Test
    void offlineHistoryLoadSkipsWaitingForPeer() throws Exception {
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), false, true, true);
        c.onHistoryLoaded(List.of());
        assertTrue(c.getMessages().isEmpty());
    }

    @Test
    void offlineAskDoesNotCallPeer() throws Exception {
        List<String> peer = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(peer, asked, true, true, true);
        assertTrue(c.send("@tars 你好").accepted());
        assertEquals(List.of("你好"), asked);
        assertTrue(peer.isEmpty());
        ChatController.SendResult plain = c.send("普通");
        assertFalse(plain.accepted());
        assertEquals(ChatController.OFFLINE_REJECT_HINT, plain.hint());
        assertTrue(peer.isEmpty());
    }

    @Test
    void peerLeftRemovesMemberKeepsRememberedId() throws Exception {
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), false, true);
        c.onEvent(new ImClient.Event.PeerJoined(200001, "Bob"));
        assertTrue(c.getMembers().stream().anyMatch(m -> m.userId() == 200001));
        assertEquals(Integer.valueOf(200001), c.rememberedUserId("Bob"));
        c.peerAvatars().put(200001, null);
        c.onEvent(new ImClient.Event.PeerLeft(200001, "Bob"));
        assertTrue(c.getMembers().stream().noneMatch(m -> m.userId() == 200001));
        assertEquals(Integer.valueOf(200001), c.rememberedUserId("Bob"));
        assertTrue(c.peerAvatars().containsKey(200001));
    }

    @Test
    void secretaryAvatarIgnoresPeerNamedTars() throws Exception {
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), true, true);
        c.onEvent(new ImClient.Event.PeerJoined(200002, "tars"));
        assertNull(c.avatarOf("tars"));
        assertNull(c.avatarOfSecretary());
        assertEquals(Integer.valueOf(200002), c.rememberedUserId("tars"));
    }

    @Test
    void answerTextAloneDoesNotCreateVerifiedSources() throws Exception {
        List<List<String>> sources = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(new ArrayList<>(), asked, true, true,
                false, (text, handler) -> {
                    handler.onTextDelta("有一张待办。\n来源：knowledge/todos/2026-09-07-给晓慧发kelly代码.md");
                    handler.onComplete();
                });
        c.setOnCitationSources(sources::add);
        c.setOnOpenKnowledge(opened::add);
        assertTrue(c.send("@tars 我最近有什么待办项？").accepted());
        assertTrue(asked.getFirst().contains("我最近有什么待办项？"));
        drainFx();
        assertTrue(sources.getLast().isEmpty());
        assertFalse(c.knowledgeVisibleProperty().get());
        assertTrue(opened.stream().allMatch(java.util.Objects::isNull));
    }

    @Test
    void todoAskUsesOnlyRetrievedDatabaseTasks() throws Exception {
        List<List<String>> sources = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> ref=new java.util.concurrent.atomic.AtomicReference<>();
        ChatController c=controller(new ArrayList<>(),new ArrayList<>(),true,true,false,(text,handler)->{
            handler.onToolCall("todo_list","{}");
            handler.onToolResult("todo_list", "{\"ok\":true,\"data\":{\"items\":[{\"uid\":\""+ref.get().substring(5)+"\",\"version\":1}]}}");
            handler.onTextDelta("有一条任务。");handler.onComplete();
        });
        var task=c.knowledgeStore().todos().create(new com.mordor.kelly.kelsy.todo.TodoRepository.Input("发代码","",LocalDate.of(2026,9,7),0,List.of()));
        ref.set("todo:"+task.uid());c.setOnCitationSources(sources::add);
        c.send("@tars 有什么待办？");drainFx();assertEquals(List.of(ref.get()),sources.getLast());
    }

    @Test
    void meetingAskOpensDiskCardsWhenReplyHasNoPath() throws Exception {
        List<List<String>> sources = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(new ArrayList<>(), asked, true, true,
                false, (text, handler) -> {
                    handler.onTextDelta("会上定了先申请再发货。");
                    handler.onComplete();
                });
        Path userRoot = c.knowledgeStore().workspace();
        Files.createDirectories(userRoot.resolve("knowledge/meetings"));
        com.mordor.kelly.kelsy.service.ArticleFixtures.writeString(userRoot.resolve("knowledge/meetings/2026-09-04-客户XX-交付licence.md"),
                "# 会议 · 客户XX · 交付 licence\n- 结论：先申请再发货\n");
        com.mordor.kelly.kelsy.service.ArticleFixtures.writeString(userRoot.resolve("knowledge/meetings/unrelated.md"),
                "# 备忘\n- 结论：无关条目\n");
        c.setOnCitationSources(sources::add);
        c.setOnOpenKnowledge(opened::add);
        c.knowledgeStore().index().reconcile();
        assertTrue(c.send("@tars 我最近有什么会议？").accepted());
        assertTrue(asked.getFirst().contains("我最近有什么会议？"));
        drainFx();
        assertTrue(sources.getLast().isEmpty(),"Candidates must be read before becoming verified sources");
        assertFalse(c.knowledgeVisibleProperty().get());
    }

    @Test
    void peopleAskOpensMatchingCard() throws Exception {
        List<List<String>> sources = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        ChatController c = controller(new ArrayList<>(), asked, true, true,
                false, (text, handler) -> {
                    handler.onTextDelta("张三是合作方。");
                    handler.onComplete();
                });
        Path userRoot = c.knowledgeStore().workspace();
        Files.createDirectories(userRoot.resolve("knowledge/people"));
        com.mordor.kelly.kelsy.service.ArticleFixtures.writeString(userRoot.resolve("knowledge/people/张三.md"), "# 张三\n- 角色：合作方\n");
        c.setOnCitationSources(sources::add);
        c.setOnOpenKnowledge(opened::add);
        c.knowledgeStore().index().reconcile();
        assertTrue(c.send("@tars 张三是谁").accepted());
        assertTrue(asked.getFirst().contains("张三是谁"));
        drainFx();
        assertTrue(sources.getLast().isEmpty(),"Candidates must be read before becoming verified sources");
        assertFalse(c.knowledgeVisibleProperty().get());
    }

    @Test
    void reminderPostsAssistantAndOpensFirstTodo() throws Exception {
        List<List<String>> sources = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), true, true);
        c.setOnCitationSources(sources::add);
        c.setOnOpenKnowledge(opened::add);
        var batch = new ReminderBatch(
                List.of(
                        new TodoCard("申请", LocalDate.of(2026, 9, 10), TodoStatus.OPEN,
                                "knowledge/todos/2026-09-10-申请.md"),
                        new TodoCard("周报", LocalDate.of(2026, 9, 12), TodoStatus.OPEN,
                                "knowledge/todos/2026-09-12-周报.md")),
                EnumSet.of(ReminderSlot.LOGIN));
        c.applyReminder(batch, LocalDate.of(2026, 9, 4));
        drainFx();
        Message last = c.getMessages().getLast();
        assertEquals(Sender.ASSISTANT, last.sender());
        assertTrue(last.content().startsWith("还有 2 条待办待处理"));
        assertEquals(List.of(
                "knowledge/todos/2026-09-10-申请.md",
                "knowledge/todos/2026-09-12-周报.md"), sources.getLast());
        drainFx();
        assertEquals("knowledge/todos/2026-09-10-申请.md", opened.getLast());
        assertTrue(c.knowledgeVisibleProperty().get());
    }

    @Test
    void reminderDefersPaneWhileAskingThenAppliesIfNoRetrieval() throws Exception {
        List<List<String>> sources = new ArrayList<>();
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), true, true);
        c.setOnCitationSources(sources::add);
        c.setAsking(true);
        var batch = new ReminderBatch(
                List.of(new TodoCard("申请", LocalDate.of(2026, 9, 10), TodoStatus.OPEN,
                        "knowledge/todos/2026-09-10-申请.md")),
                EnumSet.of(ReminderSlot.TEN));
        c.applyReminder(batch, LocalDate.of(2026, 9, 4));
        drainFx();
        assertEquals(Sender.ASSISTANT, c.getMessages().getLast().sender());
        assertTrue(sources.isEmpty());
        c.finishAskWithoutRetrieval();
        drainFx();
        assertEquals(List.of("knowledge/todos/2026-09-10-申请.md"), sources.getLast());
    }

    @Test
    void fireRemindersAtUsesLedgerCatchUp() throws Exception {
        ChatController c = controller(new ArrayList<>(), new ArrayList<>(), true, true);
        Path userRoot = c.knowledgeStore().workspace();
        c.knowledgeStore().todos().create(new com.mordor.kelly.kelsy.todo.TodoRepository.Input("当天","",LocalDate.of(2026,9,4),0,List.of()));
        c.attachReminders(new TodoReminderService(c.knowledgeStore().todos()));
        c.fireRemindersAt(LocalDateTime.of(2026, 9, 4, 10, 1));
        drainFx();
        assertEquals(Sender.ASSISTANT, c.getMessages().getLast().sender());
        c.fireRemindersAt(LocalDateTime.of(2026, 9, 4, 10, 2));
        drainFx();
        long assistant = c.getMessages().stream().filter(m -> m.sender() == Sender.ASSISTANT).count();
        assertEquals(1, assistant);
        c.stopReminders();
    }

    private ChatController controller(List<String> peer, List<String> asked,
                                      boolean enabled, boolean configured) throws Exception {
        return controller(peer, asked, enabled, configured, false, null);
    }

    private ChatController controller(List<String> peer, List<String> asked,
                                      boolean enabled, boolean configured,
                                      boolean offline) throws Exception {
        return controller(peer, asked, enabled, configured, offline, null);
    }

    private ChatController controller(List<String> peer, List<String> asked,
                                      boolean enabled, boolean configured,
                                      boolean offline,
                                      BiConsumer<String, AssistantService.ReplyHandler> onChat)
            throws Exception {
        KelsyPaths paths = KelsyPaths.forHome(tmp);
        Files.createDirectories(paths.config().getParent());
        if (configured) {
            com.mordor.kelly.kelsy.service.ArticleFixtures.writeString(paths.config(), "{\"model\":{\"apiKey\":\"sk-test\"}}");
        }
        String thatImCode = offline ? ChatController.OFFLINE_IM_CODE : "ROOM";
        KelsyRoomSettings settings = new KelsyRoomSettings(new MemoryPrefs());
        if (enabled) {
            settings.enable(thatImCode, "", RoomMember.SECRETARY_NAME);
        }
        AssistantService fake = new AssistantService() {
            @Override
            public java.util.concurrent.CompletionStage<java.util.Map<String, String>> proposeDocumentDetails(String text) {
                return java.util.concurrent.CompletableFuture.completedFuture(
                        java.util.Map.of("topic", "华东到账", "aliases", "月结对账"));
            }

            @Override
            public void chat(String text, String conversation, String question, DocumentSelection selection,
                             ReplyHandler handler) {
                turnDocuments = selection;
                chat(text, handler);
            }

            @Override
            public void chat(String text, ReplyHandler handler) {
                asked.add(text);
                if (onChat != null) {
                    onChat.accept(text, handler);
                }
            }

            @Override
            public void close() {
            }
        };
        runtime = KelsyRuntime.open(paths, "me", cfg -> fake);
        history = new ChatHistory(
                tmp.resolve("messages.log"),
                CryptoService.forArchive("pw", thatImCode));
        assertTrue(history.open());
        return new ChatController(
                thatImCode,
                "me",
                history,
                peer::add,
                settings,
                runtime,
                offline);
    }
    private static void drainFx() throws Exception {
        if(javafx.application.Platform.isFxApplicationThread())return;
        var latch=new java.util.concurrent.CountDownLatch(1);
        try { javafx.application.Platform.runLater(latch::countDown); }
        catch(IllegalStateException noToolkit){return;}
        assertTrue(latch.await(5,java.util.concurrent.TimeUnit.SECONDS));
    }
}
