package com.nfu.pettravel.ai.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.ai.AiModelProperties;
import com.nfu.pettravel.ai.AiToolRecommendationService;
import jakarta.annotation.PreDestroy;
import org.reactivestreams.Subscription;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.nfu.pettravel.ai.assistant.AssistantHistory.Status;

/** Servlet 订阅、模型取消和持久化终态的边界。网络 I/O 期间无数据库行锁。 */
@Service
class AssistantStream {
    private static final int MAX_ANSWER_CHARS = 8000;
    private static final int HEARTBEAT_SECONDS = 2;

    private final AssistantHistory history;
    private final AssistantChat chat;
    private final AssistantSkills skills;
    private final ObjectMapper json;
    private final AiModelProperties configuration;
    private final Map<Key, Running> active = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> daemon(task, "assistant-generation"), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledThreadPoolExecutor heartbeats = new ScheduledThreadPoolExecutor(1,
            task -> daemon(task, "assistant-heartbeat"));

    AssistantStream(AssistantHistory history, AssistantChat chat, AiModelProperties configuration,
                    AssistantSkills skills, ObjectMapper json) {
        this.history = history;
        this.chat = chat;
        this.configuration = configuration;
        this.skills = skills;
        this.json = json;
        heartbeats.setRemoveOnCancelPolicy(true);
    }

