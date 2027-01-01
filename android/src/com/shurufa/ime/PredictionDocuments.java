package com.shurufa.ime;

import android.content.Context;
import android.net.Uri;
import android.database.Cursor;
import android.provider.DocumentsContract;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Callable;

/** Resolve the selected dictionary tree without enumerating other file contents. */
final class PredictionDocuments {
    private PredictionDocuments() {}
    private static final String FILENAME = "Prelude.tsv";
    private static DocumentIO.MissingDocument missing() {
        return new DocumentIO.MissingDocument("请确认所选文件夹顶层只有一个名为 Prelude.tsv 的词库文件");
    }

    // A sync client may replace the file and its document ID. In the explicitly
    // chosen directory, resolve one fixed child by name on every check. Never
    // descend into subdirectories or open a different file.
    private static Uri wordFile(Context c, Uri tree) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree));
        String[] fields = {DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE};
        String id = null;
        try (Cursor rows = c.getContentResolver().query(children, fields, null, null, null)) {
            if (rows == null) throw new IOException("无法读取更新文件夹");
            while (rows.moveToNext()) {
                if (!FILENAME.equals(rows.getString(0))) continue;
                if (id != null || rows.isNull(1) || rows.getString(1).isEmpty() ||
                        DocumentsContract.Document.MIME_TYPE_DIR.equals(rows.getString(2)))
                    throw missing();
                id = rows.getString(1);
            }
        }
        if (id == null) throw missing();
        return DocumentsContract.buildDocumentUriUsingTree(tree, id);
    }

    static byte[] words(Context c, final Uri uri, final boolean directory) throws IOException {
        if (!DocumentIO.valid(uri)) throw new IOException("请选择系统文件管理器中的词库");
        final Context app = c.getApplicationContext();
        return DocumentIO.run(new Callable<byte[]>() {
            public byte[] call() throws IOException {
                Uri document = directory ? wordFile(app, uri) : uri;
                try (InputStream in = app.getContentResolver().openInputStream(document)) {
                    return WordPack.readBytes(in);
                }
            }
        }, true);
    }
}
