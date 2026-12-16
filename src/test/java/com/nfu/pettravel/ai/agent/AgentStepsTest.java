package com.nfu.pettravel.ai.agent;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static com.nfu.pettravel.ai.agent.AgentTypes.*;
import static com.nfu.pettravel.ai.agent.AgentSteps.Tool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentStepsTest {
    @Test
    void limitsStepsAndPreventsRepeatedToolsBeforeTheyExecute() {
        var store = mock(AgentStore.class);
        var task = new Task("task", "conversation", "trip", 1, State.PLANNING, null, null, Instant.MAX);
        when(store.record(eq(7L), eq(task), any(Step.class))).thenReturn(true);
        var steps = new AgentSteps(store, 7, task);
        AtomicInteger count = new AtomicInteger();
        for (Tool tool : Tool.values()) {
            steps.execute(tool, count::incrementAndGet, String::valueOf);
        }
        assertThat(count).hasValue(AgentSteps.MAX_STEPS);
        assertThatThrownBy(() -> steps.execute(Tool.GET_MY_PET_INFO, count::incrementAndGet, String::valueOf))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count).hasValue(AgentSteps.MAX_STEPS);
    }

    @Test
    void interruptedWorkStopsBeforeExecutingBusinessTools() {
        var steps = new AgentSteps(mock(AgentStore.class), 7, null);
        AtomicInteger count = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> steps.execute(Tool.GET_MY_PET_INFO, count::incrementAndGet, String::valueOf))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(count).hasValue(0);
        } finally {
            Thread.interrupted();
        }
    }
}
