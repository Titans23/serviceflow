package com.serviceflow.ai;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "serviceflow.ai.mode", havingValue = "demo", matchIfMissing = true)
public final class DemoAiGateway implements AiGateway {

    @Override
    public Optional<String> summarizeConversation(String previousSummary, List<String> olderTurns) {
        // 演示模式从已提交轮次摘录用户目标，走同一套摘要游标和窗口。
        String summary = String.join(
                "\n",
                olderTurns.stream()
                        .map(turn -> turn.lines().findFirst().orElse(""))
                        .toList());
        if (!previousSummary.isBlank()) summary = previousSummary + "\n" + summary;
        return Optional.of(
                summary.substring(Math.max(0, summary.length() - 1000)).strip());
    }

    @Override
    public void streamAnswer(String systemPrompt, String userPrompt, Consumer<String> tokenConsumer) {
        tokenConsumer.accept("您好，我可以帮助您了解商品、查询订单或处理售后问题。");
    }
}
