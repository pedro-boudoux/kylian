package com.kylian.dictation.writer;

import com.kylian.dictation.writer.IWriterCallback;

/** Writes one request at a time. A new one replaces the one before it. */
oneway interface IWriter {
    /** Gets everything ready that does not depend on the request. */
    void prepare();
    void write(String request, IWriterCallback callback);
    void cancel();
}
