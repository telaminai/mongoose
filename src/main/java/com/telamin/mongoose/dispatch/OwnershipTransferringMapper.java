// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import java.util.function.Function;

/**
 * Explicit opt-in for a mapper that rewraps the same pooled borrow. Only a
 * result sharing the input tracker inherits its reference. The mapper must
 * neither retain nor release it. Independent results keep their own lifetime.
 */
@FunctionalInterface
public interface OwnershipTransferringMapper<T, R> extends Function<T, R> {
}
