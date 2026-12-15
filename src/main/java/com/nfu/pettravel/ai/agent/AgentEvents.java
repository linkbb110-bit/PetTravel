package com.nfu.pettravel.ai.agent;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.nfu.pettravel.ai.agent.AgentTypes.*;

/** 复用助手的 SSE 事件协议，推送数据库确认后的步骤和提案。订阅关闭与任务取消分别处理。 */
@Component
class AgentEvents {
    private static final long STREAM_MS = 32_000;
    private final ThreadPoolExecutor subscribers = new ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), action -> {
                Thread thread = new Thread(action, "pettravel-agent-sse");
                thread.setDaemon(true);
                return thread;
            });

    SseEmitter stream(View first, Supplier<View> read) {
        var emitter = new SseEmitter(STREAM_MS);
        try {
            Future<?> worker = subscribers.submit(() -> publish(emitter, first, read));
            emitter.onTimeout(() -> worker.cancel(true));
            emitter.onError(failure -> worker.cancel(true));
            emitter.onCompletion(() -> worker.cancel(true));
        } catch (RejectedExecutionException busy) {
            throw new BusinessException(ErrorCode.AI_UNAVAILABLE);
        }
        return emitter;
    }

    private void publish(SseEmitter emitter, View view, Supplier<View> read) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STREAM_MS - 1000);
        try {
            emitter.send(SseEmitter.event().name("started").data(Map.of("taskId", view.task().id())));
            View last = null;
            while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted()) {
                if (!Objects.equals(view, last)) {
                    emitter.send(SseEmitter.event().name("agent").data(view));
                }
                last = view;
                if (view.task().state() != State.PLANNING && view.task().state() != State.CONFIRMING) {
                    break;
                }
                Thread.sleep(450);
                view = read.get();
            }
            emitter.send(SseEmitter.event().name("done").data(Map.of("status", view.task().state())));
            emitter.complete();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException | IllegalStateException disconnected) {
            emitter.complete();
        } catch (RuntimeException unavailable) {
            try {
                emitter.send(SseEmitter.event().name("error").data(Map.of("code", "AGENT_STATUS_UNAVAILABLE")));
                emitter.send(SseEmitter.event().name("done").data(Map.of("status", "UNKNOWN")));
            } catch (IOException | IllegalStateException disconnected) {
                // 状态留在数据库，客户端可重新连接。
            }
            emitter.complete();
        }
    }

    @PreDestroy
    void close() {
        subscribers.shutdownNow();
    }
}
