package com.kylian.dictation.writer;

oneway interface IWriterCallback {
    /** [text] is null when nothing usable was written. */
    void onDone(@nullable String text);
}
