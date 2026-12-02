package com.termux.api.apis;

import android.app.Application;
import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class SAFApiTest {
    @Test
    public void bareGrantResolvesToItsRootDocument() {
        Uri tree = Uri.parse("content://provider/tree/primary%3ADocuments");
        assertEquals("content://provider/tree/primary%3ADocuments/document/primary%3ADocuments",
            SAFAPI.resolveTreeRoot(tree).toString());
    }

    @Test
    public void preservesNestedTreeAndOrdinaryDocumentUris() {
        Uri child = Uri.parse("content://provider/tree/primary%3ADocuments/document/primary%3ADocuments%2Fexample");
        Uri document = Uri.parse("content://provider/document/primary%3ADocuments");
        assertEquals(child, SAFAPI.resolveTreeRoot(child));
        assertEquals(document, SAFAPI.resolveTreeRoot(document));
    }

    @Test
    public void rejectsUnderspecifiedAndCollectionUris() {
        assertThrows(IllegalArgumentException.class, () -> SAFAPI.resolveTreeRoot(Uri.parse("content://provider")));
        assertThrows(IllegalArgumentException.class,
            () -> SAFAPI.resolveTreeRoot(Uri.parse("content://provider/tree/id/document/id/children")));
    }
}
