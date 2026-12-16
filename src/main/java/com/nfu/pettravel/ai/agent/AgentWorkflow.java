package com.nfu.pettravel.ai.agent;

import com.nfu.pettravel.ai.knowledge.KnowledgeAnswer;
import com.nfu.pettravel.ai.knowledge.KnowledgeService;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.nfu.pettravel.ai.agent.AgentTypes.*;

/** 规划与预约相互独立。规划工作线程只接收鉴权后传入的显式用户 ID。 */
@Service
class AgentWorkflow {
    private final AgentStore store;
    private final AgentPlanner planner;
    private final KnowledgeService knowledge;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), action -> {
                Thread thread = new Thread(action, "pettravel-agent-plan");
                thread.setDaemon(true);
                return thread;
            });

    AgentWorkflow(AgentStore store, AgentPlanner planner, KnowledgeService knowledge) {
        this.store = store;
        this.planner = planner;
        this.knowledge = knowledge;
    }

    View start(long user, String conversation, String key, String goal) {
        validate(goal);
        Run run = store.start(user, conversation, key, goal.strip());
        schedule(user, run, goal.strip(), null);
        return store.view(user, run.task().id());
    }

    View revise(long user, String id, int revision, String clarification, String petId) {
        validate(clarification);
        Run run = store.revise(user, id, revision);
        schedule(user, run, clarification.strip(), petId);
        return store.view(user, id);
    }

    private void schedule(long user, Run run, String text, String petId) {
        if (!run.acquired()) {
            return;
        }
        try {
            workers.execute(() -> plan(user, run.task(), text, petId));
        } catch (RejectedExecutionException busy) {
            store.finish(user, run.task(), State.FAILED, run.task().requirements(), "规划繁忙，可以稍后重试");
        }
    }

    void plan(long user, Task task, String text, String petId) {
        AgentSteps steps = new AgentSteps(store, user, task);
        Requirements requirements = task.requirements();
        try {
            var plan = planner.plan(user, text, requirements, petId, steps);
            requirements = plan.requirements();
            if (plan.candidates().isEmpty()) {
                store.finish(user, task, State.NEEDS_INPUT, requirements, plan.followUp());
                return;
            }
            List<KnowledgeAnswer.Source> sources = sources(requirements.knowledgeQuestion(), steps);
            steps.check();
            store.issue(user, task, requirements, requirements.petId(), plan.pet().getName(),
                    plan.candidates().get(0), sources);
        } catch (RuntimeException unavailable) {
            store.finish(user, task, State.FAILED, requirements, "规划未完成，可以重新规划");
        }
    }

    private List<KnowledgeAnswer.Source> sources(String question, AgentSteps steps) {
        if (question == null) {
            return List.of();
        }
        KnowledgeAnswer answer = steps.execute(AgentSteps.Tool.SEARCH_KNOWLEDGE, () -> knowledge.ask(question),
                result -> result.mode() == KnowledgeAnswer.Mode.ANSWERED ? "引用已通过检索白名单校验" : "未取得可引用的资料");
        if (answer.mode() != KnowledgeAnswer.Mode.ANSWERED) {
            return List.of();
        }
        // 治理文档只保存引用索引。原文与来源信息在每次打开引用时重新授权。
        return answer.sources().stream().map(source -> source.chunkId()
                .matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                ? new KnowledgeAnswer.Source(source.documentId(), source.chunkId(), source.chunkNumber(),
                "知识库引用", "", "", source.version(), source.updatedAt()) : source).toList();
    }

    private void validate(String text) {
        if (text == null || text.isBlank() || text.length() > 1200 || text.codePoints()
                .anyMatch(code -> Character.isISOControl(code) && code != '\n' && code != '\t')) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
    }
}
