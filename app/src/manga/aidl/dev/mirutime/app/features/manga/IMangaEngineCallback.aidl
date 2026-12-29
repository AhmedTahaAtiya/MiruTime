package dev.mirutime.app.features.manga;

import dev.mirutime.app.features.manga.MangaUnitParcel;
import dev.mirutime.app.features.manga.MangaPageResult;

/** Engine → app callbacks. oneway so a slow provider never blocks the engine binder thread. */
oneway interface IMangaEngineCallback {
    void onTranslate(String requestId, in List<MangaUnitParcel> units, String bookUrl, String bookTitle, int chapterIndex, String chapterTitle, int pageIndex, in int[] pageIndexes);
    void onPageDone(in MangaPageResult result);
}
