package dev.mirutime.app.features.manga

import android.os.Parcel
import android.os.Parcelable

/** One text unit sent to the app for translation (text only, never the page bitmap). */
data class MangaUnitParcel(
    val id: String,
    val text: String,
    val maxChars: Int,
) : Parcelable {
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(id)
        dest.writeString(text)
        dest.writeInt(maxChars)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<MangaUnitParcel> {
        override fun createFromParcel(parcel: Parcel): MangaUnitParcel = MangaUnitParcel(
            id = parcel.readString().orEmpty(),
            text = parcel.readString().orEmpty(),
            maxChars = parcel.readInt(),
        )

        override fun newArray(size: Int): Array<MangaUnitParcel?> = arrayOfNulls(size)
    }
}

/** One page request to the isolated engine; the page itself stays on disk. */
data class MangaPageRequest(
    val pageUrl: String,
    val pagePath: String,
    val bookUrl: String,
    val pipelineVersion: String,
    val source: String?,
    val force: Boolean,
    val lowMemory: Boolean,
    /** 4 GB with little free RAM: AOT 640 instead of boxfill/768. */
    val balanced: Boolean = false,
    val bookTitle: String? = null,
    val chapterIndex: Int? = null,
    val chapterTitle: String? = null,
    val pageIndex: Int? = null,
) : Parcelable {
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(pageUrl)
        dest.writeString(pagePath)
        dest.writeString(bookUrl)
        dest.writeString(pipelineVersion)
        dest.writeString(source)
        dest.writeInt(if (force) 1 else 0)
        dest.writeInt(if (lowMemory) 1 else 0)
        dest.writeInt(if (balanced) 1 else 0)
        dest.writeString(bookTitle)
        dest.writeInt(chapterIndex ?: -1)
        dest.writeString(chapterTitle)
        dest.writeInt(pageIndex ?: -1)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<MangaPageRequest> {
        override fun createFromParcel(parcel: Parcel): MangaPageRequest = MangaPageRequest(
            pageUrl = parcel.readString().orEmpty(),
            pagePath = parcel.readString().orEmpty(),
            bookUrl = parcel.readString().orEmpty(),
            pipelineVersion = parcel.readString().orEmpty(),
            source = parcel.readString(),
            force = parcel.readInt() != 0,
            lowMemory = parcel.readInt() != 0,
            balanced = parcel.readInt() != 0,
            bookTitle = parcel.readString(),
            chapterIndex = parcel.readInt().takeIf { it >= 0 },
            chapterTitle = parcel.readString(),
            pageIndex = parcel.readInt().takeIf { it >= 0 },
        )

        override fun newArray(size: Int): Array<MangaPageRequest?> = arrayOfNulls(size)
    }
}

/** Outcome of one page (or a batch of pages): matches MangaPageOutcome's ordinals plus a redacted reason. */
data class MangaPageResult(
    val outcome: Int,
    val reason: String?,
    val outcomes: List<Int>? = null,
) : Parcelable {
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(outcome)
        dest.writeString(reason)
        dest.writeIntArray(outcomes?.toIntArray())
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<MangaPageResult> {
        override fun createFromParcel(parcel: Parcel): MangaPageResult = MangaPageResult(
            outcome = parcel.readInt(),
            reason = parcel.readString(),
            outcomes = parcel.createIntArray()?.toList(),
        )

        override fun newArray(size: Int): Array<MangaPageResult?> = arrayOfNulls(size)
    }
}
