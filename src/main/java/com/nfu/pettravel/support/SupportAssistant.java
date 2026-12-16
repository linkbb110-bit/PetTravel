package com.nfu.pettravel.support;

import com.nfu.pettravel.ai.AiToolRecommendationService.ToolProgress;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.payment.PaymentService;
import com.nfu.pettravel.payment.RefundService;
import com.nfu.pettravel.service.AppointmentOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 售后工具从已验证的用户读取本人订单。不把交易记录放入模型工具参数或 Prompt。 */
@Component
public class SupportAssistant {
    private static final Logger LOG = LoggerFactory.getLogger(SupportAssistant.class);
    private static final Pattern ORDER = Pattern.compile("(?:订单\\s*(?:号|编号|ID)?|#)\\s*[：:#]?\\s*([1-9]\\d{0,18})(?!\\d)");
    private static final DateTimeFormatter TRAVEL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));
    public static final String RULES = "待支付订单可从「我的订单」取消。已支付订单可按订单页面提供的入口申请退款，"
            + "审核与到账状态以退款记录为准。订单状态、活动时间与履约情况会影响可用操作。";

    private final AppointmentOrderService orders;
    private final PaymentService payments;
    private final RefundService refunds;
    private final JdbcTemplate jdbc;

    public SupportAssistant(AppointmentOrderService orders, PaymentService payments, RefundService refunds,
                            JdbcTemplate jdbc) {
        this.orders = orders;
        this.payments = payments;
        this.refunds = refunds;
        this.jdbc = jdbc;
    }

    public Optional<String> answer(long owner, String question, Consumer<ToolProgress> progress) {
        if (question.matches(".*(?:人工客服|开工单|提交工单|联系客服).*")) {
            return Optional.of("可打开「帮助与客服」提交人工客服工单，处理结果会显示在同一页面。");
        }
        if (question.matches(".*(?:取消|退款).{0,8}(?:规则|政策|条件|怎么|流程).*")
                || question.matches(".*(?:怎么|如何).{0,8}(?:取消|退款).*")) {
            return Optional.of(RULES);
        }
        if (!question.matches(".*(?:订单|支付状态|付款状态|退款进度|退款状态|出行安排).*")) {
            return Optional.empty();
        }
        String tool = question.contains("退款") ? "refundStatus" : question.matches(".*(?:支付|付款).*")
                ? "paymentStatus" : "ownedOrder";
        progress.accept(new ToolProgress(tool, "STARTED"));
        String outcome = "ERROR";
        try {
            var matcher = ORDER.matcher(question);
            if (!matcher.find()) {
                String latest = orders.listOwnedOrders(owner, null).stream().limit(5)
                        .map(order -> "#" + order.getId() + " " + orderState(order)).collect(Collectors.joining("\n"));
                outcome = latest.isEmpty() ? "NO_RESULT" : "FOUND";
                return Optional.of(latest.isEmpty() ? "没有查到你的订单。"
                        : "你的近期订单如下。请提供订单编号，例如「查询订单 " + latest.split(" ")[0] + "」。\n" + latest);
            }
            long id;
            try {
                id = Long.parseLong(matcher.group(1));
            } catch (NumberFormatException invalid) {
                outcome = "NO_RESULT";
                return Optional.of("没有查到这笔订单，请核对本人订单编号。");
            }
            AppointmentOrder order = orders.lambdaQuery().eq(AppointmentOrder::getId, id)
                    .eq(AppointmentOrder::getUserId, owner).eq(AppointmentOrder::getIsDeleted, 0).one();
            if (order == null) {
                outcome = "NO_RESULT";
                return Optional.of("没有查到这笔订单，请核对本人订单编号。");
            }
            String reply = switch (tool) {
                case "refundStatus" -> refunds.listOwned(owner, id).stream().findFirst()
                        .map(row -> "退款状态 " + refundState(row.status().name())).orElse("没有查到退款申请。");
                case "paymentStatus" -> payments.listOwned(owner, id).stream().findFirst()
                        .map(row -> "支付状态 " + paymentState(row.status().name())).orElseGet(() -> "订单状态 " + orderState(order));
                default -> "订单状态 " + orderState(order) + (order.getSessionStartsAt() == null ? ""
                        : "\n出行时间（北京时间） " + TRAVEL_TIME.format(order.getSessionStartsAt().toInstant(ZoneOffset.UTC))
                        + " 至 " + TRAVEL_TIME.format(order.getSessionEndsAt().toInstant(ZoneOffset.UTC)));
            };
            outcome = "FOUND";
            return Optional.of("订单 #" + id + "\n" + reply);
        } catch (BusinessException rejected) {
            if (rejected.getErrorCode() != ErrorCode.ORDER_NOT_FOUND) {
                throw rejected;
            }
            outcome = "NO_RESULT";
            return Optional.of("没有查到这笔订单，请核对本人订单编号。");
        } finally {
            audit(owner, tool, outcome);
            progress.accept(new ToolProgress(tool, outcome.equals("ERROR") ? "FAILED" : "FINISHED"));
        }
    }

    private void audit(long owner, String tool, String outcome) {
        try {
            jdbc.update("INSERT INTO support_tool_audit(user_id,tool,outcome,created_at) VALUES (?,?,?,UTC_TIMESTAMP(6))",
                    owner, tool, outcome);
        } catch (RuntimeException unavailable) {
            LOG.warn("客服工具审计写入失败，工具 {}，结果 {}", tool, outcome);
        }
    }

    private static String orderState(AppointmentOrder order) {
        return switch (order.getOrderStatus()) {
            case WAIT_PAY -> "待支付";
            case PAID -> "已支付";
            case COMPLETED -> "已履约";
            case CANCELLED -> "已取消";
        };
    }

    private static String refundState(String status) {
        return switch (status) {
            case "REQUESTED" -> "待审核";
            case "REJECTED" -> "审核未通过";
            case "SUCCEEDED" -> "退款成功";
            case "FAILED" -> "退款失败，等待平台处理";
            default -> "退款处理中";
        };
    }

    private static String paymentState(String status) {
        return switch (status) {
            case "SUCCEEDED" -> "已支付";
            case "FAILED" -> "支付失败";
            case "CLOSED" -> "已关闭";
            default -> "待确认";
        };
    }
}
