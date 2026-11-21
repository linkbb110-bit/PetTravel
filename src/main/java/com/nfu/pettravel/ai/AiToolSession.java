package com.nfu.pettravel.ai;

import org.springframework.web.client.ResourceAccessException;
import java.math.BigDecimal;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import static com.nfu.pettravel.ai.RouteRecommendationResponse.Route;

/** Server-only, request-scoped capability. Never serialized to a model. */
final class AiToolSession {
    static final String CONTEXT_KEY = "pettravelSession";
    final long userId;
    final long petId;
    final BigDecimal budget;
    private final long deadline;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger calls = new AtomicInteger();
    volatile List<Route> fallback = List.of();
    volatile boolean prepared;
    private boolean searched;
    private final Map<String, Route> issued = new LinkedHashMap<>();

    AiToolSession(long userId, RouteRecommendationRequest request, Duration timeout) {
        this.userId = userId; this.petId = request.petId(); this.budget = request.budget();
        this.deadline = System.nanoTime() + timeout.toNanos();
    }

    void check() {
        if (closed.get() || Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) throw timeout();
    }

    Duration remaining() {
        check();
        long nanos = deadline - System.nanoTime();
        if (nanos < 1_000_000) throw timeout();
        return Duration.ofNanos(nanos);
    }

    void enter() {
        check();
        if (calls.incrementAndGet() > 4) throw new IllegalArgumentException("Tool call limit reached");
    }

    int calls() { return calls.get(); }
    long waitNanos() { return Math.max(1, deadline - System.nanoTime()); }
    void close() { closed.set(true); }

    synchronized List<Route> record(List<Route> routes) {
        check();
        Set<String> initial = new HashSet<>();
        fallback.forEach(route -> initial.add(route.routeId()));
        List<Route> allowed = routes.stream().filter(route -> initial.contains(route.routeId())).toList();
        allowed.forEach(route -> issued.put(route.routeId(), route));
        searched = true;
        return allowed;
    }

    synchronized boolean searched() { return searched; }
    synchronized List<Route> issued() { return List.copyOf(issued.values()); }

    static ResourceAccessException timeout() {
        return new ResourceAccessException("AI tool request timed out", new HttpTimeoutException("AI request deadline exceeded"));
    }
}
