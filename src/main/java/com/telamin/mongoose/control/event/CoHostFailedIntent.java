/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.control.event;

/** Co-hosted service agent group {@code name} ended its duty cycle on this group's thread: a fact the agent observed. */
public record CoHostFailedIntent(long requestId, String name, String reason) implements ControlInput {
}
