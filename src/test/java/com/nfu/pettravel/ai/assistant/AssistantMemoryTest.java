package com.nfu.pettravel.ai.assistant;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AssistantMemoryTest {
    @Test
    void advisorSuppliesTypedHistoryOnlyForTheBoundConversation() {
        var source = List.of(new AssistantMemory.Exchange("我的狗叫米米", "记住了"));
        var memory = new AssistantMemory("owned", source, "它叫什么");
        var received = new AtomicReference<List<String>>();
        ChatModel fake = prompt -> {
            received.set(prompt.getInstructions().stream().map(message -> message.getText()).toList());
            return new ChatResponse(List.of(new Generation(new AssistantMessage("米米"))));
        };
        assertThat(AssistantChat.prompt(fake, memory, "它叫什么").call().content()).isEqualTo("米米");
        assertThat(received.get()).containsSubsequence("我的狗叫米米", "记住了", "它叫什么");
        assertThat(new AssistantMemory("other", List.of(), "它叫什么").get("other")).isEmpty();
        assertThatThrownBy(() -> memory.get("other")).isInstanceOf(IllegalArgumentException.class);
        assertThat(memory.get("owned")).hasSize(2).first().isInstanceOf(UserMessage.class);
    }

    @Test
    void keepsNewestCompletePairsAndBoundsOlderContextInUtf8() {
        var messages = new ArrayList<AssistantMemory.Exchange>();
        for (int i = 0; i < 14; i++) {
            messages.add(new AssistantMemory.Exchange("话题" + i + "字".repeat(320), "答案".repeat(250)));
        }
        String current = "这次".repeat(200);
        var memory = new AssistantMemory("owned", messages, current);
        assertThat(memory.get("owned")).isNotEmpty().hasSizeLessThan(17);
        assertThat(memory.get("owned").get(memory.get("owned").size() - 2).getText()).contains("话题13");
        assertThat(AssistantMemory.bytes(current) + memory.get("owned").stream()
                .mapToInt(message -> AssistantMemory.bytes(message.getText()) + AssistantMemory.MESSAGE_OVERHEAD).sum())
                .isLessThanOrEqualTo(AssistantMemory.INPUT_BUDGET - AssistantMemory.SYSTEM_RESERVE);
    }
}
