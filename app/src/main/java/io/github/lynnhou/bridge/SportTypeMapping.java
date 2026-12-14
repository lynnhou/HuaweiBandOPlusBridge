// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.lynnhou.bridge;

import java.util.List;

/**
 * 华为手环的运动类型 byte（17/08 totals tag 0x14）→ OPPO 健康 sportMode。
 *
 * <p>华为公开的运动类型编码（跑 / 走 / 骑行 / 游泳 / 徒步 / 跳绳这些稳定集合）；
 * OPPO 编码见 {@code HealthRecord.SPORT_MODES} 与 SportReportParser：1 健走、2 户外跑步、
 * 3 户外骑行、7 泳池游泳、10 室内跑步、19 室内健走、506 徒步、809 开放水域游泳、908 跳绳。</p>
 *
 * <p>OPPO 没有标准对应项（椭圆机 / 划船机 / 室内骑行 / 自由训练等）返回 null —— 如实不入表，
 * 不硬塞进一个不相干类型。</p>
 */
public final class SportTypeMapping {

    private SportTypeMapping() {}

    /** OPPO sportMode for a band sport type byte, or null when OPPO has no matching type. */
    public static Integer oppoMode(int huaweiType) {
        return switch (huaweiType) {
            case 1 -> 2;          // 户外跑步
            case 2 -> 10;         // 室内跑步
            case 3 -> 1;          // 户外健走
            case 4 -> 19;         // 室内健走
            case 5 -> 3;          // 户外骑行
            case 6 -> 7;          // 泳池游泳
            case 7 -> 809;        // 开放水域游泳
            case 8 -> 506;        // 徒步
            case 12 -> 908;       // 跳绳
            default -> null;       // OPPO 无标准对应项
        };
    }

    /** True when this type maps to an OPPO sport mode we can write. */
    public static boolean supported(int huaweiType) {
        return oppoMode(huaweiType) != null;
    }

    /** Human-readable band type name for logs. */
    public static String bandName(int huaweiType) {
        return switch (huaweiType) {
            case 1 -> "户外跑步";
            case 2 -> "室内跑步";
            case 3 -> "户外健走";
            case 4 -> "室内健走";
            case 5 -> "户外骑行";
            case 6 -> "泳池游泳";
            case 7 -> "开放水域游泳";
            case 8 -> "徒步";
            case 12 -> "跳绳";
            default -> "运动(" + huaweiType + ")";
        };
    }

    /** Convenience for call sites that only need the supported subset. */
    public static List<Integer> supportedModes() {
        return List.of(2, 10, 1, 19, 3, 7, 809, 506, 908);
    }
}
