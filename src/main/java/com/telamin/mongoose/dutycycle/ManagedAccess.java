// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dutycycle;

/** Authority for lifecycle transitions across the server, agent and connector packages. */
public final class ManagedAccess {
    static final ManagedAccess OWNER = new ManagedAccess();
    private ManagedAccess() {}
}
