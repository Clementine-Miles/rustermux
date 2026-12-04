package com.termux.app.api.file;

import android.app.Application;
import android.content.Intent;
import android.net.Uri;

import com.termux.app.TermuxService;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class FileReceiverActivityTest {

    @Test
    public void testIsSharedTextAnUrl() {
        List<String> validUrls = new ArrayList<>();
        validUrls.add("http://example.com");
        validUrls.add("https://example.com");
        validUrls.add("https://example.com/path/parameter=foo");
        validUrls.add("magnet:?xt=urn:btih:d540fc48eb12f2833163eed6421d449dd8f1ce1f&dn=Ubuntu+desktop+19.04+%2864bit%29&tr=udp%3A%2F%2Ftracker.openbittorrent.com%3A80&tr=udp%3A%2F%2Ftracker.publicbt.com%3A80&tr=udp%3A%2F%2Ftracker.ccc.de%3A80");
        for (String url : validUrls) {
            Assert.assertTrue(FileReceiverActivity.isSharedTextAnUrl(url));
        }

        List<String> invalidUrls = new ArrayList<>();
        invalidUrls.add("a test with example.com");
        invalidUrls.add("");
        invalidUrls.add(null);
        for (String url : invalidUrls) {
            Assert.assertFalse(FileReceiverActivity.isSharedTextAnUrl(url));
        }
    }

    @Test
    public void acceptsSendAndViewContentUris() {
        Uri item = Uri.parse("content://provider/document/entry");
        Intent send = new Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, item);
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(item, "image/png");

        Assert.assertEquals(item, FileReceiverActivity.readShare(send).uri());
        Assert.assertEquals(item, FileReceiverActivity.readShare(view).uri());
    }

    @Test
    public void rejectsUnsupportedActionsAndUnusableUriSchemes() {
        Uri file = Uri.parse("file:///documents/attachment.txt");
        Assert.assertThrows(IllegalArgumentException.class,
            () -> FileReceiverActivity.readShare(new Intent(Intent.ACTION_VIEW, file)));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> FileReceiverActivity.readShare(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, file).putExtra(Intent.EXTRA_TEXT, "backup text")));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> FileReceiverActivity.readShare(new Intent(Intent.ACTION_EDIT, Uri.parse("content://provider/item"))));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> FileReceiverActivity.readShare(new Intent(Intent.ACTION_VIEW, Uri.parse("content:/no-authority"))));
    }

    @Test
    public void keepsExplicitTextAndBoundsItsConversion() {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "text with spaces").putExtra(Intent.EXTRA_SUBJECT, "A title");
        FileReceiverActivity.Share share = FileReceiverActivity.readShare(send);
        Assert.assertEquals("text with spaces", share.text());
        Assert.assertEquals("A title", share.suggestedName());
        Assert.assertNull(share.uri());

        send.putExtra(Intent.EXTRA_TEXT, "a".repeat(1024 * 1024 + 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> FileReceiverActivity.readShare(send));
        Assert.assertFalse(FileReceiverActivity.isSharedTextAnUrl("https://example.com/" + "a".repeat(8192)));
    }

    @Test
    public void invalidOrRecreatedRequestDoesNotStartAService() {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("content://provider/item"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try (var controller = Robolectric.buildActivity(FileReceiverActivity.class, intent).create()) {
            var activity = controller.get();
            Assert.assertNull(org.robolectric.Shadows.shadowOf(activity).getNextStartedService());
        }

        try (var controller = Robolectric.buildActivity(FileReceiverActivity.class, intent).create(new android.os.Bundle())) {
            Assert.assertTrue(controller.get().isFinishing());
        }
    }

    @Test
    public void hookUsesAnExplicitServiceAndOneUnchangedArgument() {
        String text = "Unicode é 雪 and 'quotes' & whitespace";
        Intent hook = FileReceiverActivity.hookIntent(RuntimeEnvironment.getApplication(),
            FileReceiverActivity.EDITOR_PROGRAM, text);
        Assert.assertEquals(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, hook.getAction());
        Assert.assertEquals(TermuxService.class.getName(), hook.getComponent().getClassName());
        Assert.assertEquals(FileReceiverActivity.EDITOR_PROGRAM, hook.getData().getPath());
        Assert.assertArrayEquals(new String[]{text}, hook.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS));
    }

}
