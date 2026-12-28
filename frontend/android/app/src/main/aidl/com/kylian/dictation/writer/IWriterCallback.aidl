package com.kylian.dictation.writer;

oneway interface IWriterCallback {
    /** Everything written so far that can be typed already. */
    void onText(String text);

    /** [text] is null when nothing usable was written. */
    void onDone(@nullable String text);
}
