package com.nfu.pettravel.ai.assistant;

import com.nfu.pettravel.ai.AiToolRecommendationService;
import com.nfu.pettravel.ai.RouteRecommendationRequest;
import com.nfu.pettravel.ai.RouteRecommendationResponse;
import com.nfu.pettravel.ai.knowledge.KnowledgeAnswer;
import com.nfu.pettravel.ai.knowledge.KnowledgeService;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.PetInfo;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.PetInfoService;
import com.nfu.pettravel.support.SupportAssistant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
class AssistantSkills {
    private static final ZoneId TRIP_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Pattern ROUTES = Pattern.compile("场次|可约|推荐路线|路线推荐|筛选路线|查询路线|找.{0,8}(路线|活动)|哪里.{0,6}(出游|出行)");
    private static final Pattern PET = Pattern.compile("宠物.{0,8}(档案|资料)|(?:我的|这只).{0,8}(疫苗|年龄|品种)|疫苗.{0,6}(状态|情况)");
    private static final Pattern KNOWLEDGE = Pattern.compile("准备|装备|用品|清单|安全|运输箱|身份牌|乘车|坐车|剂量|用药|入园政策");
    private static final Pattern AMOUNT = Pattern.compile(
            "(?:预算|不超过|最多)\\s*[：:=]?\\s*(-?\\d+(?:\\.\\d+)?)|(-?\\d+(?:\\.\\d+)?)\\s*元");
    private static final Pattern DATE = Pattern.compile("(?<!\\d)\\d{4}-\\d{2}-\\d{2}(?!\\d)|今天|明天|后天");
    private static final Pattern PET_ID = Pattern.compile("宠物\\s*(?:ID|编号)\\s*[：:=]?\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSACTION = Pattern.compile("(替我|帮我|直接|自动|请给我).{0,8}(下单|扣库存|支付|退款|修改用户)");
    private static final BigDecimal MAX_BUDGET = new BigDecimal("1000000");

    private final AiToolRecommendationService tools;
    private final KnowledgeService knowledge;
    private final PetInfoService pets;
    private SupportAssistant support;

    @Autowired
    void configureSupport(SupportAssistant support) {
        this.support = support;
    }

    AssistantSkills(AiToolRecommendationService tools, KnowledgeService knowledge, PetInfoService pets) {
        this.tools = tools;
        this.knowledge = knowledge;
        this.pets = pets;
    }

    Optional<Answer> answer(long owner, String question, List<AssistantMemory.Exchange> history,
                            Consumer<AiToolRecommendationService.ToolProgress> progress) {
        boolean inquiry = question.matches("(?s).*(?:查询|查看|核对|状态|进度|规则|如何|怎么).*");
        if (!inquiry && TRANSACTION.matcher(question).find()) {
            return Optional.of(Answer.text("我可以查询信息。下单、支付或退款请在对应业务页面由你确认。"));
        }
        if (support != null) {
            Optional<String> reply = support.answer(owner, question, progress);
            if (reply.isPresent()) {
                return reply.map(Answer::text);
            }
        }
        Intent intent = intent(question);
        if (intent == Intent.CHAT && followsUp(question)) {
            for (int index = history.size() - 1; index >= 0; index--) {
                String prior = history.get(index).user();
                intent = intent(prior);
                if (intent != Intent.CHAT || !followsUp(prior)) {
                    break;
                }
            }
        }
        return switch (intent) {
            case ROUTES -> Optional.of(routes(owner, question, history, progress));
            case PET -> Optional.of(pet(owner, question, progress));
            case KNOWLEDGE -> Optional.of(knowledge(question, progress));
            case CHAT -> Optional.empty();
        };
    }

    private Answer routes(long owner, String question, List<AssistantMemory.Exchange> previous,
                          Consumer<AiToolRecommendationService.ToolProgress> progress) {
        BigDecimal budget;
        LocalDate date;
        try {
            String budgetText = newest(question, previous, AMOUNT);
            if (budgetText == null) {
                return Answer.text("请补充预算（元）。也可以说出宠物名字和出发日期，例如 2027-01-16。");
            }
            budget = new BigDecimal(budgetText);
            if (budget.signum() < 0 || budget.compareTo(MAX_BUDGET) > 0 || budget.scale() > 2) {
                return Answer.text("请提供 0 到 100 万元之间、最多两位小数的预算。");
            }
            date = date(newest(question, previous, DATE));
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            return Answer.text("请用有效的日期（YYYY-MM-DD）和数字预算。");
        }
        if (date == null && question.matches(".*(?:周[一二三四五六日天末]|下周|下个月).*")) {
            return Answer.text("请补充具体出发日期（YYYY-MM-DD），以便查询当天场次。");
        }
        String petId = newest(question, previous, PET_ID);
        String reference = previous.isEmpty() ? question : question + "\n" + previous.get(previous.size() - 1).user();
        Optional<PetInfo> selected = select(owner, reference, petId);
        if (selected.isEmpty()) {
            return Answer.text("请提供本人宠物档案中的名字或有效编号。");
        }
        String requirements = question.substring(0, question.offsetByCodePoints(0,
                Math.min(500, question.codePointCount(0, question.length()))));
        try {
            var result = tools.recommend(owner, new RouteRecommendationRequest(
                    budget, selected.get().getId(), requirements, date), progress);
            String headline = switch (result.mode()) {
                case MODEL -> "这是符合条件的场次或路线，价格与余量以预约时的信息为准。";
                case RULE_FALLBACK -> "以下是按预算和可用性筛选的结果，价格与余量以预约时的信息为准。";
                case NO_CANDIDATES -> "目前没有符合条件的场次或路线。可以换日期或调整预算。";
            };
            return new Answer(headline, result.routes(), List.of());
        } catch (BusinessException denied) {
            if (denied.getErrorCode() == ErrorCode.PET_NOT_ELIGIBLE) {
                return Answer.text("该宠物的疫苗资格暂不满足预约条件。");
            }
            if (denied.getErrorCode() == ErrorCode.PET_NOT_FOUND) {
                return Answer.text("请提供本人宠物档案中的名字或有效编号。");
            }
            throw denied;
        }
    }

    private Answer pet(long owner, String question, Consumer<AiToolRecommendationService.ToolProgress> progress) {
        progress.accept(new AiToolRecommendationService.ToolProgress("getMyPetInfo", "STARTED"));
        try {
            return select(owner, question, find(PET_ID, question)).map(pet ->
                    Answer.text("宠物：" + pet.getName() + "\n品种：" + pet.getBreed() + "\n年龄：" + pet.getAge()
                            + " 个月\n疫苗状态：" + (pet.getVaccineStatus() != null && pet.getVaccineStatus().isEligible()
                            ? "已完成" : "未完成"))).orElseGet(() -> Answer.text("请提供本人宠物档案中的名字或有效编号。"));
        } finally {
            progress.accept(new AiToolRecommendationService.ToolProgress("getMyPetInfo", "FINISHED"));
        }
    }

    private Answer knowledge(String question, Consumer<AiToolRecommendationService.ToolProgress> progress) {
        if (question.length() > 500) {
            return Answer.text("请把知识问题缩短至 500 字以内。");
        }
        progress.accept(new AiToolRecommendationService.ToolProgress("knowledgeSearch", "STARTED"));
        try {
            KnowledgeAnswer result = knowledge.ask(question);
            return switch (result.mode()) {
                case ANSWERED -> durableKnowledgeAnswer(result);
                case INSUFFICIENT_KNOWLEDGE -> Answer.text("知识库缺少能够支持这个问题的资料。");
                default -> Answer.text("知识问答暂不可用，请稍后再试。");
            };
        } finally {
            progress.accept(new AiToolRecommendationService.ToolProgress("knowledgeSearch", "FINISHED"));
        }
    }

    private static Answer durableKnowledgeAnswer(KnowledgeAnswer result) {
        if (result.sources().stream().noneMatch(source -> source.chunkId()
                .matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))) {
            return new Answer(result.answer(), List.of(), result.sources());
        }
        // 历史只保存受治理知识的引用索引。原文、标题和来源由访问时的权限重新校验。
        var references = result.sources().stream().map(source -> new KnowledgeAnswer.Source(
                source.documentId(), source.chunkId(), source.chunkNumber(), "知识库引用", "", "",
                source.version(), source.updatedAt())).toList();
        return new Answer("知识库找到相关资料。可打开引用查看本次匹配的原文。", List.of(), references);
    }

