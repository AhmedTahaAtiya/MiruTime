package dev.mirutime.glossary

internal expect class GlossaryCacheLock() {
    fun <T> withLock(block: () -> T): T
}
