package com.kylian.dictation.writer;

import com.kylian.dictation.writer.IWriterCallback;

/** Writes one text at a time. A new one replaces the one before it. */
oneway interface IWriter {
    /** Gets everything ready for AI Compose that does not depend on the request. */
    void prepare();
    void write(String request, IWriterCallback callback);

    /** The same for cleaning up dictation. The callback hears when it is ready, with null if it never will be. */
    void prepareCleanup(IWriterCallback callback);

    /** Only gives the whole text, when it is done. */
    void cleanUp(String passage, IWriterCallback callback);
    void cancel();
}
