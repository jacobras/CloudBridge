package nl.jacobras.cloudbridge.util

import nl.jacobras.cloudbridge.CloudBridgeException

/**
 * Whether this is a fatal error (such as `java.lang.OutOfMemoryError`) that should be rethrown
 * as-is instead of being wrapped in a [CloudBridgeException].
 *
 * Only true for `java.lang.Error` on the JVM. On other platforms, `kotlin.Error` is also used for
 * regular failures (like Ktor's failed fetch on web), so nothing is considered fatal there.
 */
internal expect fun Throwable.isFatal(): Boolean