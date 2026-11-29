package dev.lumenara.tv

private val s9ChannelWhitespace = Regex("\\s+")

/** Same two-word fallback, without compiling a regex or splitting the whole title per card. */
internal fun s9ChannelFallbackTitle(title: String): String =
    s9ChannelWhitespace.splitToSequence(title.trim()).take(2).joinToString(" ")
