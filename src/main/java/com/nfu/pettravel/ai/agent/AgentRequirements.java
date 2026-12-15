package com.nfu.pettravel.ai.agent;

import com.nfu.pettravel.entity.PetInfo;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.nfu.pettravel.ai.agent.AgentTypes.Requirements;

/** 将可验证的中文日期、预算与本人宠物标识收敛为工具参数。含糊信息留给用户补充。 */
final class AgentRequirements {
    private static final Pattern DATE = Pattern.compile("(?<!\\d)\\d{4}-\\d{2}-\\d{2}(?!\\d)");
    private static final Pattern TIME = Pattern.compile("(?<!\\d)(\\d{1,2}:\\d{2})\\s*(?:-|–|至|到|~)\\s*(\\d{1,2}:\\d{2})(?!\\d)");
    private static final Pattern BUDGET = Pattern.compile("预算\\s*[:：]?\\s*[¥￥]?\\s*(-?\\d{1,8}(?:\\.\\d{1,8})?)(?![\\d.])");
    private static final Pattern PET = Pattern.compile("(?i)(?:petId|宠物编号)\\s*[:：#]?\\s*(-?\\d+)");
    private static final Pattern REGION = Pattern.compile("(?:地区|目的地)\\s*[:：]\\s*([^\\s，。；,;]{1,40})");
    private static final Pattern PREFERENCE = Pattern.compile("(?:偏好|活动)\\s*[:：]\\s*([^\\n，。；,;]{1,80})");
    private static final Pattern KNOWLEDGE = Pattern.compile("(?:知识|出行问题)\\s*[:：]\\s*([^\\n]{1,200})");

    private static final Pattern RESTRICTION = Pattern.compile(
            "(?:(?:限制|硬性要求)\\s*[:：]|必须|严禁)\\s*([^\\n，。；,;]{1,120})");
    private static final Pattern BUDGET_LIMIT = Pattern.compile(
            "(?<![\\d.])(-?\\d{1,8}(?:\\.\\d{1,8})?)\\s*(?:元|块钱)\\s*(?:以内|以下|之内)");

    private AgentRequirements() {
    }

    static Requirements extract(String text, Requirements prior, String explicitPet, List<PetInfo> pets) {
        List<String> dates = DATE.matcher(text).results().limit(3).map(match -> match.group()).toList();
        LocalDate first = dates.isEmpty() ? prior == null ? null : prior.date() : date(dates.get(0));
        LocalDate last = dates.isEmpty() ? prior == null ? null : prior.endDate()
                : dates.size() == 1 ? first : date(dates.get(1));
        if (dates.size() > 2 || first == null || last == null
                || ChronoUnit.DAYS.between(first, last) < 0 || ChronoUnit.DAYS.between(first, last) > 6) {
            first = null;
            last = null;
        }
        Matcher times = TIME.matcher(text);
        LocalTime from = prior == null ? null : prior.from();
        LocalTime until = prior == null ? null : prior.until();
        if (times.find()) {
            try {
                from = LocalTime.parse(paddedTime(times.group(1)));
                until = LocalTime.parse(paddedTime(times.group(2)));
                if (!from.isBefore(until)) {
                    first = null;
                    last = null;
                }
            } catch (DateTimeException invalid) {
                first = null;
                last = null;
                from = null;
                until = null;
            }
        }
        String amount = match(BUDGET, text);
        if (amount == null) {
            amount = match(BUDGET_LIMIT, text);
        }
        BigDecimal budget = amount == null ? prior == null ? null : prior.budget() : new BigDecimal(amount);
        if (budget != null && (budget.signum() < 0 || budget.scale() > 2
                || budget.compareTo(BigDecimal.valueOf(1_000_000)) > 0)) {
            budget = null;
        }
        String id = explicitPet == null ? match(PET, text) : explicitPet;
        String pet = pet(text, prior, id, pets);
        return new Requirements(first, last, from, until, budget, pet,
                value(REGION, text, prior == null ? null : prior.region()),
                value(PREFERENCE, text, prior == null ? null : prior.preference()),
                value(KNOWLEDGE, text, prior == null ? null : prior.knowledgeQuestion()),
                value(RESTRICTION, text, prior == null ? null : prior.restriction()));
    }

    private static String pet(String text, Requirements prior, String id, List<PetInfo> pets) {
        if (id != null) {
            return pets.stream().map(pet -> pet.getId().toString()).anyMatch(id::equals) ? id : null;
        }
        List<PetInfo> matches = pets.stream().filter(pet -> pet.getName() != null && !pet.getName().isBlank()
                && text.contains(pet.getName())).limit(2).toList();
        if (matches.size() == 1) {
            return matches.get(0).getId().toString();
        }
        if (matches.isEmpty() && prior != null && pets.stream()
                .anyMatch(pet -> pet.getId().toString().equals(prior.petId()))) {
            return prior.petId();
        }
        return null;
    }

    private static String paddedTime(String time) {
        return time.length() == 4 ? "0" + time : time;
    }

    private static LocalDate date(String text) {
        try {
            LocalDate date = LocalDate.parse(text);
            return date.getYear() >= 1001 && date.getYear() < 9999 ? date : null;
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static String match(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String value(Pattern pattern, String text, String prior) {
        String current = match(pattern, text);
        return current == null ? prior : current.strip();
    }
}
