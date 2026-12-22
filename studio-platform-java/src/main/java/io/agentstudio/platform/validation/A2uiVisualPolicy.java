package io.agentstudio.platform.validation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

/** Shared instructions and bounds for the optional, renderer-owned Studio visual region. */
public final class A2uiVisualPolicy {
    public static final String INSTRUCTIONS = """
            优先把视觉类型写入 createSurface.metadata.extensions.studioCard.visual。按用途选 delivery 配送、receipt 账单或退款凭证、trend 时间趋势、bars 分组对比、spotlight 重点事项、calendar 日程邀约、ticket 入场或优惠券、profile 联系人、progress 流程进度、notice 通知或告警。用户要求简洁、关闭视觉区或不适合突出单一信息时用 plain。
            视觉区由客户端绘制。只提供结构化数据，不提供插画文件、图片地址、HTML、SVG、样式或脚本。visual 不是组件，主体只能使用当前白名单内的 Basic 组件。保留必要的业务字段、表单和操作，避免照抄视觉区中的大段信息。
            可在根路径的 updateDataModel.value.studioVisual 中放入一个对象。label 为短标题（最多 24 字），value 为重点数值或短文案（最多 40 字），detail 为补充说明（最多 60 字）。缺失字段省略。没有步骤或图表的卡头仅用这三项，plain 省略视觉数据。
            delivery 和 progress 可另加 steps（2 至 5 个步骤名，每项最多 8 字）和 activeStep（从 0 开始的当前步骤下标）。
            trend 和 bars 可另加 series（2 至 32 个按原顺序排列的有限数值）和 captions（与 series 一一对应的标签，每项最多 16 字）。
            进度和趋势只取自已提供的数据，不得编造步骤、状态、时间或曲线。无依据时省略相应字段，不能把单个数值扩成趋势。
            """.strip();

    private static final Set<String> FIELDS = Set.of(
            "label", "value", "detail", "steps", "activeStep", "series", "captions");
    private static final String INVALID = "INVALID_A2UI_DESIGN";

    private A2uiVisualPolicy() {}

    public static void validate(String visual, JsonNode data, boolean generated) {
        // Without a visual declaration this key may be ordinary business data on an old card.
        if (visual == null || data.isMissingNode()) return;
        if (!data.isObject()) throw fail(400, INVALID);
        var keys = data.fieldNames();
        while (keys.hasNext()) {
            if (!FIELDS.contains(keys.next())) throw fail(400, INVALID);
        }
        if (data.has("label")) shortText(data.get("label"), 24);
        if (data.has("value") && !finite(data.get("value"))) shortText(data.get("value"), 40);
        if (data.has("detail")) shortText(data.get("detail"), 60);

        // Manual visual switches may retain a previous design's data for later reuse.
        if (data.has("steps") || data.has("activeStep")) {
            var steps = data.path("steps");
            if ((generated && !Set.of("delivery", "progress").contains(visual)) || !steps.isArray()
                    || steps.size() < 2 || steps.size() > 5) throw fail(400, INVALID);
            for (var step : steps) shortText(step, 8);
            var active = data.path("activeStep");
            if (data.has("activeStep") && (!active.isIntegralNumber() || !active.canConvertToInt()
                    || active.intValue() < 0 || active.intValue() >= steps.size()))
                throw fail(400, INVALID);
        }
        if (data.has("series") || data.has("captions")) {
            var series = data.path("series");
            if ((generated && !Set.of("trend", "bars").contains(visual)) || !series.isArray()
                    || series.size() < 2 || series.size() > 32) throw fail(400, INVALID);
            for (var value : series) if (!finite(value)) throw fail(400, INVALID);
            var captions = data.path("captions");
            if (data.has("captions") && (!captions.isArray() || captions.size() != series.size()))
                throw fail(400, INVALID);
            for (var caption : captions) shortText(caption, 16);
        }
    }

    private static boolean finite(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.doubleValue());
    }

    private static void shortText(JsonNode value, int limit) {
        String text = value.textValue();
        if (text == null || text.codePointCount(0, text.length()) > limit) throw fail(400, INVALID);
    }
}