    SseEmitter stream(long owner, String id, String request, String question) {
        var key = new Key(owner, id, request);
        var turn = history.start(owner, id, request, question);
        var emitter = new SseEmitter(configuration.requestTimeout().toMillis() + 1000);
        if (turn.replayed()) {
            replay(emitter, turn.reply());
            return emitter;
        }

        var running = new Running(key, emitter);
        active.put(key, running);
        emitter.onCompletion(() -> running.finish(Status.CANCELLED, "DISCONNECTED", true));
        emitter.onError(ignored -> running.finish(Status.CANCELLED, "DISCONNECTED", true));
        emitter.onTimeout(() -> running.finish(Status.FAILED, "TIMEOUT", true));
        running.worker = new FutureTask<>(() -> { generate(running, turn.reply(), question); return null; });
        try {
            running.send("started", Map.of("requestId", request, "messageId", Long.toString(turn.reply().id())));
            running.timeout = heartbeats.schedule(() -> running.finish(Status.FAILED, "TIMEOUT", true),
                    configuration.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            running.heartbeat = heartbeats.scheduleWithFixedDelay(running::ping, HEARTBEAT_SECONDS,
                    HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            workers.execute(running.worker);
        } catch (RejectedExecutionException busy) {
            running.finish(Status.FAILED, "BUSY", true);
        } catch (IOException disconnected) {
            running.finish(Status.CANCELLED, "DISCONNECTED", true);
        }
        return emitter;
    }

    AssistantHistory.Message stop(long owner, String id, String request) {
        var key = new Key(owner, id, request);
        Running running = active.get(key);
        if (running != null) {
            var stopped = running.finish(Status.CANCELLED, "STOPPED", true);
            if (stopped != null) {
                return stopped;
            }
        }
        return history.complete(owner, id, request, Status.CANCELLED, "", null, "STOPPED");
    }

    private void generate(Running running, AssistantHistory.Message reply, String question) {
        try {
            var historyWindow = history.context(running.key.owner(), running.key.id(), reply.id());
            var business = skills.answer(running.key.owner(), question, historyWindow, running::tool);
            if (business.isPresent()) {
                var answer = business.get();
                if (!answer.routes().isEmpty() || !answer.sources().isEmpty()) {
                    running.details = json.writeValueAsString(Map.of("routes", answer.routes(), "citations", answer.sources()));
                }
                running.delta(answer.text());
                running.finish(Status.COMPLETED, null, false);
                return;
            }
            var memory = new AssistantMemory(running.key.id(), historyWindow, question);
            try (var output = chat.stream(memory, question).doOnSubscribe(running::bindModel).toStream(8)) {
                Iterator<String> chunks = output.iterator();
                while (!running.closed.get() && chunks.hasNext()) {
                    running.delta(chunks.next());
                }
            }
            if (running.text().isBlank()) {
                running.finish(Status.FAILED, "EMPTY_RESPONSE", false);
            } else {
                running.finish(Status.COMPLETED, null, false);
            }
        } catch (IOException | UncheckedIOException disconnected) {
            running.finish(Status.CANCELLED, "DISCONNECTED", false);
        } catch (RuntimeException failed) {
            running.finish(Status.FAILED, "MODEL_ERROR", false);
        }
    }

    private void replay(SseEmitter emitter, AssistantHistory.Message reply) {
        try {
            event(emitter, "started", Map.of("requestId", reply.requestId(), "messageId", Long.toString(reply.id()),
                    "replayed", true));
            if (!reply.content().isBlank()) {
                event(emitter, "delta", Map.of("text", reply.content()));
            }
            structured(emitter, reply);
            terminal(emitter, reply);
        } catch (IOException disconnected) {
            // 重放已经落库的结果，连接断开不改变已记录终态。
        } finally {
            emitter.complete();
        }
    }

    private void structured(SseEmitter emitter, AssistantHistory.Message reply) throws IOException {
        if (reply.status() != Status.COMPLETED || reply.details() == null) {
            return;
        }
        var details = json.readTree(reply.details());
        if (!details.path("routes").isEmpty()) {
            event(emitter, "routes", details.path("routes"));
        }
        if (!details.path("citations").isEmpty()) {
            event(emitter, "citation", details.path("citations"));
        }
    }

    private static void terminal(SseEmitter emitter, AssistantHistory.Message reply) throws IOException {
        if (reply.error() != null || reply.status() == Status.GENERATING) {
            event(emitter, "error", Map.of("code", reply.error() == null ? "IN_PROGRESS" : reply.error()));
        }
        event(emitter, "done", Map.of("status", reply.status(), "requestId", reply.requestId()));
    }

    private static void event(SseEmitter emitter, String type, Object payload) throws IOException {
        emitter.send(SseEmitter.event().name(type).data(payload, MediaType.APPLICATION_JSON));
    }

    @PreDestroy
    void shutdown() {
        heartbeats.shutdownNow();
        workers.shutdownNow();
    }

    private static Thread daemon(Runnable action, String name) {
        Thread thread = new Thread(action, name);
        thread.setDaemon(true);
        return thread;
    }

    private record Key(long owner, String id, String request) { }

    private final class Running {
        private final Key key;
        private final SseEmitter emitter;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<Subscription> model = new AtomicReference<>();
        private final StringBuilder buffer = new StringBuilder();
        private FutureTask<Void> worker;
        private ScheduledFuture<?> heartbeat;
        private ScheduledFuture<?> timeout;
        private volatile String details;

        private Running(Key key, SseEmitter emitter) {
            this.key = key;
            this.emitter = emitter;
        }

        private void send(String type, Object payload) throws IOException {
            event(emitter, type, payload);
        }

        private void bindModel(Subscription subscription) {
            model.set(subscription);
            if (closed.get() && model.compareAndSet(subscription, null)) {
                subscription.cancel();
            }
        }

        private void tool(AiToolRecommendationService.ToolProgress progress) {
            if (!closed.get()) {
                try {
                    send("tool", progress);
                } catch (IOException disconnected) {
                    throw new UncheckedIOException(disconnected);
                }
            }
        }

        private void delta(String value) throws IOException {
            synchronized (buffer) {
                if (closed.get()) {
                    return;
                }
                if (buffer.length() + value.length() > MAX_ANSWER_CHARS) {
                    throw new IllegalStateException("Assistant output limit reached");
                }
                buffer.append(value);
            }
            send("delta", Map.of("text", value));
        }

        private String text() {
            synchronized (buffer) {
                return buffer.toString();
            }
        }

        private void ping() {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException disconnected) {
                finish(Status.CANCELLED, "DISCONNECTED", true);
            }
        }

        private synchronized AssistantHistory.Message finish(Status status, String code, boolean cancelWork) {
            if (!closed.compareAndSet(false, true)) {
                return null;
            }
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            if (timeout != null) {
                timeout.cancel(false);
            }
            if (cancelWork) {
                // 直接取消上游订阅，同时打断等候分片的 MVC 工作线程。
                Subscription upstream = model.getAndSet(null);
                if (upstream != null) {
                    upstream.cancel();
                }
                if (worker != null) {
                    worker.cancel(true);
                }
            }
            AssistantHistory.Message result = null;
            try {
                result = history.complete(key.owner(), key.id(), key.request(), status, text(),
                        status == Status.COMPLETED ? details : null, code);
            } catch (RuntimeException persistence) {
                // 持久化异常不发送成功终态，租约到期后由下一次请求回收。
            }
            try {
                if (result == null) {
                    send("error", Map.of("code", "PERSISTENCE"));
                } else {
                    structured(emitter, result);
                    terminal(emitter, result);
                }
            } catch (IOException | IllegalStateException disconnected) {
                // 连接可能先于落库关闭，持久化终态仍可通过历史接口读取。
            } finally {
                active.remove(key, this);
                emitter.complete();
            }
            return result;
        }
    }
}
