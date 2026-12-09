// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.voice;

/** Executes a locally recognised watch command and returns the text shown on the band. */
@FunctionalInterface
public interface WatchCommandExecutor {
    String execute(WatchCommand command) throws Exception;
}
