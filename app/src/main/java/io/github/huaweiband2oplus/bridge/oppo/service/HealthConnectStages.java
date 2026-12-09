// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.service;

import android.health.connect.datatypes.SleepSessionRecord;

final class HealthConnectStages {
    private HealthConnectStages() { }

    static int stageType(int stage) {
        return switch (stage) {
            case 2 -> SleepSessionRecord.StageType.STAGE_TYPE_SLEEPING_DEEP;
            case 3 -> SleepSessionRecord.StageType.STAGE_TYPE_SLEEPING_LIGHT;
            case 4 -> SleepSessionRecord.StageType.STAGE_TYPE_SLEEPING_REM;
            case 5 -> SleepSessionRecord.StageType.STAGE_TYPE_AWAKE;
            case 6 -> SleepSessionRecord.StageType.STAGE_TYPE_SLEEPING;
            default -> SleepSessionRecord.StageType.STAGE_TYPE_UNKNOWN;
        };
    }
}
