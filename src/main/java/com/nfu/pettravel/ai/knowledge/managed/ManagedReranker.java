package com.nfu.pettravel.ai.knowledge.managed;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 可选重排只对本轮已授权候选计分，返回结果不能新增分块。 */
public interface ManagedReranker {
    Map<UUID, Double> score(String question, List<ManagedRetrieval.Hit> candidates);
}
