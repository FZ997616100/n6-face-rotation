package com.waf.n6facerotation;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.database.ContentObserver;
import android.database.Cursor;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserManager;
import android.util.Log;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Owns one motion listener and one bounded AON request at a time. */
public final class RotationController implements SensorEventListener {
    private static final String TAG = "N6FaceRotation";
    private static final int COMMAND = 393218;
    private static final int FLAT = 4;
    private static final int DIAGONAL_MARGIN_DEGREES = 10;
    private static final int ALIGNED_FACE_DEGREES = 15;
    private static final int MOTION_SETTLE_MS = 200;
    private static final int GYRO_PERIOD_US = 40_000;
    private static final double MIN_TURN_RAD = Math.toRadians(30);
    private static final long STILL_NANOS = 75_000_000L;
    private static final int UNKNOWN_DIRECTION = -1;
    private static volatile RotationController instance;
    private final Object displayRotation;
    private final Object display;
    private final Object service;
    private final Object windowLock;
    private final Context context;
    private final Handler worker;
    private SensorManager sensors;
    private Sensor orientation;
    private PowerManager power;
    private UserManager users;
    private volatile Config config = new Config(false, false, new HashSet<String>(), ConfigProvider.DEFAULT_WAIT_MS);
    private boolean configLoaded;
    private volatile int target = -1;
    private int manualUserRotation = -1;
    private volatile boolean available;
    private int appOrientation;
    private boolean homeRecentsLocked;
    // An app's fixed request yields only after a later motion produces a face.
    private boolean motionFaceOverride;
    private String motionFacePackage;
    private Object motionFaceOwner;
    private long orientationGeneration;
    private boolean nativeBaselinePending;
    private static final ThreadLocal<RotationDecision> rotationDecisions = new ThreadLocal<>();
    private static final ThreadLocal<CandidateDecision> candidateDecisions = new ThreadLocal<>();
    private boolean candidateMismatchLogged;
    private volatile long transitionTraceUntil;
    private int transitionTraceRemaining;
    private boolean monitoring;
    private int lastHardware = -1;
    private long lastSampleNanos, lastSpinNanos;
    private double turnRadians;
    private AonConnection connection;
    private IBinder aon;
    private Request request;
    private String lastGate;
    private String lastPackage;
    private final Runnable expire = this::expireRequest;

    private static final class RotationDecision {
        final XC_MethodHook.MethodHookParam invocation;
        final RotationDecision previous;
        final long generation;
        final int orientation;
        boolean policyPending = true;
        XC_MethodHook.MethodHookParam policyInvocation;
        boolean nativeBaseline;
        int nativeRotation = -1;
        RotationDecision(XC_MethodHook.MethodHookParam invocation, RotationDecision previous,
                long generation, int orientation) {
            this.invocation = invocation; this.previous = previous;
            this.generation = generation; this.orientation = orientation;
        }
    }

    private static final class Config {
        final boolean enabled, all;
        final Set<String> packages;
        final int waitMs;
        Config(boolean enabled, boolean all, Set<String> packages, int waitMs) {
            this.enabled = enabled; this.all = all; this.packages = packages;
            this.waitMs = ConfigProvider.normalizeWaitMs(waitMs);
        }
    }

    private static final class CandidateDecision {
        final XC_MethodHook.MethodHookParam invocation;
        final CandidateDecision previous;
        final RotationDecision parentDecision;
        final Object owner;
        boolean policyPending = true;
        XC_MethodHook.MethodHookParam policyInvocation;
        CandidateDecision(XC_MethodHook.MethodHookParam invocation, CandidateDecision previous,
                RotationDecision parentDecision, Object owner) {
            this.invocation = invocation; this.previous = previous;
            this.parentDecision = parentDecision; this.owner = owner;
        }
    }

