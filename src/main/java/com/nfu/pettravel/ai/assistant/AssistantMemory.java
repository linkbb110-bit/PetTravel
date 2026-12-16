package com.nfu.pettravel.ai.assistant;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 从已提交的对话历史派生单次模型调用的上下文，生命周期与该轮一致。 */
final class AssistantMemory implements ChatMemory {
    static final int INPUT_BUDGET = 4096;
    static final int SYSTEM_RESERVE = 1024;
    static final int MESSAGE_OVERHEAD = 24;
    static final int MAX_INPUT_BYTES = 2400;
    private static final int SUMMARY_BYTES = 220;
    private static final int MAX_TURNS = 8;

    private final String conversationId;
    private final List<Message> messages;

    AssistantMemory(String conversationId, List<Exchange> chronological, String question) {
        this.conversationId = conversationId;
        int remaining = INPUT_BUDGET - SYSTEM_RESERVE - bytes(question) - MESSAGE_OVERHEAD;
        List<Message> window = new ArrayList<>();
        int index = chronological.size() - 1;
        for (int pairs = 0; index >= 0 && pairs < MAX_TURNS; pairs++, index--) {
            Exchange exchange = chronological.get(index);
            String user = prefix(exchange.user(), 700);
            String reply = prefix(exchange.assistant(), 850);
            int required = bytes(user) + bytes(reply) + 2 * MESSAGE_OVERHEAD;
            if (required > remaining && pairs == 0 && remaining > 4 + 2 * MESSAGE_OVERHEAD) {
                int half = (remaining - 2 * MESSAGE_OVERHEAD) / 2;
                user = prefix(user, half);
                reply = prefix(reply, half);
                required = bytes(user) + bytes(reply) + 2 * MESSAGE_OVERHEAD;
            }
            if (required > remaining) {
                break;
            }
            window.add(0, new AssistantMessage(reply));
            window.add(0, new UserMessage(user));
            remaining -= required;
        }
        if (index >= 0 && remaining > SUMMARY_BYTES + MESSAGE_OVERHEAD) {
            String prefix = "早前的用户话题摘录（仅作背景）：";
            String first = index > 0 ? chronological.get(index - 1).user() + "；" : "";
            String topics = prefix(first + chronological.get(index).user(), SUMMARY_BYTES - bytes(prefix));
            window.add(0, new UserMessage(prefix + topics));
        }
        this.messages = List.copyOf(window);
    }

    String conversationId() {
        return conversationId;
    }

    @Override
    public List<Message> get(String conversationId) {
        requireConversation(conversationId);
        return messages;
    }

    @Override
    public void add(String conversationId, List<Message> exchange) {
        requireConversation(conversationId);
        // Advisor 的自动回写只允许由占位消息的状态转换完成，避免流式中间内容污染历史。
    }

    @Override
    public void clear(String conversationId) {
        requireConversation(conversationId);
        throw new UnsupportedOperationException("Use the authenticated conversation deletion endpoint");
    }

    private void requireConversation(String requestedId) {
        if (!conversationId.equals(requestedId)) {
            throw new IllegalArgumentException("Conversation memory scope mismatch");
        }
    }

    static int bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String prefix(String value, int limit) {
        int end = 0;
        int used = 0;
        while (end < value.length()) {
            int codePoint = value.codePointAt(end);
            int chars = Character.charCount(codePoint);
            int size = codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : chars == 1 ? 3 : 4;
            if (used + size > limit) {
                break;
            }
            used += size;
            end += chars;
        }
        return value.substring(0, end);
    }

    record Exchange(String user, String assistant) { }
}
