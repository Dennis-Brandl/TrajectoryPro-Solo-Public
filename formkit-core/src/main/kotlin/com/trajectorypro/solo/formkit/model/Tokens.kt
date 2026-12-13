package com.trajectorypro.solo.formkit.model

// Design-token and value types of the form document (reference types.ts).

enum class SpaceToken(val key: String) {
    NONE("none"), XS("xs"), SM("sm"), MD("md"), LG("lg"), XL("xl");

    companion object {
        fun fromKey(key: String?): SpaceToken? = entries.firstOrNull { it.key == key }
    }
}

enum class TypeToken(val key: String) {
    XS("xs"), SM("sm"), MD("md"), LG("lg"), XL("xl"), XL2("2xl"), XL3("3xl");

    companion object {
        fun fromKey(key: String?): TypeToken? = entries.firstOrNull { it.key == key }
    }
}

enum class TextInputMode(val key: String) {
    TEXT("text"), NUMBER("number"), PHONE("phone"), PASSWORD("password"),
    DROPDOWN("dropdown"), COMBOBOX("combobox");

    companion object {
        fun fromKey(key: String?): TextInputMode? = entries.firstOrNull { it.key == key }
    }
}

/** What a button does for the step: advance, or answer a Yes/No step. */
enum class ButtonJob(val key: String) {
    CONTINUE("continue"), YES("yes"), NO("no");

    companion object {
        fun fromKey(key: String?): ButtonJob? = entries.firstOrNull { it.key == key }
    }
}

/** Which Pilot answer buttons a step needs. */
enum class StepKind(val key: String) {
    CONTINUE("continue"), YESNO("yesno");

    companion object {
        fun fromKey(key: String?): StepKind? = entries.firstOrNull { it.key == key }
    }
}

enum class SectionRole(val key: String) { CONTENT("content"), FOOTER("footer"), NOTE("note") }

/** Block alignment inside its grid cell (layout.align). */
enum class CellAlign(val key: String) {
    START("start"), CENTER("center"), END("end");

    companion object {
        fun fromKey(key: String?): CellAlign? = entries.firstOrNull { it.key == key }
    }
}

/** Text alignment of a text or header block. */
enum class TextAlign(val key: String) {
    LEFT("left"), CENTER("center"), RIGHT("right");

    companion object {
        fun fromKey(key: String?): TextAlign? = entries.firstOrNull { it.key == key }
    }
}

enum class FontWeight(val key: String) {
    NORMAL("normal"), BOLD("bold");

    companion object {
        fun fromKey(key: String?): FontWeight? = entries.firstOrNull { it.key == key }
    }
}

enum class ObjectFit(val key: String) {
    CONTAIN("contain"), COVER("cover"), FILL("fill");

    companion object {
        fun fromKey(key: String?): ObjectFit? = entries.firstOrNull { it.key == key }
    }
}

enum class DividerWeight(val key: String) {
    HAIRLINE("hairline"), THICK("thick");

    companion object {
        fun fromKey(key: String?): DividerWeight? = entries.firstOrNull { it.key == key }
    }
}

enum class TimerDirection(val key: String) {
    COUNTDOWN("countdown"), COUNTUP("countup");

    companion object {
        fun fromKey(key: String?): TimerDirection? = entries.firstOrNull { it.key == key }
    }
}

enum class Emphasis(val key: String) {
    PRIMARY("primary"), SECONDARY("secondary");

    companion object {
        fun fromKey(key: String?): Emphasis? = entries.firstOrNull { it.key == key }
    }
}

enum class DefaultSourceMode(val key: String) {
    STATIC("static"), PROPERTY("property"), INPUT("input");

    companion object {
        fun fromKey(key: String?): DefaultSourceMode? = entries.firstOrNull { it.key == key }
    }
}

/** Source of a default value: fixed literal, Value Property reference, or input parameter. */
data class ParameterDefaultSource(val mode: DefaultSourceMode, val value: String)

data class OptionEntry(val label: String, val value: String)

sealed interface ListItemSource {
    data object Static : ListItemSource
    data class Input(val value: String) : ListItemSource
}

/** Per-device type-size overrides: phone ?? tablet ?? the block's own size. */
data class SizeAt(val tablet: TypeToken? = null, val phone: TypeToken? = null)

/** Per-device image scale overrides (10-300 each). */
data class ScalePercentAt(val tablet: Int? = null, val phone: Int? = null)

sealed interface MinHeight {
    data class Token(val token: SpaceToken) : MinHeight
    data class Rem(val rem: Double) : MinHeight
}

sealed interface MaxWidth {
    data class Ch(val ch: Double) : MaxWidth
    data class Rem(val rem: Double) : MaxWidth
}
