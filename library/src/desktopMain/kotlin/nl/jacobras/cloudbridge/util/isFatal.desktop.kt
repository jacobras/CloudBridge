package nl.jacobras.cloudbridge.util

internal actual fun Throwable.isFatal(): Boolean = this is java.lang.Error