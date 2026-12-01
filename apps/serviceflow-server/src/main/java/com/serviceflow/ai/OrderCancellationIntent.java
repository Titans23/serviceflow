package com.serviceflow.ai;

import java.util.regex.Pattern;

/** Conservative gate for showing an action card, including deterministic order-number lookups. */
public final class OrderCancellationIntent {
    private static final String NUMBERED_ORDER = "(?:订单(?:号)?[:：]?)?SF\\d{12,}(?:的?订单)?";
    private static final String LAST_VIEWED_ORDER = "(?:刚(?:才|刚)?查(?:过|到)?的|刚才的?)[这那](?:一)?(?:笔|单)(?:订单)?";
    private static final String TARGET = "(?:" + NUMBERED_ORDER + "|" + LAST_VIEWED_ORDER + ")";
    private static final Pattern DIRECT_REQUEST = Pattern.compile(
            "(?:请(?:你|帮我)?|麻烦(?:你)?(?:帮我)?|帮我|我想|我要|那就)?"
                    + "(?:把" + TARGET + "取消(?:一下|掉)?|取消(?:一下)?" + TARGET + "|" + TARGET
                    + "[，,](?:给我|帮我|请(?:帮我)?|麻烦(?:你)?(?:帮我)?)取消(?:一下|掉)?)"
                    + "(?:吧)?(?:[，,]?(?:谢谢(?:你)?|麻烦了))?[。！!]*",
            Pattern.CASE_INSENSITIVE);

    private OrderCancellationIntent() {}

    public static boolean directOrderRequest(String message) {
        return DIRECT_REQUEST.matcher(message.replaceAll("\\s+", "")).matches();
    }

    public static boolean readOnly(String message) {
        String text = message.replaceAll("\\s+", "");
        return text.matches(".*(?:不|别|不要|不用|不想|不需要|无需|暂不|先不)(?:再|先|帮我|给我|替我)?取消.*")
                || text.matches(".*(?:别|不要|不用|不想|先不)(?:再)?把[^，,。；;！？!?]*取消.*")
                || text.matches(
                        ".*(?:查询|查看|查一下|只查|查物流|查状态|进度|状态|结果|工单|是否|有没有|能否|能不能|可不可以|怎么|如何|为什么|如果|假如|取消了吗|取消了没|取消成功|取消失败).*")
                || text.matches(".*(?:吗|么|[？?]).*");
    }

    public static boolean requested(String message) {
        if (readOnly(message)) return false;
        String text = message.replaceAll("\\s+", "").replaceFirst("[。！!]+$", "");
        if (directOrderRequest(text)) return true;
        if (text.matches("^(?:我|你|客服)?(?:之前|上次|刚才).+")) return false;
        return text.matches("^(?:请|麻烦|麻烦你|麻烦帮我|帮我|请帮我|我想|我要|我希望|现在|给我|那就)?" + "取消(?!了|过|的|后|记录|流程|政策|规则|完成|原因).*")
                || text.matches("(?i).*(?:帮我取消|请取消|不要了|不想要了)(?:订单)?(?:SF\\d{12,})?$")
                || text.matches("(?i)^(?:订单)?SF\\d{12,}取消$");
    }
}