    public static void install(ClassLoader loader) throws Throwable {
        Class<?> rotation = XposedHelpers.findClass("com.android.server.wm.DisplayRotation", loader);
        // The boot image may inline this policy into updateRotationUnchecked.
        java.lang.reflect.Method deopt = XposedBridge.class.getMethod("deoptimizeMethod", java.lang.reflect.Member.class);
        deopt.invoke(null, rotation.getDeclaredMethod("updateRotationUnchecked", boolean.class));
        deopt.invoke(null, rotation.getDeclaredMethod("freezeRotation", int.class, String.class));
        deopt.invoke(null, rotation.getDeclaredMethod("setRotationAtAngleIfAllowed", int.class, String.class));
        deopt.invoke(null, XposedHelpers.findClass("com.android.server.wm.WindowManagerService", loader)
                .getDeclaredMethod("setRotationAtAngleIfAllowed", int.class, String.class));
        Class<?> userController = XposedHelpers.findClass("com.android.server.am.UserController", loader);
        deopt.invoke(null, userController.getDeclaredMethod("handleMessage", android.os.Message.class));
        Class<?> activity = XposedHelpers.findClass("com.android.server.wm.ActivityRecord", loader);
        Class<?> displayContent = XposedHelpers.findClass("com.android.server.wm.DisplayContent", loader);
        deopt.invoke(null, displayContent.getDeclaredMethod("rotationForActivityInDifferentOrientation", activity));
        deopt.invoke(null, displayContent.getDeclaredMethod("handleTopActivityLaunchingInDifferentOrientation",
                activity, activity, boolean.class, int.class));
        deopt.invoke(null, displayContent.getDeclaredMethod("rotateInDifferentOrientationIfNeeded", activity));
        deopt.invoke(null, displayContent.getDeclaredMethod("setFixedRotationLaunchingApp", activity, int.class));
        Class<?> task = XposedHelpers.findClass("com.android.server.wm.Task", loader);
        Class<?> tasks = XposedHelpers.findClass("com.android.server.wm.ActivityTaskManagerService", loader);
        deopt.invoke(null, tasks.getDeclaredMethod("setLastResumedActivityUncheckLocked", activity, String.class));
        deopt.invoke(null, tasks.getDeclaredMethod("setFocusedTask", int.class, activity));
        deopt.invoke(null, activity.getDeclaredMethod("moveFocusableActivityToTop", String.class));
        deopt.invoke(null, XposedHelpers.findClass("com.android.server.wm.TaskFragment", loader)
                .getDeclaredMethod("resumeTopActivity", activity, android.app.ActivityOptions.class, boolean.class));
        deopt.invoke(null, XposedHelpers.findClass("com.android.server.wm.ActivityTaskManagerServiceExtImpl", loader)
                .getDeclaredMethod("taskFocusChanged", task, task, activity, String.class));
        Class<?> process = XposedHelpers.findClass("com.android.server.am.ProcessRecord", loader);
        Class<?> provider = XposedHelpers.findClass("com.android.server.am.ContentProviderRecord", loader);
        deopt.invoke(null, XposedHelpers.findClass("com.android.server.am.ContentProviderHelperExtImpl", loader)
                .getDeclaredMethod("interceptStartProvider", XposedHelpers.findClass("com.android.server.am.ActivityManagerService", loader),
                        android.content.pm.ProviderInfo.class, int.class, String.class, process, provider));
        XposedHelpers.findAndHookMethod("com.android.server.am.OplusAppStartupManager", loader, "shouldPreventStartProvider",
                process, provider, android.content.pm.ApplicationInfo.class, String.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if ((Integer) p.args[4] != 1000 || p.args[1] == null) return;
                ComponentName name = (ComponentName) XposedHelpers.getObjectField(p.args[1], "name");
                if (new ComponentName("com.waf.n6facerotation", "com.waf.n6facerotation.ConfigProvider").equals(name)) p.setResult(false);
            }
        });
        XposedHelpers.findAndHookMethod(userController, "finishUserUnlocked",
                XposedHelpers.findClass("com.android.server.am.UserState", loader), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                RotationController c = instance;
                if (c != null) c.worker.post(c::readConfig);
            }
        });
        XposedBridge.hookAllConstructors(rotation, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (instance != null || p.hasThrowable()) return;
                try {
                    Object dc = XposedHelpers.getObjectField(p.thisObject, "mDisplayContent");
                    if ((Integer) XposedHelpers.callMethod(dc, "getDisplayId") == 0) {
                        instance = new RotationController(p.thisObject);
                    }
                } catch (Throwable error) { logError("controller construction", error); }
            }
        });
        XposedHelpers.findAndHookMethod(rotation, "setUserRotation", int.class, int.class, String.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    // The unfolded taskbar identifies the click by a three-frame stack.
                    RotationController c = instance;
                    if (p.hasThrowable() || c == null || c.displayRotation != p.thisObject
                            || (Integer) p.args[0] != 1
                            || !("RotationButtonController#onRotateSuggestionClick".equals(p.args[2])
                            || (p.args[2] instanceof String && ((String) p.args[2]).matches(
                                    "com\\.android\\.systemui\\.shared\\.rotation\\.(?:RotationButtonController\\.a:\\d+ za\\.b|b\\.d:\\d+ yk9)\\.onClick:\\d+ android\\.view\\.View\\.performClick:\\d+\\s*")))) return;
                    int chosen = (Integer) p.args[1];
                    if (chosen >= 0 && chosen < 4) c.acceptManualRotation(chosen);
                } catch (Throwable error) { logError("manual rotation", error); }
            }
        });
        XposedHelpers.findAndHookMethod(rotation, "updateRotationUnchecked", boolean.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    RotationController c = instance;
                    if (c == null || c.displayRotation != p.thisObject) return;
                    synchronized (c.windowLock) {
                        // mLastOrientation can be -2 while a transition defers rotation.
                        int committed = XposedHelpers.getIntField(p.thisObject, "mCurrentAppOrientation");
                        boolean homeLocked = c.isHomeRecentsLocked(committed);
                        if (c.appOrientation != committed || c.homeRecentsLocked != homeLocked) {
                            boolean freeToFree = (allowsFaceRotation(c.appOrientation) || c.homeRecentsLocked)
                                    && (allowsFaceRotation(committed) || homeLocked);
                            c.appOrientation = committed;
                            c.homeRecentsLocked = homeLocked;
                            long generation = ++c.orientationGeneration;
                            c.manualUserRotation = -1;
                            c.clearMotionFaceOverride();
                            if (!freeToFree) {
                                c.target = -1;
                                c.nativeBaselinePending = allowsFaceRotation(committed);
                            }
                            c.worker.post(() -> {
                                c.resetSpin();
                                if (c.request != null && c.request.orientationGeneration < generation) c.cancelRequest();
                            });
                            Log.i(TAG, "orientation committed=" + committed + " actual="
                                    + XposedHelpers.getIntField(p.thisObject, "mRotation")
                                    + " baseline=" + c.nativeBaselinePending + " homeLocked=" + homeLocked);
                        }
                        rotationDecisions.set(new RotationDecision(p, rotationDecisions.get(),
                                c.orientationGeneration, committed));
                    }
                } catch (Throwable error) { logError("rotation commit", error); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                RotationDecision decision = rotationDecisions.get();
                if (decision == null || decision.invocation != p) return;
                try {
                    RotationController c = instance;
                    if (c == null || c.displayRotation != p.thisObject || p.hasThrowable()) return;
                    synchronized (c.windowLock) {
                        if (decision.nativeBaseline && decision.nativeRotation >= 0 && decision.nativeRotation < 4
                                && decision.generation == c.orientationGeneration
                                && XposedHelpers.getIntField(p.thisObject, "mCurrentAppOrientation") == decision.orientation
                                && XposedHelpers.getIntField(p.thisObject, "mLastOrientation") == decision.orientation
                                && XposedHelpers.getIntField(p.thisObject, "mRotation") == decision.nativeRotation) {
                            c.target = -1;
                            c.nativeBaselinePending = false;
                            Log.i(TAG, "orientation baseline committed=" + decision.orientation
                                    + " actual=" + decision.nativeRotation);
                        }
                    }
                } catch (Throwable error) { logError("rotation baseline", error); }
                finally {
                    if (decision.previous == null) rotationDecisions.remove();
                    else rotationDecisions.set(decision.previous);
                }
            }
        });
        XposedHelpers.findAndHookMethod(displayContent, "rotationForActivityInDifferentOrientation", activity, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                RotationController c = instance;
                if (c == null || c.display != p.thisObject) return;
                candidateDecisions.set(new CandidateDecision(p, candidateDecisions.get(),
                        rotationDecisions.get(), p.args[0]));
                c.traceCandidate(p.args[0], -99, -1, "enter");
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                CandidateDecision candidate = candidateDecisions.get();
                if (candidate == null || candidate.invocation != p) return;
                if (candidate.previous == null) candidateDecisions.remove();
                else candidateDecisions.set(candidate.previous);
            }
        });
        XposedBridge.hookAllMethods(displayContent, "setFixedRotationLaunchingApp", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                RotationController c = instance;
                if (c != null && c.display == p.thisObject) c.traceFixedRotation("setFixed", p.args);
            }
        });
        XposedBridge.hookAllMethods(displayContent, "setFixedRotationLaunchingAppUnchecked", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                RotationController c = instance;
                if (c != null && c.display == p.thisObject) c.traceFixedRotation("setUnchecked", p.args);
            }
        });
        XposedHelpers.findAndHookMethod(rotation, "rotationForOrientation", int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    RotationController c = instance;
                    if (c == null || c.displayRotation != p.thisObject) return;
                    RotationDecision decision = rotationDecisions.get();
                    CandidateDecision candidate = candidateDecisions.get();
                    if (candidate != null && candidate.parentDecision == decision) {
                        // A candidate query must not consume the display decision's permit.
                        if (candidate.policyPending) {
                            candidate.policyPending = false;
                            candidate.policyInvocation = p;
                        }
                        return;
                    }
                    if (decision == null || !decision.policyPending) return;
                    // Only the first query is the display decision. Later queries can build
                    // fixed transforms for background activities after mRotation is applied.
                    decision.policyPending = false;
                    decision.policyInvocation = p;
                    int requested = (Integer) p.args[0];
                    if (requested != decision.orientation || decision.generation != c.orientationGeneration) return;
                    decision.nativeBaseline = c.nativeBaselinePending && allowsFaceRotation(requested);
                    if (c.nativeBaselinePending) return;
                    if (c.allowed() && (allowsFaceRotation(requested) || (c.motionFaceOverride
                            && c.motionFaceOwner == c.focusedApp()
                            && java.util.Objects.equals(c.motionFacePackage, c.focusedPackage())))) {
                        if (c.manualUserRotation >= 0) {
                            int mode = XposedHelpers.getIntField(p.thisObject, "mUserRotationMode");
                            if (mode != 1) c.manualUserRotation = -1;
                            else if (XposedHelpers.getIntField(p.thisObject, "mUserRotation") == c.manualUserRotation) {
                                // The setting is asynchronous; keep yielding until the chosen rotation is applied.
                                if (XposedHelpers.getIntField(p.thisObject, "mRotation") != c.manualUserRotation) return;
                                c.manualUserRotation = -1;
                            }
                        }
                        if (c.target >= 0) p.setResult(c.target);
                        else if (XposedHelpers.getIntField(p.thisObject, "mUserRotationMode") == 1) {
                            // Losing a face must not restore the lock from before the face-driven turn.
                            // Read the live mode so enabling auto-rotate releases this hold immediately.
                            p.setResult(XposedHelpers.getIntField(p.thisObject, "mRotation"));
                        }
                    }
                } catch (Throwable error) { logError("rotation policy", error); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    RotationController c = instance;
                    if (c == null || c.displayRotation != p.thisObject || p.hasThrowable()) return;
                    RotationDecision decision = rotationDecisions.get();
                    CandidateDecision candidate = candidateDecisions.get();
                    if (candidate != null && candidate.parentDecision == decision && candidate.policyInvocation == p) {
                        synchronized (c.windowLock) {
                            int requested = (Integer) p.args[0];
                            int nativeRotation = (Integer) p.getResult();
                            c.traceTransition("query request=" + requested + " native=" + nativeRotation);
                            int desired = c.candidateRotation(candidate.owner, requested);
                            if (desired >= 0 && nativeRotation != desired) {
                                p.setResult(desired);
                                if (!c.candidateMismatchLogged) {
                                    c.candidateMismatchLogged = true;
                                    int type = (Integer) XposedHelpers.callMethod(candidate.owner, "getActivityType");
                                    Log.i(TAG, "candidate request=" + requested + " native=" + nativeRotation
                                            + " desired=" + desired + " actual=" + XposedHelpers.getIntField(p.thisObject, "mRotation")
                                            + " isHome=" + (type == 2 || type == 3));
                                }
                            }
                        }
                        return;
                    }
                    if (decision != null && decision.policyInvocation == p && decision.nativeBaseline) {
                        decision.nativeRotation = (Integer) p.getResult();
                    }
                } catch (Throwable error) { logError("candidate rotation", error); }
            }
        });
        XposedHelpers.findAndHookMethod("com.android.server.wm.WindowManagerService", loader, "systemReady", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                RotationController c = instance;
                if (c != null) c.worker.post(c::start);
            }
        });
        XposedHelpers.findAndHookMethod("com.android.server.wm.DisplayContent", loader, "setFocusedApp",
                XposedHelpers.findClass("com.android.server.wm.ActivityRecord", loader), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                RotationController c = instance;
                if (c != null && c.display == p.thisObject && !p.hasThrowable() && Boolean.TRUE.equals(p.getResult())) {
                    try { c.onFocusedAppChanged(p.args[0]); }
                    catch (Throwable error) { logError("focus change", error); }
                }
            }
        });
        Log.i(TAG, "0.4.20 independent rotation hooks installed");
        XposedBridge.log("N6FaceRotation 0.4.20 independent rotation hooks installed");
    }

    private void onFocusedAppChanged(Object focused) {
        final long generation;
        final boolean fixed, hadFixedFace;
        synchronized (windowLock) {
            if (focused != focusedApp()) return;
            // A different Activity can keep the same committed orientation, including within one package.
            fixed = !allowsFaceRotation(appOrientation) && canRecognizeMotion();
            generation = fixed ? ++orientationGeneration : -1;
            hadFixedFace = fixed && motionFaceOverride;
            if (fixed) {
                clearMotionFaceOverride();
                target = -1;
            }
        }
        worker.post(() -> {
            if (fixed) resetSpin();
            if (request != null && request.orientationGeneration < generation) cancelRequest();
            if (users != null && !configLoaded && users.isUserUnlocked()) readConfig();
            else refresh();
            if (!hadFixedFace || focused == null) return;
            try {
                synchronized (windowLock) {
                    if (generation != orientationGeneration || focused != focusedApp() || motionFaceOverride
                            || !allowed()
                            || (Integer) XposedHelpers.callMethod(focused, "getOverrideOrientation") != appOrientation
                            || (appOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED && isHomeOrRecents(focused))) return;
                }
                // DisplayRotation can skip recalculation when the next Activity requests the same value.
                applyRotation();
            } catch (Throwable error) { logError("fixed focus rotation", error); }
        });
    }

    private void clearMotionFaceOverride() {
        motionFaceOverride = false;
        motionFacePackage = null;
        motionFaceOwner = null;
    }

    private void acceptManualRotation(int chosen) {
        final long generation;
        synchronized (windowLock) {
            if (!allowed()) return;
            target = -1;
            clearMotionFaceOverride();
            manualUserRotation = chosen;
            generation = ++orientationGeneration;
        }
        worker.post(() -> {
            resetSpin();
            if (request != null && request.orientationGeneration < generation) cancelRequest();
            synchronized (windowLock) {
                if (orientationGeneration != generation || manualUserRotation != chosen) return;
            }
            // Selecting the already-saved lock angle need not produce a Settings notification.
            Log.i(TAG, "manual rotation chosen=" + chosen);
            applyRotation();
        });
    }

    private RotationController(Object rotation) {
        displayRotation = rotation;
        appOrientation = XposedHelpers.getIntField(rotation, "mCurrentAppOrientation");
        display = XposedHelpers.getObjectField(rotation, "mDisplayContent");
        homeRecentsLocked = isHomeRecentsLocked(appOrientation);
        service = XposedHelpers.getObjectField(rotation, "mService");
        windowLock = XposedHelpers.getObjectField(rotation, "mLock");
        context = (Context) XposedHelpers.getObjectField(rotation, "mContext");
        HandlerThread thread = new HandlerThread("N6FaceRotation");
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    private void start() {
        sensors = context.getSystemService(SensorManager.class);
        orientation = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (orientation == null) orientation = sensors.getDefaultSensor(27);
        power = context.getSystemService(PowerManager.class);
        users = context.getSystemService(UserManager.class);
        context.getContentResolver().registerContentObserver(ConfigProvider.CONFIG_URI, false,
                new ContentObserver(worker) { @Override public void onChange(boolean self) { readConfig(); } });
        IntentFilter state = new IntentFilter(Intent.ACTION_SCREEN_ON);
        state.addAction(Intent.ACTION_SCREEN_OFF);
        state.addAction(Intent.ACTION_USER_PRESENT);
        state.addAction(Intent.ACTION_USER_UNLOCKED);
        state.addAction(Intent.ACTION_BOOT_COMPLETED);
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                Log.i(TAG, "state event=" + i.getAction() + " unlocked=" + users.isUserUnlocked());
                readConfig();
            }
        }, state, null, worker, Context.RECEIVER_EXPORTED);
        // Explicit shell-only diagnostics use the production sensor/request/application path.
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (i.getBooleanExtra("transition_trace", false)) {
                    synchronized (windowLock) {
                        transitionTraceRemaining = 240;
                        transitionTraceUntil = SystemClock.uptimeMillis() + 10000L;
                    }
                    Log.i(TAG, "transition trace enabled durationMs=10000 limit=240");
                }
                String snapshot;
                synchronized (windowLock) {
                    snapshot = "0.4.20 enabled=" + config.enabled + " global=" + config.all + " waitMs=" + config.waitMs + " available=" + available
                            + " monitoring=" + monitoring + " sensor=" + (orientation == null ? -1 : orientation.getType())
                            + " userUnlocked=" + users.isUserUnlocked()
                            + " interactive=" + power.isInteractive() + " keyguard=" + XposedHelpers.callMethod(service, "isKeyguardLocked")
                            + " package=" + focusedPackage() + " target=" + target + " manual=" + manualUserRotation + " hardware=" + lastHardware
                            + " committed=" + appOrientation + " actual=" + XposedHelpers.getIntField(displayRotation, "mRotation")
                            + " baseline=" + nativeBaselinePending
                            + " homeLocked=" + homeRecentsLocked + " aonReady=" + (aon != null)
                            + " requestWaitMs=" + (request == null ? -1 : request.waitMs)
                            + " remainingMs=" + (request == null ? -1 : Math.max(0L, request.deadline - SystemClock.uptimeMillis()));
                }
                setResultData(snapshot);
                Log.i(TAG, "STATUS " + snapshot);
                int hardware = i.getIntExtra("hardware", -1);
                int angle = i.getIntExtra("angle", -2);
                if (hardware >= 0 && hardware < 4 && angle >= -1 && angle < 360) {
                    boolean real = i.getBooleanExtra("real", false);
                    Log.i(TAG, "TEST " + (real ? "real-AON" : "synthetic") + " hardware=" + hardware + " angle=" + angle);
                    beginRequest(hardware, real ? null : angle);
                }
            }
        }, new IntentFilter("com.waf.n6facerotation.TEST"), "android.permission.DUMP", worker, Context.RECEIVER_EXPORTED);
        readConfig();
        Log.i(TAG, "controller ready orientationSensor=" + (orientation == null ? "missing" : orientation.getName()));
    }

    private void readConfig() {
        if (!users.isUserUnlocked()) { refresh(); return; }
        try (Cursor cursor = context.getContentResolver().query(ConfigProvider.CONFIG_URI, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int waitColumn = cursor.getColumnIndex("wait_ms");
                Config next = new Config(cursor.getInt(0) == 1, cursor.getInt(2) == 1,
                        new HashSet<>(Arrays.asList(cursor.getString(1).split("\n"))),
                        waitColumn >= 0 ? cursor.getInt(waitColumn) : ConfigProvider.DEFAULT_WAIT_MS);
                config = next;
                configLoaded = true;
                Log.i(TAG, "config read enabled=" + config.enabled + " global=" + config.all
                        + " waitMs=" + config.waitMs);
            }
        } catch (Throwable error) { logError("configuration read", error); }
        refresh();
    }

    // The caller already holds the window lock when this is used by the policy hook.
    private boolean allowed() {
        Config value = config;
        if (!value.enabled || !available) return false;
        String packageName = focusedPackage();
        if (packageName == null) return false;
        return value.all || value.packages.contains(packageName);
    }

    private Object focusedApp() {
        return XposedHelpers.getObjectField(display, "mFocusedApp");
    }

    private String focusedPackage() {
        Object app = focusedApp();
        return app == null ? null : (String) XposedHelpers.getObjectField(app, "packageName");
    }

    private boolean allowedFromWorker() {
        synchronized (windowLock) { return allowed(); }
    }

    private static boolean allowsFaceRotation(int requested) {
        switch (requested) {
            case ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED:
            case ActivityInfo.SCREEN_ORIENTATION_USER:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR:
            case ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR:
            case ActivityInfo.SCREEN_ORIENTATION_FULL_USER:
                return true;
            default:
                return false;
        }
    }

    private boolean isHomeRecentsLocked(int committed) {
        if (committed != ActivityInfo.SCREEN_ORIENTATION_LOCKED) return false;
        // The native getter resolves the deepest source through display-area wrappers.
        return isHomeOrRecents(XposedHelpers.callMethod(display, "getLastOrientationSourceApp"));
    }

    private static boolean isHomeOrRecents(Object activity) {
        if (activity == null) return false;
        int type = (Integer) XposedHelpers.callMethod(activity, "getActivityType");
        return type == 2 || type == 3;
    }

    private boolean canRecognizeMotion() {
        if (allowsFaceRotation(appOrientation)) return true;
        switch (appOrientation) {
            case 0: case 1: case 6: case 7: case 8: case 9: case 11: case 12:
                return true;
            case ActivityInfo.SCREEN_ORIENTATION_LOCKED:
                return !homeRecentsLocked;
            default:
                return false;
        }
    }

    private int candidateRotation(Object owner, int requested) {
        if (owner == null) return candidateResult(owner, requested, -1, "no-owner");
        if (!allowed()) return candidateResult(owner, requested, -1, "inactive");
        if (nativeBaselinePending) return candidateResult(owner, requested, -1, "baseline");
        if (manualUserRotation >= 0) return candidateResult(owner, requested, -1, "manual");
        if (!(allowsFaceRotation(appOrientation) || homeRecentsLocked))
            return candidateResult(owner, requested, -1, "committed-fixed");
        if (!allowsFaceRotation(requested)) return candidateResult(owner, requested, -1, "effective-fixed");
        int type = (Integer) XposedHelpers.callMethod(owner, "getActivityType");
        boolean home = type == 2 || type == 3;
        int ownerOrientation = (Integer) XposedHelpers.callMethod(owner, "getOverrideOrientation");
        // The framework can resolve Home's BEHIND request to the foreground page
        // before this query. Only that resolved free direction is eligible.
        if (!allowsFaceRotation(ownerOrientation)
                && !(home && ownerOrientation == ActivityInfo.SCREEN_ORIENTATION_BEHIND))
            return candidateResult(owner, requested, -1, "owner-fixed");
        Config value = config;
        String packageName = (String) XposedHelpers.getObjectField(owner, "packageName");
        if (!value.all && !value.packages.contains(packageName)) return candidateResult(owner, requested, -1, "scope");
        // Recents prepares HOME behind the foreground app before changing focus.
        // Its BEHIND request has already been resolved to the free direction above.
        boolean preparingHomeBehind = type == 2 && ownerOrientation == ActivityInfo.SCREEN_ORIENTATION_BEHIND;
        if (owner != XposedHelpers.getObjectField(display, "mFocusedApp") && !preparingHomeBehind) {
            if (!home) return candidateResult(owner, requested, -1, "background");
            Object source = XposedHelpers.callMethod(display, "getLastOrientationSourceApp");
            if (owner != source && !Boolean.TRUE.equals(XposedHelpers.callMethod(
                    XposedHelpers.getObjectField(display, "mDisplayContentExt"), "isLauncherTopRunning", owner)))
                return candidateResult(owner, requested, -1, "unverified-home");
        }
        if (target >= 0) return candidateResult(owner, requested, target, "target");
        if (XposedHelpers.getIntField(displayRotation, "mUserRotationMode") == 1)
            return candidateResult(owner, requested, XposedHelpers.getIntField(displayRotation, "mRotation"), "hold");
        return candidateResult(owner, requested, -1, "native-auto");
    }

    private int candidateResult(Object owner, int requested, int desired, String reason) {
        traceCandidate(owner, requested, desired, reason);
        return desired;
    }

    private void traceCandidate(Object owner, int requested, int desired, String reason) {
        if (SystemClock.uptimeMillis() >= transitionTraceUntil) return;
        try {
            int type = owner == null ? -1 : (Integer) XposedHelpers.callMethod(owner, "getActivityType");
            int override = owner == null ? -99 : (Integer) XposedHelpers.callMethod(owner, "getOverrideOrientation");
            Object source = XposedHelpers.callMethod(display, "getLastOrientationSourceApp");
            boolean focus = owner != null && owner == XposedHelpers.getObjectField(display, "mFocusedApp");
            boolean top = owner != null && Boolean.TRUE.equals(XposedHelpers.callMethod(
                    XposedHelpers.getObjectField(display, "mDisplayContentExt"), "isLauncherTopRunning", owner));
            traceTransition("candidate reason=" + reason + " request=" + requested + " desired=" + desired
                    + " ownerOverride=" + override + " type=" + type + " focus=" + focus
                    + " source=" + (owner != null && owner == source) + " top=" + top
                    + " committed=" + appOrientation + " actual=" + XposedHelpers.getIntField(displayRotation, "mRotation"));
        } catch (Throwable error) { traceTransition("candidate unavailable=" + error.getClass().getSimpleName()); }
    }

    private void traceFixedRotation(String method, Object[] args) {
        if (SystemClock.uptimeMillis() >= transitionTraceUntil) return;
        try {
            Object owner = args[0];
            int type = owner == null ? -1 : (Integer) XposedHelpers.callMethod(owner, "getActivityType");
            int rotation = args.length > 1 ? (Integer) args[1] : -1;
            StringBuilder callers = new StringBuilder();
            int count = 0;
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                if (!frame.getClassName().startsWith("com.android.server.")) continue;
                if (count++ > 0) callers.append(",");
                callers.append(frame.getClassName()).append("#").append(frame.getMethodName());
                if (count == 8) break;
            }
            traceTransition(method + " rotation=" + rotation + " isHome=" + (type == 2 || type == 3)
                    + " actual=" + XposedHelpers.getIntField(displayRotation, "mRotation") + " callers=" + callers);
        } catch (Throwable error) { traceTransition(method + " unavailable=" + error.getClass().getSimpleName()); }
    }

    private void traceTransition(String message) {
        if (SystemClock.uptimeMillis() >= transitionTraceUntil) return;
        synchronized (windowLock) {
            if (SystemClock.uptimeMillis() >= transitionTraceUntil || transitionTraceRemaining <= 0) return;
            transitionTraceRemaining--;
            Log.i(TAG, "TRANSITION " + message);
        }
    }

    private void refresh() {
        if (power == null) return;
        try {
            available = power.isInteractive() && !(Boolean) XposedHelpers.callMethod(service, "isKeyguardLocked") && users.isUserUnlocked();
            String packageName;
            synchronized (windowLock) { packageName = focusedPackage(); }
            if (!java.util.Objects.equals(packageName, lastPackage)) {
                lastPackage = packageName;
                resetSpin();
                synchronized (windowLock) {
                    manualUserRotation = -1;
                    if (motionFaceOverride) { target = -1; clearMotionFaceOverride(); }
                }
                cancelRequest();
            }
            boolean allow = allowedFromWorker();
            String gate = "enabled=" + config.enabled + " global=" + config.all + " allowed=" + allow;
            if (!gate.equals(lastGate)) { lastGate = gate; Log.i(TAG, "controller gate " + gate); }
            if (allow && !monitoring && orientation != null) {
                synchronized (windowLock) { target = XposedHelpers.getIntField(displayRotation, "mRotation"); }
                lastHardware = -1;
                int interval = orientation.getType() == Sensor.TYPE_GYROSCOPE ? GYRO_PERIOD_US : SensorManager.SENSOR_DELAY_NORMAL;
                monitoring = sensors.registerListener(this, orientation, interval, worker);
                Log.i(TAG, "orientation monitor=" + monitoring + " sensor=" + orientation.getType() + " hold=" + target);
            } else if (!allow) {
                boolean wasActive = monitoring || target >= 0;
                if (monitoring) sensors.unregisterListener(this);
                monitoring = false;
                resetSpin();
                lastHardware = -1;
                target = -1;
                synchronized (windowLock) { manualUserRotation = -1; clearMotionFaceOverride(); }
                cancelRequest();
                unbind();
                if (wasActive) applyRotation();
            }
            if (allow && monitoring && aon == null && connection == null) bindAon();
        } catch (Throwable error) { logError("scope refresh", error); }
    }

    @Override public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            if (monitoring) onSpin(event.timestamp, event.values[2]);
            return;
        }
        // Only devices without a gyroscope use the old orientation listener.
        int hardware = (int) event.values[0];
        if (hardware == FLAT) {
            if (lastHardware == -1) lastHardware = FLAT;
            // A pending frame describes the turn before the phone was laid down.
            if (request != null) finish(request, null, "flat");
            return;
        }
        if (hardware < 0 || hardware > 3 || hardware == lastHardware) return;
        int previous = lastHardware;
        lastHardware = hardware;
        if (previous == -1) { Log.i(TAG, "orientation baseline=" + hardware); return; }
        if (!allowedFromWorker()) { refresh(); return; }
        Log.i(TAG, "phone moved " + previous + "->" + hardware);
        beginRequest(hardware, null, event.timestamp);
    }

    private void resetSpin() {
        lastSpinNanos = lastSampleNanos = 0;
        turnRadians = 0;
    }

    private void onSpin(long now, float rate) {
        long dt = now - lastSampleNanos;
        lastSampleNanos = now;
        if (dt <= 0 || dt > 250_000_000L || !Float.isFinite(rate)) {
            turnRadians = 0;
            lastSpinNanos = 0;
            return;
        }
        // Z is perpendicular to the display even when the phone lies flat.
        // Integrate signed motion so back-and-forth hand jitter cancels out.
        if (Math.abs(rate) >= 0.20f) {
            lastSpinNanos = now;
            turnRadians += rate * (dt * 1e-9);
            if (request != null && Math.abs(turnRadians) >= MIN_TURN_RAD) cancelRequest();
            return;
        }
        if (lastSpinNanos == 0 || now - lastSpinNanos < STILL_NANOS) return;
        double turn = turnRadians;
        long end = lastSpinNanos;
        lastSpinNanos = 0;
        turnRadians = 0;
        if (Math.abs(turn) < MIN_TURN_RAD) return;
        Log.i(TAG, "gyro turn degrees=" + Math.round(Math.toDegrees(turn)));
        // A relative turn has no absolute portrait/landscape direction.
        beginRequest(UNKNOWN_DIRECTION, null, end);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private void beginRequest(int hardware, Integer syntheticAngle) {
        // A diagnostic request has no physical turn timestamp.
        beginRequest(hardware, syntheticAngle, 0L);
    }

    private void beginRequest(int hardware, Integer syntheticAngle, long motionAtNanos) {
        try {
            if (!allowedFromWorker()) { refresh(); return; }
            cancelRequest();
            synchronized (windowLock) {
                if (nativeBaselinePending) { target = -1; return; }
                if (!canRecognizeMotion()) {
                    if (!homeRecentsLocked) target = -1;
                    return;
                }
                manualUserRotation = -1;
                target = XposedHelpers.getIntField(displayRotation, "mRotation");
                Object fixedOwner = allowsFaceRotation(appOrientation) ? null : focusedApp();
                request = new Request(hardware, focusedPackage(), fixedOwner, orientationGeneration, config.waitMs, motionAtNanos);
            }
            if (syntheticAngle != null) {
                Request test = request;
                worker.postDelayed(() -> finish(test, syntheticAngle >= 0 ? syntheticAngle : null, "synthetic"), 80L);
            } else {
                worker.postDelayed(expire, Math.max(0L, request.deadline - SystemClock.uptimeMillis()));
                if (aon != null) startRequest();
                else {
                    if (!bindAon()) finish(request, null, "bind-failed");
                    else if (SystemClock.uptimeMillis() >= request.deadline) finish(request, null, "timeout");
                }
            }
        } catch (Throwable error) { logError("begin recognition", error); finish(request, null, "error"); }
    }

    private boolean bindAon() {
        if (connection != null) return true;
        AonConnection pending = new AonConnection();
        Intent intent = new Intent().setComponent(new ComponentName("com.aiunit.aon", "com.aiunit.aon.AONService"));
        if (!context.bindService(intent, pending, Context.BIND_AUTO_CREATE)) return false;
        connection = pending;
        return true;
    }

    private final class AonConnection implements ServiceConnection {
        private final long boundAt = SystemClock.uptimeMillis();

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            worker.post(() -> {
                if (connection != this) return;
                aon = binder;
                Log.i(TAG, "AON connected bindMs=" + (SystemClock.uptimeMillis() - boundAt));
                if (request != null) startRequest();
            });
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            worker.post(() -> {
                if (connection != this) return;
                aon = null;
                finish(request, null, "disconnected");
                // Android can reconnect the existing binding.
            });
        }

        @Override public void onNullBinding(ComponentName name) { failed("null-binding"); }
        @Override public void onBindingDied(ComponentName name) { failed("binding-died"); }

        private void failed(String reason) {
            worker.post(() -> {
                if (connection != this) return;
                finish(request, null, reason);
                unbind();
            });
        }
    }

    private void startRequest() {
        Request current = request;
        if (current == null || current.registered) return;
        if (!allowedFromWorker()) { refresh(); return; }
        if (!requestOrientationCurrent(current)) { cancelRequest(); return; }
        if (SystemClock.uptimeMillis() >= current.deadline) { finish(current, null, "timeout"); return; }
        try {
            long readyAt = SystemClock.uptimeMillis();
            int registration = serviceCall(aon, 5, current.listener);
            current.registered = registration == 0;
            if (!current.registered) { finish(current, null, "register=" + registration); return; }
            if (SystemClock.uptimeMillis() >= current.deadline) { finish(current, null, "timeout"); return; }
            if (!requestOrientationCurrent(current)) { cancelRequest(); return; }
            current.startAttempted = true;
            long startAt = SystemClock.uptimeMillis();
            int start = serviceCall(aon, 3, null);
            long remaining = current.deadline - SystemClock.uptimeMillis();
            Log.i(TAG, "recognition start=" + start + " hardware=" + current.hardware
                    + " waitMs=" + current.waitMs + " remainingMs=" + Math.max(0L, remaining)
                    + " connectionWaitMs=" + (readyAt - current.startedAt)
                    + " registrationMs=" + (startAt - readyAt)
                    + " startMs=" + (current.deadline - remaining - startAt));
            if (remaining <= 0) { finish(current, null, "timeout"); return; }
            if (start != 0) { finish(current, null, "start=" + start); return; }
            worker.removeCallbacks(expire);
            worker.postDelayed(expire, Math.max(0L, current.deadline - SystemClock.uptimeMillis()));
        } catch (Throwable error) { logError("AON start", error); finish(current, null, "start-error"); }
    }

    private boolean requestOrientationCurrent(Request current) {
        synchronized (windowLock) {
            return current.orientationGeneration == orientationGeneration
                    && current.matchesFocus()
                    && canRecognizeMotion() && !nativeBaselinePending;
        }
    }

    private void expireRequest() {
        Request current = request;
        if (current == null) return;
        finish(current, null, "timeout");
    }

    private final class Request {
        final int hardware;
        final String packageName;
        final Object fixedOwner;
        final long orientationGeneration;
        final int waitMs;
        final long startedAt, deadline;
        final long motionAtNanos;
        boolean registered, startAttempted;
        int pendingDirection = -1;
        final Binder listener = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString("com.aiunit.aon.utils.IAONEventListener"); return true; }
                if (code == 1 || code == 2) {
                    data.enforceInterface("com.aiunit.aon.utils.IAONEventListener");
                    if (code == 1) {
                        int type = data.readInt(), angle = data.readInt();
                        if (type == COMMAND) {
                            // Sensor timestamps use elapsed realtime. Exclude time in the worker queue.
                            long receivedAtNanos = SystemClock.elapsedRealtimeNanos();
                            worker.post(() -> onFaceSample(Request.this, angle, receivedAtNanos));
                        }
                    }
                    if (reply != null) { reply.writeNoException(); if (code == 2) reply.writeInt(0); }
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
        Request(int hardware, String packageName, Object fixedOwner, long orientationGeneration, int waitMs,
                long motionAtNanos) {
            this.hardware = hardware; this.packageName = packageName; this.fixedOwner = fixedOwner;
            this.orientationGeneration = orientationGeneration;
            this.waitMs = waitMs;
            this.motionAtNanos = motionAtNanos;
            startedAt = SystemClock.uptimeMillis();
            deadline = startedAt + waitMs;
        }

        boolean matchesFocus() {
            return (fixedOwner == null || fixedOwner == focusedApp())
                    && java.util.Objects.equals(packageName, focusedPackage());
        }
    }

    private void onFaceSample(Request current, int angle, long receivedAtNanos) {
        if (current != request) return;
        if (angle < 0 || angle >= 360) {
            current.pendingDirection = -1;
            return;
        }
        int offset = (angle + 45) % 90 - 45;
        int direction = ((angle + 45) / 90) % 4;
        // Adjacent quadrants can alternate while the phone passes through a diagonal.
        if (Math.abs(offset) >= 45 - DIAGONAL_MARGIN_DEGREES) {
            current.pendingDirection = -1;
            return;
        }
        // Even a well-aligned first sample can be from the previous pose. Keep
        // sampling for one AON frame interval when the preset allows it.
        long ageNanos = receivedAtNanos - current.motionAtNanos;
        if (current.waitMs > MOTION_SETTLE_MS && current.motionAtNanos > 0
                && ageNanos < MOTION_SETTLE_MS * 1_000_000L) {
            current.pendingDirection = direction;
            Log.i(TAG, "early face pending hardware=" + current.hardware + " direction=" + direction
                    + " ageMs=" + ageNanos / 1_000_000L);
            return;
        }
        // A clearly aligned face can override gravity, including when lying down.
        if (direction != target && direction != current.hardware && Math.abs(offset) > ALIGNED_FACE_DEGREES
                && direction != current.pendingDirection) {
            current.pendingDirection = direction;
            Log.i(TAG, "awaiting face confirmation hardware=" + current.hardware + " direction=" + direction);
            return;
        }
        finish(current, angle, "face");
    }

    private void finish(Request current, Integer angle, String reason) {
        if (current == null || current != request) return;
        // Binder callbacks can reach the worker after the request budget has elapsed.
        if ("face".equals(reason) && SystemClock.uptimeMillis() >= current.deadline) {
            angle = null;
            reason = "timeout";
        }
        // Without a face, the policy hook holds the current screen only while auto-rotate is off.
        int result = angle == null ? -1 : ((angle + 45) / 90) % 4;
        cancelRequest();
        try {
            if (!allowedFromWorker()) { refresh(); return; }
            boolean needsUpdate;
            synchronized (windowLock) {
                if (!current.matchesFocus()) { worker.post(this::refresh); return; }
                if (current.orientationGeneration != orientationGeneration) return;
                if (result >= 0 && !allowsFaceRotation(appOrientation)) {
                    motionFaceOverride = true;
                    motionFacePackage = current.packageName;
                    motionFaceOwner = current.fixedOwner;
                }
                target = result;
                // Preserve native fallback and let the framework reevaluate any ongoing transition.
                needsUpdate = result < 0 || result != XposedHelpers.getIntField(displayRotation, "mRotation")
                        || !allowsFaceRotation(appOrientation)
                        || appOrientation != XposedHelpers.getIntField(displayRotation, "mLastOrientation")
                        || XposedHelpers.getIntField(displayRotation, "mDeferredRotationPauseCount") != 0
                        || (Boolean) XposedHelpers.callMethod(display, "inTransition");
            }
            Log.i(TAG, "rotation decision reason=" + reason + " hardware=" + current.hardware + " face=" + angle
                    + " target=" + target + " waitMs=" + current.waitMs
                    + " elapsedMs=" + (SystemClock.uptimeMillis() - current.startedAt));
            if (needsUpdate) applyRotation();
        } catch (Throwable error) { logError("rotation result", error); }
    }

    private void cancelRequest() {
        worker.removeCallbacks(expire);
        Request old = request;
        request = null;
        if (old == null || aon == null) return;
        if (old.startAttempted) try { Log.i(TAG, "recognition stop=" + serviceCall(aon, 4, null)); }
            catch (Throwable error) { logError("AON stop", error); }
        if (old.registered) try { Log.i(TAG, "recognition unregister=" + serviceCall(aon, 6, old.listener)); }
            catch (Throwable error) { logError("AON unregister", error); }
    }

    private void unbind() {
        AonConnection active = connection;
        connection = null;
        aon = null;
        if (active != null) {
            try { context.unbindService(active); } catch (Throwable error) { logError("AON unbind", error); }
        }
    }

    private void applyRotation() {
        XposedHelpers.callMethod(service, "updateRotation", false, false);
        synchronized (windowLock) { Log.i(TAG, "display applied=" + XposedHelpers.getIntField(displayRotation, "mRotation") + " target=" + target); }
    }

    private static int serviceCall(IBinder binder, int code, IBinder listener) throws RemoteException {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("com.aiunit.aon.utils.IAONService");
            if (code == 5 || code == 6) data.writeStrongBinder(listener);
            data.writeInt(COMMAND);
            if (!binder.transact(code, data, reply, 0)) throw new RemoteException("unsupported AON transaction");
            reply.readException();
            return reply.readInt();
        } finally { reply.recycle(); data.recycle(); }
    }

    private static void logError(String action, Throwable error) {
        Log.i(TAG, action + " failed " + error.getClass().getSimpleName(), error);
    }
}
