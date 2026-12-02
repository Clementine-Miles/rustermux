package com.termux.api.util;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.LocalSocketAddress.Namespace;
import android.os.Process;
import android.util.JsonWriter;

import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** Returns one response over the calling command's authenticated Unix sockets. */
public final class ResultReturner {

    private static final String LOG_TAG = "ResultReturner";
    private static final String OUTPUT_SOCKET = "socket_output";
    private static final String INPUT_SOCKET = "socket_input";
    private static final String STATUS_SOCKET = "socket_status";
    private static final int MAX_TEXT_INPUT_BYTES = 1024 * 1024;
    private static final Set<Intent> RESPONDED = Collections.newSetFromMap(new WeakHashMap<>());

    @SuppressLint("StaticFieldLeak")
    private static Context appContext;

    private ResultReturner() {}

    public interface ResultWriter {
        void writeResult(PrintWriter out) throws Exception;
    }

    public abstract static class WithInput implements ResultWriter {
        protected InputStream in;

        public void setInput(InputStream input) throws IOException {
            in = input;
        }
    }

    public abstract static class WithStringInput extends WithInput {
        protected String inputString;

        protected boolean trimInput() {
            return true;
        }

        @Override
        public final void setInput(InputStream input) throws IOException {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > MAX_TEXT_INPUT_BYTES - text.size()) {
                    throw new IOException("Text input exceeds 1 MiB");
                }
                text.write(buffer, 0, count);
            }
            inputString = new String(text.toByteArray(), StandardCharsets.UTF_8);
            if (trimInput()) inputString = inputString.trim();
        }
    }

    public abstract static class BinaryOutput implements ResultWriter {
        private OutputStream output;

        public abstract void writeResult(OutputStream out) throws Exception;

        @Override
        public final void writeResult(PrintWriter unused) throws Exception {
            writeResult(output);
            output.flush();
        }
    }

    public abstract static class ResultJsonWriter implements ResultWriter {
        @Override
        public final void writeResult(PrintWriter out) throws Exception {
            JsonWriter writer = new JsonWriter(out);
            writer.setIndent("  ");
            writeJson(writer);
            out.println();
        }

        public abstract void writeJson(JsonWriter out) throws Exception;
    }

    public static boolean hasOutputSocket(Intent intent) {
        return intent != null && hasAddress(intent.getStringExtra(OUTPUT_SOCKET));
    }

    private static boolean hasAddress(String address) {
        return address != null && !address.isEmpty();
    }

    public static void copyIntentExtras(Intent from, Intent to) {
        to.putExtra("api_method", from.getStringExtra("api_method"));
        to.putExtra(INPUT_SOCKET, from.getStringExtra(INPUT_SOCKET));
        to.putExtra(OUTPUT_SOCKET, from.getStringExtra(OUTPUT_SOCKET));
        to.putExtra(STATUS_SOCKET, from.getStringExtra(STATUS_SOCKET));
    }

    public static void setContext(Context context) {
        appContext = context.getApplicationContext();
    }

    public static void noteDone(BroadcastReceiver receiver, Intent intent) {
        returnData(receiver, intent, null);
    }

    public static void returnError(Object caller, Intent intent, String message) {
        returnData(caller, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws IOException {
                out.beginObject().name("error").value(message).endObject();
            }
        }, true);
    }

    public static void returnTextError(Object caller, Intent intent, String message) {
        returnData(caller, intent, out -> out.println(message), true);
    }

    public static void returnData(Object caller, Intent intent, ResultWriter result) {
        returnData(caller, intent, result, false);
    }

    private static void returnData(Object caller, Intent intent, ResultWriter result, boolean errorResult) {
        if (!hasOutputSocket(intent)) return;
        synchronized (RESPONDED) {
            if (!RESPONDED.add(intent)) return;
        }
        Activity activity = caller instanceof Activity ? (Activity) caller : null;
        BroadcastReceiver receiver = caller instanceof BroadcastReceiver ? (BroadcastReceiver) caller : null;
        boolean ordered = receiver != null && receiver.isOrderedBroadcast();
        BroadcastReceiver.PendingResult pending = receiver == null ? null : receiver.goAsync();

        new Thread(() -> {
            int status = 1;
            try {
                sendResponse(intent, result);
                status = errorResult ? 1 : 0;
            } catch (Exception exception) {
                Logger.logError(LOG_TAG, "API response failed: " + exception.getClass().getSimpleName());
            } finally {
                sendStatus(intent, status);
                if (pending != null) {
                    if (ordered) pending.setResultCode(status);
                    pending.finish();
                } else if (activity != null) {
                    int outcome = status;
                    activity.runOnUiThread(() -> {
                        activity.setResult(outcome);
                        activity.finish();
                    });
                }
            }
        }, "rustermux-api-result").start();
    }

    private static void sendResponse(Intent intent, ResultWriter result) throws Exception {
        String outputAddress = intent.getStringExtra(OUTPUT_SOCKET);
        try (LocalSocket output = openApiSocket(outputAddress)) {
            if (result == null) return;
            PrintWriter writer = new PrintWriter(new OutputStreamWriter(output.getOutputStream(), StandardCharsets.UTF_8));
            try {
                if (result instanceof BinaryOutput) {
                    ((BinaryOutput) result).output = output.getOutputStream();
                }
                if (result instanceof WithInput) {
                    try (LocalSocket input = openApiSocket(intent.getStringExtra(INPUT_SOCKET))) {
                        ((WithInput) result).setInput(input.getInputStream());
                        result.writeResult(writer);
                    }
                } else {
                    result.writeResult(writer);
                }
            } finally {
                // An incomplete binary result is signalled on the status socket, never by appending text.
                if (writer.checkError()) throw new IOException("Could not write API response");
            }
        }
    }

    private static void sendStatus(Intent intent, int status) {
        String address = intent.getStringExtra(STATUS_SOCKET);
        if (!hasAddress(address)) return;
        try (LocalSocket socket = openApiSocket(address)) {
            socket.getOutputStream().write('0' + status);
        } catch (IOException exception) {
            Logger.logDebug(LOG_TAG, "Could not deliver API completion status");
        }
    }

    private static LocalSocket openApiSocket(String address) throws IOException {
        if (!hasAddress(address)) throw new IOException("Missing API socket address");
        if (address.getBytes(StandardCharsets.UTF_8).length > 107 || address.indexOf(0) >= 0) {
            throw new IOException("Invalid API socket address");
        }

        Namespace namespace = Namespace.ABSTRACT;
        if (address.startsWith("/")) {
            File path = new File(address);
            File appData = new File(appContext.getApplicationInfo().dataDir);
            if (!path.getCanonicalPath().startsWith(appData.getCanonicalPath() + "/")) {
                throw new IOException("API socket must be in the app data directory");
            }
            namespace = Namespace.FILESYSTEM;
        }

        LocalSocket socket = new LocalSocket();
        boolean verified = false;
        try {
            socket.connect(new LocalSocketAddress(address, namespace));
            if (socket.getPeerCredentials().getUid() != Process.myUid()) {
                throw new IOException("Unexpected UID for API socket");
            }
            verified = true;
            return socket;
        } finally {
            if (!verified) socket.close();
        }
    }
}
