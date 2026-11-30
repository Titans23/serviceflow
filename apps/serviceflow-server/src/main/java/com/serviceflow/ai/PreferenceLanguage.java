package com.serviceflow.ai;

import com.serviceflow.agent.Intent;
import com.serviceflow.ai.AiGateway.ProductOperation;
import com.serviceflow.ai.AiGateway.ProductRouting;
import com.serviceflow.model.PreferenceModels.Edit;
import com.serviceflow.model.PreferenceModels.Kind;
import com.serviceflow.model.PreferenceModels.Recommendation;
import com.serviceflow.model.PreferenceModels.Screen;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** 长期写入需要本轮的第一人称表述或明确的今后推荐指令。 */
public final class PreferenceLanguage {
    private static final Pattern EXPLICIT = Pattern.compile(
            "^(?:请|请帮我)?(?:记住我的|忘记我的|删除我的|清除我的|我(?:的长期偏好|偏好|一直喜欢|平时喜欢|通常喜欢)" + "|(?:以后|今后)(?:请)?(?:优先)?(?:给我)?推荐)");
    private static final Pattern SET = Pattern.compile("^请?记住我的(品牌|品类|屏幕)偏好(?:是|为)\\s*(.{1,120})$");
    private static final Pattern FORGET = Pattern.compile("^(?:请)?(?:忘记|删除|清除)我的(品牌|品类|屏幕)偏好$");
    private static final Pattern SCREEN = Pattern.compile("^(?:以后|今后)(?:请)?(?:优先)?(?:给我)?推荐([大小])屏(?:手机|电脑|商品)?$");
    private static final Pattern RECOMMEND = Pattern.compile("^(?:请|帮我|给我)?推荐(?:几款|一款)?(手机|电脑|笔记本|耳机|商品)?$");

    private PreferenceLanguage() {}

    static boolean explicit(String query, String evidence) {
        return evidence != null
                && !evidence.isBlank()
                && evidence.length() <= 240
                && query.contains(evidence)
                && EXPLICIT.matcher(query.strip()).find()
                && EXPLICIT.matcher(evidence.strip()).find();
    }

    static boolean forgets(String evidence) {
        return evidence.strip().replaceFirst("^请", "").matches("(?s)^(?:忘记|删除|清除)我的.*");
    }

    public static Optional<ProductRouting> fallback(String query) {
        String text = query.strip().replaceFirst("[。！？?!]+$", "");
        var set = SET.matcher(text);
        if (set.matches()) {
            Kind kind = kind(set.group(1));
            String value = set.group(2);
            if (kind == Kind.SCREEN) {
                if ("小屏".equals(value)) value = Screen.SMALL.name();
                else if ("大屏".equals(value)) value = Screen.LARGE.name();
            }
            if (kind == Kind.CATEGORY && category(value) != null) value = category(value);
            return Optional.of(edit(kind, value));
        }
        var forget = FORGET.matcher(text);
        if (forget.matches()) return Optional.of(edit(kind(forget.group(1)), null));
        var screen = SCREEN.matcher(text);
        if (screen.matches()) {
            return Optional.of(
                    edit(Kind.SCREEN, "小".equals(screen.group(1)) ? Screen.SMALL.name() : Screen.LARGE.name()));
        }
        var recommend = RECOMMEND.matcher(text);
        if (!recommend.matches()) return Optional.empty();
        return Optional.of(new ProductRouting(
                Intent.PRODUCT_QUERY,
                ProductOperation.RECOMMEND,
                List.of(),
                null,
                List.of(),
                new Recommendation(null, category(recommend.group(1)), null, null, false)));
    }

    private static ProductRouting edit(Kind kind, String value) {
        return new ProductRouting(
                Intent.PRODUCT_QUERY,
                ProductOperation.PREFERENCE,
                List.of(),
                null,
                List.of(new Edit(kind, value)),
                null);
    }

    private static Kind kind(String label) {
        return switch (label) {
            case "品牌" -> Kind.BRAND;
            case "品类" -> Kind.CATEGORY;
            default -> Kind.SCREEN;
        };
    }

    private static String category(String label) {
        if (label == null) return null;
        return switch (label) {
            case "手机" -> "phone";
            case "电脑", "笔记本" -> "laptop";
            case "耳机" -> "headphone";
            default -> null;
        };
    }
}
