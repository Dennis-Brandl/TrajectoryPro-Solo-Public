package com.trajectorypro.solo.formkit.model

/** One data class per FormKit block type (spec section F.4); field names follow the reference types.ts. */
sealed interface Block {
    val id: String
    val layout: BlockLayout?
}

data class TextBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val content: String,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
    val fontWeight: FontWeight? = null,
    val color: String? = null,
    val align: TextAlign? = null,
) : Block

data class HeaderBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val content: String,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
    val fontWeight: FontWeight? = null,
    val color: String? = null,
    val align: TextAlign? = null,
) : Block

data class TextInputBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val fieldName: String,
    val label: String? = null,
    val placeholder: String? = null,
    val required: Boolean? = null,
    val inputMode: TextInputMode? = null,
    val listItems: List<OptionEntry>? = null,
    val listSource: ListItemSource? = null,
    val outputParameter: String? = null,
    val defaultSource: ParameterDefaultSource? = null,
    val placeholderSource: ParameterDefaultSource? = null,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
) : Block

data class TextareaBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val fieldName: String,
    val label: String? = null,
    val placeholder: String? = null,
    val required: Boolean? = null,
    val rows: Int? = null,
    val outputParameter: String? = null,
    val defaultSource: ParameterDefaultSource? = null,
    val placeholderSource: ParameterDefaultSource? = null,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
) : Block

data class CheckboxBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val fieldName: String,
    val options: List<OptionEntry>,
    val label: String? = null,
    val required: Boolean? = null,
    val listSource: ListItemSource? = null,
    val outputParameter: String? = null,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
) : Block

data class RadioBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val fieldName: String,
    val options: List<OptionEntry>,
    val label: String? = null,
    val required: Boolean? = null,
    val listSource: ListItemSource? = null,
    val outputParameter: String? = null,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
) : Block

data class ImageBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val src: String,
    val imageOid: String? = null,
    val objectFit: ObjectFit? = null,
    val scalePercent: Int? = null,
    val scalePercentAt: ScalePercentAt? = null,
) : Block

data class VideoBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val src: String,
    val posterUrl: String? = null,
) : Block

data class DividerBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val weight: DividerWeight? = null,
    val color: String? = null,
) : Block

data class TimerBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val label: String,
    val fieldName: String,
    val durationSeconds: Int,
    val direction: TimerDirection,
    val blockDone: Boolean? = null,
    val outputParameter: String? = null,
    val defaultSource: ParameterDefaultSource? = null,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
) : Block

data class ButtonBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val label: String,
    val outputValue: String,
    val color: String? = null,
    val emphasis: Emphasis? = null,
    val deletable: Boolean? = null,
    val job: ButtonJob? = null,
    val size: TypeToken? = null,
    val sizeAt: SizeAt? = null,
) : Block

data class ESignatureBlock(
    override val id: String,
    override val layout: BlockLayout? = null,
    val fieldName: String,
    val label: String? = null,
    val meaning: String? = null,
    val roleName: String? = null,
    val requireDifferentUser: Boolean? = null,
    val outputParameter: String? = null,
) : Block

/** A block of an unknown type, or one missing a required field. The renderer skips it (section F.5). */
data class UnknownBlock(override val id: String, val type: String?) : Block {
    override val layout: BlockLayout? get() = null
}
