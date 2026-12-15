package com.nfu.pettravel.ai.agent;

import com.nfu.pettravel.ai.knowledge.KnowledgeAnswer;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/** 对话保存交流历史，任务保存执行状态，提案是独立于订单的可失效报价。 */
final class AgentTypes {
    private AgentTypes() {
    }

    enum State {
        PLANNING, NEEDS_INPUT, AWAITING_CONFIRMATION, CONFIRMING, BOOKED, FAILED, CANCELLED, EXPIRED
    }

    enum OfferState {
        OFFERED, CLAIMED, BOOKED, REVOKED, EXPIRED, STALE
    }

    record Requirements(LocalDate date, LocalDate endDate, LocalTime from, LocalTime until, BigDecimal budget,
                        String petId, String region, String preference, String knowledgeQuestion, String restriction) {
    }

    record Task(String id, String conversationId, String goal, int revision, State state,
                Requirements requirements, String message, Instant expiresAt) {
    }

    record Step(int ordinal, String tool, String outcome, String summary) {
    }

    record Snapshot(String petName, String routeTitle, Instant startsAt, Instant endsAt, int stock,
                    boolean eligible, boolean conflictFree, List<KnowledgeAnswer.Source> sources, String reason) {
    }

    record Offer(String id, int revision, OfferState state, String petId, String routeId, String sessionId,
                 BigDecimal amount, String currency, Instant createdAt, Instant expiresAt, Snapshot snapshot,
                 String orderId) {
    }

    record View(Task task, List<Step> steps, Offer proposal) {
    }

    record Run(Task task, boolean acquired) {
    }
}
