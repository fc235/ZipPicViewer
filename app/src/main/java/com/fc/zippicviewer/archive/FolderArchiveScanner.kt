package com.fc.zippicviewer.archive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

data class TreeFileEntry(
    val uri: Uri,
    val displayName: String,
    val size: Long
)

object FolderArchiveScanner {

    fun scanTreeForArchiveGroups(context: Context, treeUri: Uri): List<ArchiveGroup<TreeFileEntry>> {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )

        val files = ArrayList<TreeFileEntry>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

            while (cursor.moveToNext()) {
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val childDocId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                if (name.isNullOrBlank()) continue
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L

                val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                files.add(TreeFileEntry(fileUri, name, size))
            }
        }

        return SplitVolumeHelper.groupDirectoryArchives(
            items = files,
            nameOf = { it.displayName },
            sizeOf = { it.size }
        )
    }
}
