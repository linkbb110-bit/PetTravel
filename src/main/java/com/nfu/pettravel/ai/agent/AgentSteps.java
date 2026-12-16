package com.nfu.pettravel.ai.agent;

import java.time.Duration;
import java.util.EnumSet;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.nfu.pettravel.ai.agent.AgentTypes.Step;
import static com.nfu.pettravel.ai.agent.AgentTypes.Task;

/** 每个修订只运行固定工具，执行成功与否以服务端审计结果为准。 */
final class AgentSteps {
    static final int MAX_STEPS = 5;
    private final long deadline = System.nanoTime() + Duration.ofSeconds(22).toNanos();
    private final EnumSet<Tool> seen = EnumSet.noneOf(Tool.class);
    private final AgentStore store;
    private final long user;
    private final Task task;

    AgentSteps(AgentStore store, long user, Task task) {
        this.store = store;
        this.user = user;
        this.task = task;
    }

    <T> T execute(Tool tool, Supplier<T> action, Function<T, String> summary) {
        check();
        if (seen.size() >= MAX_STEPS || !seen.add(tool)) {
            throw new IllegalStateException("越界或重复的工具调用");
        }
        T result;
        try {
            result = action.get();
        } catch (RuntimeException failure) {
            store.record(user, task, new Step(seen.size(), tool.wireName, "FAILED", "工具未完成"));
            throw failure;
        }
        check();
        if (!store.record(user, task, new Step(seen.size(), tool.wireName, "FINISHED", summary.apply(result)))) {
            throw new IllegalStateException("任务已取消或执行租约已结束");
        }
        return result;
    }

    void check() {
        if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
            throw new IllegalStateException("任务规划超时");
        }
    }

    enum Tool {
        GET_MY_PET_INFO("getMyPetInfo"),
        CHECK_ELIGIBILITY("checkEligibility"),
        SEARCH_AVAILABLE_ROUTES("searchAvailableRoutes"),
        RANK_CANDIDATES("rankCandidates"),
        SEARCH_KNOWLEDGE("searchKnowledge");

        private final String wireName;

        Tool(String wireName) {
            this.wireName = wireName;
        }
    }
}
