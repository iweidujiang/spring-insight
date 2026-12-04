package io.github.iweidujiang.springinsight.server.storage;

import java.util.List;
import java.util.Locale;

/**
 * 可一键套用的存储档位。
 *
 * @author 苏渡苇
 * @since 2026-12-04
 */
public final class StorageTiers {

    public static final String SMALL = "small";
    public static final String MEDIUM = "medium";

    /**
     * @param id                    small / medium
     * @param title                 展示名
     * @param detail                会删什么、适合谁
     * @param maxSpans              条数上限
     * @param snapshotQueryMaxSpans 全量查询预算
     * @param maxAgeHours           只保留最近多少小时
     */
    public record Spec(
            String id,
            String title,
            String detail,
            int maxSpans,
            int snapshotQueryMaxSpans,
            int maxAgeHours
    ) {
    }

    private static final Spec SMALL_SPEC = new Spec(
            SMALL,
            "小型",
            "适合本机演示。最多 5,000 条，只保留近 24 小时；超出的旧数据会马上删掉。",
            5_000,
            2_000,
            24);
    private static final Spec MEDIUM_SPEC = new Spec(
            MEDIUM,
            "中型",
            "适合小团队日常。最多 50,000 条，只保留近 72 小时；超出的旧数据会马上删掉。",
            50_000,
            20_000,
            72);

    private StorageTiers() {
    }

    /**
     * @return 可选档位
     */
    public static List<Spec> all() {
        return List.of(SMALL_SPEC, MEDIUM_SPEC);
    }

    /**
     * @param id 档位 id
     * @return 规格；无法识别时 null
     */
    public static Spec find(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        for (Spec spec : all()) {
            if (spec.id().equals(normalized)) {
                return spec;
            }
        }
        return null;
    }
}
