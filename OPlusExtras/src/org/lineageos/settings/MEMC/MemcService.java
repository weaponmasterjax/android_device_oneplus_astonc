package org.lineageos.settings.memc;

import android.app.ActivityTaskManager;
import android.app.ActivityTaskManager.RootTaskInfo;
import android.app.IActivityTaskManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;

import org.lineageos.settings.R;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class MemcService extends Service {

    private static final String TAG = "MemcService";
    private static final String CHANNEL_ID = "memc_service_channel";
    private static final int NOTIFICATION_ID = 1001;

    private String mPreviousApp = null;
    private boolean mConfigActive = false;
    private MemcUtils mMemcUtils;
    private IActivityTaskManager mActivityTaskManager;
    private KeyguardManager mKeyguardManager;
    private NotificationManager mNotificationManager;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private Future<?> mCurrentConfigTask;

    private final BroadcastReceiver mIntentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent != null ? intent.getAction() : null;
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                mHandler.removeCallbacksAndMessages(null);
                applyConfig("");
                mPreviousApp = "";
            } else if (Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) {
                mPreviousApp = null;
                checkForegroundApp();
                if (Intent.ACTION_USER_PRESENT.equals(action)) {
                    mHandler.removeCallbacks(mCheckTaskRunnable);
                    mHandler.postDelayed(mCheckTaskRunnable, 250);
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mKeyguardManager = getSystemService(KeyguardManager.class);
        mNotificationManager = getSystemService(NotificationManager.class);
        createNotificationChannel();

        mMemcUtils = new MemcUtils(this);

        try {
            mActivityTaskManager = ActivityTaskManager.getService();
            mActivityTaskManager.registerTaskStackListener(mTaskListener);
        } catch (RemoteException e) {
            // ignore
        }

        registerReceiver();
        applyConfig("");
        mPreviousApp = "";
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        mHandler.removeCallbacksAndMessages(null);
        try {
            if (mActivityTaskManager != null) {
                mActivityTaskManager.unregisterTaskStackListener(mTaskListener);
            }
        } catch (Exception e) {
            // ignore
        }
        try {
            unregisterReceiver(mIntentReceiver);
        } catch (Exception e) {
            // ignore
        }
        if (mCurrentConfigTask != null) {
            mCurrentConfigTask.cancel(true);
        }
        mExecutor.shutdownNow();
        try {
            mExecutor.awaitTermination(50, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        mMemcUtils.executeDefaultConfigAsync();
        mConfigActive = false;
        hideNotification();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void registerReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(mIntentReceiver, filter);
    }

    private synchronized void applyConfig(final String packageName) {
        if (mExecutor.isShutdown()) {
            return;
        }
        boolean currHasConfig = packageName != null && mMemcUtils.hasPackageConfig(packageName);

        if (mPreviousApp != null && !mConfigActive && !currHasConfig) {
            return;
        }

        if (mCurrentConfigTask != null && !mCurrentConfigTask.isDone()) {
            mCurrentConfigTask.cancel(true);
        }

        if (currHasConfig) {
            mConfigActive = true;
            showNotification(packageName);
            mCurrentConfigTask = mExecutor.submit(() -> mMemcUtils.executeConfig(packageName));
        } else {
            mConfigActive = false;
            hideNotification();
            mCurrentConfigTask = mExecutor.submit(() -> mMemcUtils.executeDefaultConfig());
        }
    }

    private void createNotificationChannel() {
        if (mNotificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.memc_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.memc_notification_channel_desc));
            mNotificationManager.createNotificationChannel(channel);
        }
    }

    private void showNotification(String packageName) {
        if (mNotificationManager == null) return;

        CharSequence appLabel = packageName;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
            appLabel = pm.getApplicationLabel(ai);
        } catch (PackageManager.NameNotFoundException e) {
            // ignore fallback to packageName
        }

        Intent intent = new Intent(this, MemcActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.memc_notification_title))
                .setContentText(getString(R.string.memc_notification_content, appLabel))
                .setSmallIcon(R.drawable.ic_motion_settings)
                .setOngoing(true)
                .setContentIntent(pendingIntent)
                .build();

        mNotificationManager.notify(NOTIFICATION_ID, notification);
    }

    private void hideNotification() {
        if (mNotificationManager != null) {
            mNotificationManager.cancel(NOTIFICATION_ID);
        }
    }

    private void checkForegroundApp() {
        try {
            if (mKeyguardManager != null && mKeyguardManager.isKeyguardLocked()) {
                return;
            }
            final RootTaskInfo info = mActivityTaskManager.getFocusedRootTaskInfo();
            if (info == null || info.topActivity == null) {
                return;
            }
            String foregroundApp = info.topActivity.getPackageName();
            if (foregroundApp != null && !foregroundApp.equals(mPreviousApp)) {
                applyConfig(foregroundApp);
                mPreviousApp = foregroundApp;
            }
        } catch (Exception e) {}
    }

    private final android.app.TaskStackListener mTaskListener = new android.app.TaskStackListener() {
        @Override
        public void onTaskStackChanged() {
            mHandler.post(() -> {
                checkForegroundApp();
                mHandler.removeCallbacks(mCheckTaskRunnable);
                mHandler.postDelayed(mCheckTaskRunnable, 250);
            });
        }
    };

    private final Runnable mCheckTaskRunnable = this::checkForegroundApp;
}
