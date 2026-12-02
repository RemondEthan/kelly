package com.mordor.kelly.ui.chat;

import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.scene.control.Button;
import javafx.scene.control.TextField;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "kelly.test.javafx", matches = "true")
class ChatAttachmentInputTest {
    @Test
    void enterSendsTheDraftAndOnlyClearsItAfterAcceptance() throws Exception {
        try {
            Platform.startup(() -> Platform.setImplicitExit(false));
        } catch (IllegalStateException ignored) {
            // Another test may already have started JavaFX.
        }
        var sent = new ArrayList<String>();
        var documents = new ArrayList<Path>();
        var replies = new ArrayList<CompletableFuture<ChatController.SendResult>>();
        var input = fx(() -> new InputBar(text -> {
            sent.add(text);
            return ChatController.SendResult.ok();
        }, () -> "tars"));
        var textField = member(input, "textField", TextField.class);
        var sendButton = member(input, "sendBtn", Button.class);
        var setAttachment = InputBar.class.getDeclaredMethod("setAttachment", Path.class);
        setAttachment.setAccessible(true);
        Path file = Path.of("receipt.xlsx");
        fx(() -> {
            input.setDocumentSender((path, text) -> {
                documents.add(path);
                var reply = new CompletableFuture<ChatController.SendResult>();
                replies.add(reply);
                return reply;
            });
            setAttachment.invoke(input, file);
            textField.setText("给对方");
            textField.fireEvent(new ActionEvent());
            assertTrue(sendButton.isDisabled());
            replies.getFirst().complete(ChatController.SendResult.reject("聊天文件传输暂未开放"));
            return null;
        });
        fx(() -> {
            assertEquals("给对方", input.getText());
            assertEquals(file, member(input, "attachment", Path.class));
            textField.setText("@tars");
            sendButton.fire();
            replies.getLast().complete(ChatController.SendResult.ok());
            return null;
        });
        fx(() -> {
            assertEquals(List.of(file, file), documents);
            assertTrue(input.getText().isEmpty());
            assertNull(member(input, "attachment", Path.class));
            setAttachment.invoke(input, file);
            setAttachment.invoke(input, new Object[]{null});
            textField.setText("普通文本");
            sendButton.fire();
            assertEquals(List.of("普通文本"), sent);
            return null;
        });
    }

    private static <T> T member(InputBar input, String name, Class<T> type) throws Exception {
        var field = InputBar.class.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(input));
    }

    private static <T> T fx(Callable<T> callable) throws Exception {
        var task = new FutureTask<>(callable);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }
}
