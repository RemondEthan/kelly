package com.mordor.kelly.ui.chat;

import javafx.beans.binding.Bindings;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;

import java.util.Map;

final class DocumentIntakeCard extends VBox {
    private static final Map<String, String> LABELS = Map.of(
            "topic", "业务主题", "grain", "每行代表什么", "scope", "适用范围",
            "period", "时间范围与口径", "aliases", "常用叫法与用途");

    DocumentIntakeCard(ChatController controller, DocumentIntake intake) {
        super(5);
        setPadding(new Insets(4, 10, 6, 38));
        Label title = new Label();
        title.textProperty().bind(Bindings.createStringBinding(
                () -> "已导入 " + intake.card.get().originalName() + " · " + intake.card.get().field("topic"), intake.card));
        Label summary = new Label();
        summary.setWrapText(true);
        summary.textProperty().bind(Bindings.createStringBinding(() -> {
            String description = intake.card.get().field("description");
            return description.isBlank() ? "可以手动补充这份文件的描述。" : description;
        }, intake.card));
        Label currentDetails = new Label();
        currentDetails.setWrapText(true);
        currentDetails.textProperty().bind(Bindings.createStringBinding(() ->
                String.join("　", java.util.List.of("grain", "scope", "period", "aliases").stream()
                        .filter(key -> !intake.card.get().field(key).isBlank())
                        .map(key -> LABELS.get(key) + "  " + intake.card.get().field(key)).toList()), intake.card));
        visibleWhen(currentDetails, currentDetails.textProperty().isNotEmpty());
        Label question = new Label("这份文件在团队里叫什么，通常用来做什么？");
        question.setWrapText(true);
        visibleWhen(question, intake.needsDetails);
        Label feedback = new Label();
        feedback.textProperty().bind(intake.feedback);
        feedback.setWrapText(true);
        Label proposed = new Label();
        proposed.setWrapText(true);
        proposed.textProperty().bind(Bindings.createStringBinding(() ->
                String.join("\n", intake.proposed.get().entrySet().stream()
                        .map(entry -> LABELS.get(entry.getKey()) + "  " + entry.getValue()).toList()), intake.proposed));

        Button confirm = new Button("确认摘要");
        confirm.setOnAction(event -> controller.saveIntake(intake, Map.of("topic", intake.card.get().field("topic"))));
        var hasProposal = Bindings.createBooleanBinding(() -> !intake.proposed.get().isEmpty(), intake.proposed);
        visibleWhen(confirm, intake.needsDetails.and(hasProposal.not()));
        Button edit = new Button("补充资料");
        edit.setOnAction(event -> controller.selectIntake(intake));
        Button skip = new Button("暂时跳过");
        skip.setOnAction(event -> controller.skipIntake(intake));
        visibleWhen(skip, intake.needsDetails);
        Button apply = new Button("保存补充");
        visibleWhen(apply, hasProposal);
        apply.setOnAction(event -> controller.saveIntake(intake, intake.proposed.get()));
        Button retry = new Button("重试回答");
        visibleWhen(retry, intake.retry);
        retry.setOnAction(event -> controller.askIntake(intake));
        for (Button button : new Button[]{confirm, edit, skip, apply}) {
            button.disableProperty().bind(intake.busy);
        }
        getChildren().addAll(title, summary, currentDetails, question, feedback, proposed, new FlowPane(6, 5, confirm, edit, skip, apply, retry));
    }

    private static void visibleWhen(javafx.scene.Node node, javafx.beans.value.ObservableBooleanValue condition) {
        node.visibleProperty().bind(condition);
        node.managedProperty().bind(node.visibleProperty());
    }
}
