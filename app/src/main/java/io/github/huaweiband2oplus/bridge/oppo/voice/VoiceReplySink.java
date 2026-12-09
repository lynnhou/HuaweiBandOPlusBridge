// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.voice;

/** Delivers one encoded AIVS instruction through the existing live SPP session. */
@FunctionalInterface
public interface VoiceReplySink {
    boolean send(byte[] instruction);

    /** Plaintext AIVS payload budget for the current transport, or zero when it is unknown. */
    default int payloadLimit() {
        return 0;
    }
}
