package com.kylian.dictation.writer

import android.content.Context
import com.kylian.dictation.local.WriterModel
import java.io.File

/** Where the model is, for the app that downloads it and the process that runs it. */
object WriterFiles {
    fun directory(context: Context) = File(context.noBackupFilesDir, "writer")
    fun model(context: Context) = File(directory(context), WriterModel.fileName)
    fun cache(context: Context) = File(directory(context), "cache")
}