    private Optional<PetInfo> select(long owner, String text, String petId) {
        List<PetInfo> owned = pets.listForUser(owner);
        if (petId != null) {
            return owned.stream().filter(pet -> pet.getId().toString().equals(petId)).findFirst();
        }
        List<PetInfo> matched = owned.stream().filter(pet -> text.contains(pet.getName())).limit(2).toList();
        if (matched.size() == 1) {
            return Optional.of(matched.get(0));
        }
        return owned.size() == 1 ? Optional.of(owned.get(0)) : Optional.empty();
    }

    private static boolean followsUp(String text) {
        return AMOUNT.matcher(text).find() || DATE.matcher(text).find() || PET_ID.matcher(text).find();
    }

    private static Intent intent(String text) {
        if (ROUTES.matcher(text).find()) {
            return Intent.ROUTES;
        }
        if (PET.matcher(text).find()) {
            return Intent.PET;
        }
        return KNOWLEDGE.matcher(text).find() ? Intent.KNOWLEDGE : Intent.CHAT;
    }

    private static String newest(String question, List<AssistantMemory.Exchange> previous, Pattern pattern) {
        String current = find(pattern, question);
        if (current != null) {
            return current;
        }
        for (int index = previous.size() - 1; index >= 0; index--) {
            String prior = previous.get(index).user();
            Intent scope = intent(prior);
            if (scope == Intent.KNOWLEDGE || scope == Intent.PET) {
                break;
            }
            if (scope == Intent.ROUTES || followsUp(prior)) {
                String value = find(pattern, prior);
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    private static String find(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        for (int group = 1; group <= matcher.groupCount(); group++) {
            if (matcher.group(group) != null) {
                return matcher.group(group);
            }
        }
        return matcher.group();
    }

    private static LocalDate date(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "今天" -> LocalDate.now(TRIP_ZONE);
            case "明天" -> LocalDate.now(TRIP_ZONE).plusDays(1);
            case "后天" -> LocalDate.now(TRIP_ZONE).plusDays(2);
            default -> LocalDate.parse(value);
        };
    }

    private enum Intent { ROUTES, PET, KNOWLEDGE, CHAT }

    record Answer(String text, List<RouteRecommendationResponse.Route> routes, List<KnowledgeAnswer.Source> sources) {
        static Answer text(String text) {
            return new Answer(text, List.of(), List.of());
        }
    }
}
