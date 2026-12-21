/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.control.event;

/**
 * Run service agent group {@code name} on this group's thread (ThreadConfig.coHostProcessorGroup).
 *
 * @param boot     applied in the group's boot drain: a failed start may fail the boot
 * @param failFast the group's boot policy: a failed boot start fails the group's start
 */
public record CoHostIntent(long requestId, String name, boolean boot, boolean failFast) implements ControlInput {
}
