package com.termux.app.api.file;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.OpenableColumns;
import android.util.Patterns;

import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.termux.settings.config.ConfigKeys;
import com.termux.shared.termux.settings.config.TermuxConfig;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public class FileReceiverActivity extends Activity {

    static final String EDITOR_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-file-editor";
    static final String URL_OPENER_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-url-opener";

    private static final String LOG_TAG = "FileReceiverActivity";
    private static final int QUERY_SECONDS = 8;
    private static final int MAX_URL_CHARS = 8 * 1024;
    private static final int MAX_TEXT_CHARS = 1024 * 1024;
    private static final int TRANSFER_SECONDS = 120;
    private static final int PROGRESS_INTERVAL_BYTES = 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), work -> new Thread(work, "incoming-share"));
    private static final ThreadPoolExecutor CANCELLATIONS = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), work -> new Thread(work, "incoming-share-cancel"));
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1,
        work -> new Thread(work, "incoming-share-deadline"));

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    private Work work;
    private Consumer<String> onWorkSuccess;
    private Consumer<Exception> onWorkFailure;
    private AlertDialog progress;

    static boolean isSharedTextAnUrl(String sharedText) {
        if (sharedText == null || sharedText.isEmpty() || sharedText.length() > MAX_URL_CHARS) return false;
        return Patterns.WEB_URL.matcher(sharedText).matches()
            || Pattern.matches("magnet:\\?xt=urn:btih:.*?", sharedText);
    }

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        if (savedState != null) {
            // A recreated activity never resumes a canceled transfer or relaunches its hook.
            finish();
            return;
        }

        final Share share;
        try {
            share = readShare(getIntent());
        } catch (RuntimeException invalid) {
            showErrorAndFinish(R.string.file_receive_invalid_request);
            return;
        }
        if (share.uri() != null) {
            if (!hasReadAccess(getIntent(), share.uri())) {
                showErrorAndFinish(R.string.file_receive_permission_denied);
                return;
            }
            queryName(share, getApplicationContext().getContentResolver());
        } else if (isSharedTextAnUrl(share.text())) {
            new AlertDialog.Builder(this).setTitle(R.string.file_receive_open_url)
                .setMessage(getString(R.string.file_receive_confirm_url, share.text()))
                .setPositiveButton(R.string.file_receive_open_url, (dialog, which) -> runHook(URL_OPENER_PROGRAM, share.text()))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish()).show();
        } else {
            String subject = share.suggestedName();
            promptName(share, subject == null ? null : subject + ".txt");
        }
    }

    record Share(Uri uri, String text, String suggestedName) {}

    static Share readShare(Intent intent) {
        String action = intent.getAction();
        String title = intent.getStringExtra(Intent.EXTRA_TITLE);
        if (Intent.ACTION_SEND.equals(action) && intent.getType() != null) {
            if (intent.hasExtra(Intent.EXTRA_STREAM)) {
                return new Share(contentUri(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)), null, title);
            }
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null && text.length() <= MAX_TEXT_CHARS) {
                String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
                return new Share(null, text.toString(), subject == null ? title : subject);
            }
        } else if (Intent.ACTION_VIEW.equals(action)) {
            return new Share(contentUri(intent.getData()), null, title);
        }
        throw new IllegalArgumentException("Unsupported inbound share");
    }

    private static Uri contentUri(Uri uri) {
        if (uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) && uri.isHierarchical()
            && uri.getAuthority() != null && !uri.getAuthority().isBlank() && uri.getFragment() == null) return uri;
        throw new IllegalArgumentException("A content URI is required");
    }

    private boolean hasReadAccess(Intent intent, Uri uri) {
        int read = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if ((intent.getFlags() & read) != 0 &&
            checkUriPermission(uri, Process.myPid(), Process.myUid(), read) == PackageManager.PERMISSION_GRANTED) return true;

        // Android's launched-from identity is unavailable for ordinary untrusted launches.
        // Permit an internal app launch to read an app-owned provider without a redundant grant.
        if (getLaunchedFromUid() != Process.myUid()) return false;
        ProviderInfo provider = getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
        return provider != null && provider.applicationInfo.uid == Process.myUid();
    }

    private void queryName(Share share, ContentResolver resolver) {
        String fallback = ReceivedFile.isBasename(share.suggestedName())
            ? share.suggestedName() : share.uri().getLastPathSegment();
        runWork(R.string.file_receive_reading_name, QUERY_SECONDS, job -> {
            try (Cursor cursor = resolver.query(share.uri(), new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null, job.cancellationSignal)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (column >= 0 && ReceivedFile.isBasename(cursor.getString(column))) return cursor.getString(column);
                }
            }
            return fallback;
        }, name -> promptName(share, name), failure -> promptName(share, fallback));
    }

    private void promptName(Share share, String suggestedName) {
        String name = ReceivedFile.isBasename(suggestedName) ? suggestedName : getString(R.string.file_receive_default_name);
        boolean[] committed = {false};
        TextInputDialogUtils.textInput(this, R.string.title_file_received, name,
            R.string.action_file_received_edit, text -> {
                committed[0] = true;
                receive(share, text, true);
            },
            R.string.action_file_received_open_directory, text -> {
                committed[0] = true;
                receive(share, text, false);
            },
            android.R.string.cancel, text -> finish(), dialog -> {
                if (!committed[0] && !isFinishing()) finish();
            });
    }

    private void receive(Share share, String name, boolean edit) {
        if (!ReceivedFile.isBasename(name)) {
            showErrorAndFinish(R.string.file_receive_invalid_name);
            return;
        }

        Context app = getApplicationContext();
        Path filesDirectory = app.getFilesDir().toPath();
        ContentResolver resolver = app.getContentResolver();
        runWork(R.string.file_receive_copying, TRANSFER_SECONDS,
            job -> copyShare(share, name, filesDirectory, resolver, job),
            file -> {
                if (edit) runHook(EDITOR_PROGRAM, file);
                else {
                    Intent execute = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, null, this, TermuxService.class);
                    execute.putExtra(TERMUX_SERVICE.EXTRA_WORKDIR, Path.of(file).getParent().toString());
                    startService(execute);
                    finish();
                }
            },
            failure -> showErrorAndFinish(
                failure instanceof FileAlreadyExistsException ? R.string.file_receive_collision
                : failure instanceof ReceivedFile.FileTooLargeException ? R.string.file_receive_too_large
                : failure instanceof RejectedExecutionException ? R.string.file_receive_busy
                : failure instanceof TransferTimeoutException ? R.string.file_receive_timeout
                : R.string.file_receive_failed));
    }

    private static String copyShare(Share share, String name, Path files, ContentResolver resolver, Work job)
        throws IOException {
        job.checkCancellation();
        if (share.uri() == null) {
            // Reject oversized text before UTF-8 conversion. The stream cap also checks the encoded byte count.
            if (share.text().length() > ReceivedFile.MAX_BYTES) throw new ReceivedFile.FileTooLargeException();
            try (InputStream input = new ByteArrayInputStream(share.text().getBytes(StandardCharsets.UTF_8))) {
                return job.published(ReceivedFile.receive(files, name, input, job));
            }
        }
        try (AssetFileDescriptor asset = resolver.openAssetFileDescriptor(share.uri(), "r", job.cancellationSignal)) {
            if (asset == null) throw new IOException("The provider did not open the attachment");
            try (InputStream input = asset.createInputStream()) {
                return job.published(ReceivedFile.receive(files, name, input, job));
            }
        }
    }

    private void runHook(String executable, String argument) {
        File hook = new File(executable);
        if (!hook.isFile() || !hook.canExecute() && !hook.setExecutable(true)) {
            showErrorAndFinish(executable.equals(EDITOR_PROGRAM)
                ? R.string.file_receive_editor_unavailable : R.string.file_receive_url_opener_unavailable);
            return;
        }
        startService(hookIntent(this, executable, argument));
        finish();
    }

    static Intent hookIntent(Context context, String executable, String argument) {
        Intent execute = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, UriUtils.getFileUri(executable),
            context, TermuxService.class);
        execute.putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[]{argument});
        return execute;
    }

    private void showErrorAndFinish(int message) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this).setTitle(R.string.file_receive_error).setMessage(message)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> finish())
            .setOnDismissListener(dialog -> finish()).show();
    }

    private void runWork(int message, int deadlineSeconds, BackgroundAction action,
                         Consumer<String> success, Consumer<Exception> failure) {
        Work request = new Work(this, deadlineSeconds, action);
        onWorkSuccess = success;
        onWorkFailure = failure;
        work = request;
        progress = new AlertDialog.Builder(this).setMessage(message)
            .setNegativeButton(android.R.string.cancel, (dialog, which) -> cancelWork())
            .setOnCancelListener(dialog -> cancelWork()).show();
        progress.setCanceledOnTouchOutside(false);
        try {
            WORKERS.execute(request);
        } catch (RejectedExecutionException saturated) {
            completeWork(request, null, saturated);
        }
    }

    private void completeWork(Work request, String result, Exception failure) {
        if (work != request || isFinishing() || isDestroyed()) return;
        Consumer<String> success = onWorkSuccess;
        Consumer<Exception> failed = onWorkFailure;
        clearWork();
        if (failure == null && request.attachment != null) {
            try {
                // The outside hook receives a normal path. Require the same inode
                // chain on handoff as the one used for descriptor-anchored publication.
                request.attachment.verifyCurrentPath();
            } catch (IOException changed) {
                failure = changed;
            }
        }
        if (failure == null) success.accept(result);
        else failed.accept(failure);
    }

    private void clearWork() {
        work = null;
        onWorkSuccess = null;
        onWorkFailure = null;
        if (progress != null) {
            progress.dismiss();
            progress = null;
        }
    }

    private void cancelWork() {
        if (work != null) work.cancel();
        clearWork();
        finish();
    }

    @Override
    protected void onStop() {
        if (work != null) cancelWork();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (work != null) work.cancel();
        clearWork();
        super.onDestroy();
    }

    private interface BackgroundAction {
        String run(Work job) throws IOException;
    }

    private static final class TransferTimeoutException extends IOException {}

    private static final class Work implements Runnable, ReceivedFile.CopyControl {
        private final WeakReference<FileReceiverActivity> owner;
        private final int deadlineSeconds;
        private final BackgroundAction action;
        private final CancellationSignal cancellationSignal = new CancellationSignal();
        private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
        private long nextProgress = PROGRESS_INTERVAL_BYTES;
        private ReceivedFile.Published attachment;

        private enum State { RUNNING, PUBLISHING, ABORTED, DONE }

        Work(FileReceiverActivity owner, int deadlineSeconds, BackgroundAction action) {
            this.owner = new WeakReference<>(owner);
            this.deadlineSeconds = deadlineSeconds;
            this.action = action;
        }

        @Override
        public void run() {
            ScheduledFuture<?> deadline = DEADLINES.schedule(() -> {
                if (cancel()) report(null, new TransferTimeoutException());
            }, deadlineSeconds, TimeUnit.SECONDS);
            try {
                checkCancellation();
                String result = action.run(this);
                if (finish()) report(result, null);
            } catch (IOException | RuntimeException failure) {
                if (finish()) report(null, failure);
            } finally {
                deadline.cancel(false);
            }
        }

        boolean cancel() {
            if (!state.compareAndSet(State.RUNNING, State.ABORTED)) return false;
            try {
                CANCELLATIONS.execute(cancellationSignal::cancel);
            } catch (RejectedExecutionException saturated) {
                // The worker still checks ABORTED and owns cleanup when its blocking operation returns.
            }
            return true;
        }

        String published(ReceivedFile.Published file) {
            attachment = file;
            return file.path().toString();
        }

        private boolean finish() {
            return state.compareAndSet(State.RUNNING, State.DONE) || state.compareAndSet(State.PUBLISHING, State.DONE);
        }

        @Override
        public void checkCancellation() throws IOException {
            if (state.get() == State.ABORTED) throw new IOException("Import canceled");
        }

        @Override
        public void beginPublication() throws IOException {
            if (!state.compareAndSet(State.RUNNING, State.PUBLISHING)) throw new IOException("Import canceled");
        }

        @Override
        public void reportProgress(long bytes) {
            if (bytes < nextProgress) return;
            nextProgress = bytes + PROGRESS_INTERVAL_BYTES;
            MAIN.post(() -> {
                FileReceiverActivity current = owner.get();
                if (current != null && current.work == this && current.progress != null)
                    current.progress.setMessage(current.getString(R.string.file_receive_progress, bytes / PROGRESS_INTERVAL_BYTES));
            });
        }

        private void report(String result, Exception failure) {
            MAIN.post(() -> {
                FileReceiverActivity current = owner.get();
                if (current != null) current.completeWork(this, result, failure);
            });
        }
    }

    private static final Executor COMPONENT_UPDATES = Executors.newSingleThreadExecutor(
        work -> new Thread(work, "file-receiver-components"));

    /** Apply both externally visible aliases from one configuration snapshot. */
    public static void updateFileReceiverActivityComponentsState(@NonNull Context context) {
        Context app = context.getApplicationContext();
        TermuxConfig.Snapshot settings = TermuxConfig.get(app).snapshot();
        COMPONENT_UPDATES.execute(() -> {
            try {
                app.getPackageManager().setComponentEnabledSettings(List.of(
                    componentSetting(app, TERMUX_APP.FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME,
                        !settings.get(ConfigKeys.FILE_SHARE_DISABLED)),
                    componentSetting(app, TERMUX_APP.FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME,
                        !settings.get(ConfigKeys.FILE_VIEW_DISABLED))));
            } catch (IllegalArgumentException | SecurityException failure) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Could not update file receiver aliases", failure);
            }
        });
    }

    private static PackageManager.ComponentEnabledSetting componentSetting(
            Context context, String className, boolean enabled) {
        return new PackageManager.ComponentEnabledSetting(new ComponentName(context, className),
            enabled ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP);
    }
}
