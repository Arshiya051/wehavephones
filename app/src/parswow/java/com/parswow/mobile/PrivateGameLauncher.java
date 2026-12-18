package com.parswow.mobile;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.parswow.R;
import com.parswow.XServerDisplayActivity;
import com.parswow.container.Container;
import com.parswow.core.FileUtils;
import com.parswow.winhandler.WinHandler;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Play for the private server: no Battle.net. Applies the runtime profile, points the
 * 4.3.4 client at the server and starts the client directly in the Wine session.
 */
public final class PrivateGameLauncher {
    public static final String TAG = "ParsWowPrivate";
    private static final long SESSION_TIMEOUT_MS = 90_000L;
    private static final long GAME_TIMEOUT_MS = 180_000L;
    private static final long PARS_DETECT_MS = 20_000L;

    private static final AtomicInteger GENERATION = new AtomicInteger();
    private static volatile PrivateGameLauncher active;

    private final Context appContext;
    private final OneButtonLauncher.Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int generation = GENERATION.incrementAndGet();
    private volatile boolean running = true;
    private Container container;

    private PrivateGameLauncher(Context context, OneButtonLauncher.Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public static boolean isRunning() {
        PrivateGameLauncher launcher = active;
        return launcher != null && launcher.running;
    }

    public static void cancelActive() {
        GENERATION.incrementAndGet();
        PrivateGameLauncher launcher = active;
        if (launcher != null) {
            launcher.running = false;
            ParsWowDiagnostics.record(launcher.appContext, "Play launch cancelled");
        }
    }

    public static PrivateGameLauncher start(Context context, OneButtonLauncher.Listener listener) {
        PrivateGameLauncher existing = active;
        if (existing != null && existing.running) return existing;
        PrivateGameLauncher launcher = new PrivateGameLauncher(context, listener);
        active = launcher;
        ParsWowDiagnostics.record(launcher.appContext, "Play button accepted; starting private game launcher");
        Thread thread = new Thread(launcher::run, "parswow-private-launch");
        thread.setDaemon(true);
        thread.start();
        return launcher;
    }

    private void run() {
        try {
            runFlow();
        }
        catch (Throwable throwable) {
            ParsWowDiagnostics.record(appContext, "PrivateGameLauncher crashed", throwable);
            Log.e(TAG, "launch failed", throwable);
            fail(appContext.getString(R.string.parswow_launch_error, String.valueOf(throwable)));
        }
        finally {
            running = false;
            if (active == this) active = null;
            ParsWowDiagnostics.record(appContext, "PrivateGameLauncher worker finished");
        }
    }

    private void runFlow() throws Exception {
        ParsWowDiagnostics.record(appContext, "Launch stage: checking license");
        if (!com.parswow.mobile.license.LicenseManager.isActivated(appContext)) {
            fail(appContext.getString(R.string.license_required));
            return;
        }
        stage(OneButtonLauncher.Stage.STARTING, appContext.getString(R.string.parswow_pg_starting));
        final ServerConfig config = ServerConfig.get(appContext);
        final SiteAuth.Session account = SiteAuth.saved(appContext);
        if (account == null) {
            fail(appContext.getString(R.string.parswow_pg_need_login));
            return;
        }

        final String realmlist = PrivateClient.REALMLIST;
        ParsWowDiagnostics.record(appContext, "Launch stage: restoring client location");
        ClientLocator.restore(appContext);

        XServerDisplayActivity session = liveSession();
        boolean warm = session != null;
        ParsWowDiagnostics.record(appContext, "Launch stage: runtime apply; existing Wine session=" + warm);
        if (!warm) {
            ParsWowRuntimeApplier.Result applied = ParsWowRuntimeApplier.apply(appContext, ParsWowRuntimeApplier.Stage.SINGLE);
            if (!applied.success) {
                fail(appContext.getString(R.string.parswow_stage_apply_failed) + ": " + String.join("; ", applied.errors));
                return;
            }
            container = applied.container;
            ParsWowDiagnostics.record(appContext, "Runtime profile applied successfully");
        }
        else {
            container = ParsWowContainers.resolve(appContext);
        }
        if (container == null) {
            fail(appContext.getString(R.string.parswow_stage_setup_required));
            return;
        }
        ParsWowDiagnostics.record(appContext, "Container resolved; id=" + container.id);

        File root = PrivateClient.hostRoot(container, config);
        if (!PrivateClient.isInstalled(root)) {
            ParsWowDiagnostics.record(appContext, "Configured client folder missing; searching container drives");
            ClientLocator.Found found = ClientLocator.search(appContext, container);
            if (found != null) root = found.hostDir;
        }
        if (!PrivateClient.isInstalled(root)) {
            fail(appContext.getString(R.string.parswow_pg_no_client, config.clientFolder));
            return;
        }
        ParsWowDiagnostics.record(appContext, "Game client validated; folder=" + root.getAbsolutePath());

        if (ProcessScanner.findWowProcess() != null) {
            ParsWowDiagnostics.record(appContext, "WoW process already running; bringing session to front");
            bringSessionToFront();
            stage(OneButtonLauncher.Stage.RUNNING, appContext.getString(R.string.parswow_launch_already_running));
            return;
        }

        ParsWowDiagnostics.record(appContext, "Launch stage: installing required server files");
        ServerFiles.init(appContext);
        ServerFiles.install(root, PrivateClient.detectLocale(root), true);
        String executable = PrivateClient.pickExecutable(root, ParsWowConfig.getClientArch(appContext));
        ParsWowDiagnostics.record(appContext, "Selected game executable=" + executable);
        try {
            PrivateClient.prepare(root, PrivateClient.detectLocale(root), realmlist, account.account,
                    config.gxApi, ParsWowConfig.getGameScreenSize(appContext));
            ParsWowDiagnostics.record(appContext, "Client configuration prepared (credentials omitted)");
        }
        catch (java.io.IOException failure) {
            ParsWowDiagnostics.record(appContext, "Client preparation failed", failure);
            fail(appContext.getString(R.string.parswow_pg_prepare_failed, String.valueOf(failure.getMessage())));
            return;
        }

        String bat = PrivateClient.startBat(PrivateClient.guestRoot(config), executable);
        File batchFile = ParsWowPaths.startBat(container);
        if (!FileUtils.write(batchFile, bat.getBytes(StandardCharsets.UTF_8))) {
            ParsWowDiagnostics.record(appContext, "Could not write game start batch: " + batchFile);
            fail(appContext.getString(R.string.parswow_launch_write_failed, ParsWowLaunchPlan.START_BAT_NAME));
            return;
        }
        ParsWowDiagnostics.record(appContext, "Game start batch written");

        stage(OneButtonLauncher.Stage.LAUNCHING, appContext.getString(R.string.parswow_pg_launching, executable));
        if (!warm) {
            File shortcut = ParsWowShortcuts.ensureShortcut(container,
                    ParsWowLaunchPlan.START_SHORTCUT_NAME, ParsWowLaunchPlan.START_BAT_GUEST);
            if (shortcut == null) {
                ParsWowDiagnostics.record(appContext, "Could not create game shortcut");
                fail(appContext.getString(R.string.parswow_stage_launch_failed));
                return;
            }
            ParsWowDiagnostics.record(appContext, "Starting Wine/XServer session from shortcut");
            if (!launchOnMain(shortcut)) {
                ParsWowDiagnostics.record(appContext, "Android rejected Wine/XServer session start");
                fail(appContext.getString(R.string.parswow_stage_launch_failed));
                return;
            }
            ParsWowDiagnostics.record(appContext, "Wine/XServer activity start requested");
        }

        ParsWowDiagnostics.record(appContext, "Waiting for WinHandler readiness");
        WinHandler winHandler = waitForWinHandler(SESSION_TIMEOUT_MS);
        if (winHandler == null) {
            ParsWowDiagnostics.record(appContext, "Timed out waiting for WinHandler");
            fail(appContext.getString(R.string.parswow_launch_session_timeout, (int)(SESSION_TIMEOUT_MS / 1000)));
            return;
        }
        ParsWowDiagnostics.record(appContext, "WinHandler is ready");

        if (warm) {
            String command = ParsWowLaunchPlan.winHandlerCommand(ParsWowLaunchPlan.START_BAT_GUEST);
            if (!ParsWowLaunchPlan.fitsWinHandler(command)) {
                ParsWowDiagnostics.record(appContext, "Game start command exceeds WinHandler command limit");
                fail(appContext.getString(R.string.parswow_stage_launch_failed));
                return;
            }
            ParsWowDiagnostics.record(appContext, "Sending game start command to existing Wine session");
            winHandler.exec(command);
        }

        final boolean pars = PrivateClient.EXE_PARS.equalsIgnoreCase(executable);
        long deadline = SystemClock.elapsedRealtime() + (pars ? PARS_DETECT_MS : GAME_TIMEOUT_MS);
        ParsWowDiagnostics.record(appContext, "Waiting for WoW process detection; timeoutMs=" + (pars ? PARS_DETECT_MS : GAME_TIMEOUT_MS));
        while (running && ProcessScanner.findWowProcess() == null) {
            if (SystemClock.elapsedRealtime() > deadline) {
                if (pars) {
                    ParsWowDiagnostics.record(appContext, "Pars-WoW.exe process was not visible to scanner; continuing with session");
                    break;
                }
                bringSessionToFront();
                ParsWowDiagnostics.record(appContext, "Timed out waiting for WoW process");
                fail(appContext.getString(R.string.parswow_pg_timeout));
                return;
            }
            sleep(500);
        }
        if (!running) {
            ParsWowDiagnostics.record(appContext, "Launch worker stopped before game became visible");
            return;
        }

        bringSessionToFront();
        stage(OneButtonLauncher.Stage.RUNNING, appContext.getString(R.string.parswow_pg_running));
        ParsWowDiagnostics.record(appContext, "Game launch flow reached RUNNING");

        String password = SiteAuth.savedPassword(appContext);
        if (password != null) {
            ParsWowDiagnostics.record(appContext, "Starting optional automatic login (password not recorded)");
            GameAutoLogin.start(password, config.autoLoginDelaySeconds, (typed, detail) -> {
                if (!typed && detail != null) {
                    ParsWowDiagnostics.record(appContext, "Automatic login skipped: " + detail);
                    Log.i(TAG, "auto-login skipped: " + detail);
                }
            });
        }
    }

    private static XServerDisplayActivity liveSession() {
        XServerDisplayActivity session = XServerDisplayActivity.getActiveInstance();
        return session != null && session.isSessionActive() ? session : null;
    }

    private WinHandler waitForWinHandler(long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (running && SystemClock.elapsedRealtime() < deadline) {
            XServerDisplayActivity session = liveSession();
            WinHandler winHandler = session != null ? session.getWinHandler() : null;
            if (winHandler != null && winHandler.isReady()) return winHandler;
            sleep(500);
        }
        return null;
    }

    private void bringSessionToFront() {
        final XServerDisplayActivity session = liveSession();
        if (session == null || container == null) return;
        main.post(() -> {
            try {
                appContext.startActivity(ParsWowSessionLauncher.buildIntent(appContext, container, null));
                ParsWowDiagnostics.record(appContext, "Requested active XServer session to foreground");
            }
            catch (Exception e) {
                ParsWowDiagnostics.record(appContext, "Could not bring XServer session to foreground", e);
                Log.w(TAG, "could not bring the session to front", e);
            }
        });
    }

    private boolean launchOnMain(final File shortcut) {
        final boolean[] launched = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        main.post(() -> {
            try {
                launched[0] = ParsWowSessionLauncher.launch(appContext, container, shortcut);
            }
            catch (Throwable error) {
                ParsWowDiagnostics.record(appContext, "Exception while requesting XServer activity start", error);
            }
            finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                ParsWowDiagnostics.record(appContext, "Timed out waiting for main thread to request XServer activity");
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ParsWowDiagnostics.record(appContext, "Interrupted while waiting for XServer activity start", e);
        }
        return launched[0];
    }

    private void stage(final OneButtonLauncher.Stage stage, final String message) {
        ParsWowDiagnostics.record(appContext, "Launcher stage=" + stage + "; " + message);
        Log.i(TAG, "stage " + stage + ": " + message);
        if (listener != null) main.post(() -> {
            if (generation == GENERATION.get()) listener.onStage(stage, message, false);
        });
    }

    private void fail(final String message) {
        ParsWowDiagnostics.record(appContext, "Launcher FAILED: " + message);
        Log.w(TAG, "FAILED: " + message);
        if (listener != null) main.post(() -> {
            if (generation == GENERATION.get()) listener.onStage(OneButtonLauncher.Stage.FAILED, message, true);
        });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
