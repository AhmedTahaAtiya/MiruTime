package dev.mirutime.glossary

internal actual class GlossaryCacheLock {
    actual fun <T> withLock(block: () -> T): T = synchronized(this) { block() }
}
