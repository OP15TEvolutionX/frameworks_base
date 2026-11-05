/*
 * Copyright (C) 2015 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */
package com.android.systemui.qs.external;

import static android.view.WindowManager.LayoutParams.TYPE_QS_DIALOG;

import android.app.IUriGrantsManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.metrics.LogMaker;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.quicksettings.IQSTileService;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.text.format.DateUtils;
import android.util.Log;
import android.view.IWindowManager;
import android.view.WindowManagerGlobal;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.Switch;

import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.android.internal.jank.InteractionJankMonitor;
import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.systemui.animation.ActivityTransitionAnimator;
import android.os.Bundle;
import android.database.ContentObserver;
import android.view.View;
import android.widget.TextView;
import android.widget.CompoundButton;
import android.view.ViewGroup;
import android.view.LayoutInflater;
import com.android.systemui.animation.DialogCuj;
import com.android.systemui.animation.DialogTransitionAnimator;
import com.android.systemui.animation.Expandable;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.phone.SystemUIDialog;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile;
import com.android.systemui.plugins.qs.QSTile.State;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.external.TileLifecycleManager.TileChangeListener;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.settings.DisplayTracker;
import com.axion.applocker.AxAppLockerHelper;

import dagger.Lazy;
import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

public class CustomTile extends QSTileImpl<State> implements TileChangeListener,
        CustomTileInterface {
    public static final String PREFIX = "custom(";

    private static final long CUSTOM_STALE_TIMEOUT = DateUtils.HOUR_IN_MILLIS;

    private static final boolean DEBUG = false;

    // We don't want to thrash binding and unbinding if the user opens and closes the panel a lot.
    // So instead we have a period of waiting.
    private static final long UNBIND_DELAY = 30000;

    private final ComponentName mComponent;
    private final Tile mTile;
    private final IWindowManager mWindowManager;
    private final IBinder mToken = new Binder();
    private final IQSTileService mService;
    private final TileServiceManager mServiceManager;
    private final int mUser;
    /**
     * Provider of a system tile with two click zones: the icon toggles, the rest
     * opens a dialog with a switch and a list. Tile state is taken from its replies.
     */
    private static final String META_CONTROL_AUTHORITY = "org.evolution.qs.CONTROL_AUTHORITY";
    @Nullable
    private String mControlAuthority;
    /** Activity for long press, when an app has several for QS_TILE_PREFERENCES. */
    private static final String META_PREFERENCES_ACTIVITY =
            "org.evolution.qs.PREFERENCES_ACTIVITY";
    @Nullable
    private String mPreferencesActivity;
    /** Meta-data flag: the whole tile opens the control dialog, no separate icon toggle. */
    private static final String META_SINGLE_ZONE = "org.evolution.qs.SINGLE_ZONE";
    private static final long CONTROL_REFRESH_DELAY_MS = 100;
    private boolean mSingleZone;
    private final SystemUIDialog.Factory mDialogFactory;
    private final DialogTransitionAnimator mDialogTransitionAnimator;
    private final CustomTileStatePersister mCustomTileStatePersister;
    private final DisplayTracker mDisplayTracker;
    @Nullable
    private android.graphics.drawable.Icon mDefaultIcon;
    @Nullable
    private CharSequence mDefaultLabel;
    @Nullable
    private Expandable mExpandableClicked;

    private final Context mUserContext;

    private boolean mListening;
    private boolean mIsTokenGranted;
    private boolean mIsShowingDialog;

    private final TileServiceKey mKey;

    private final AtomicBoolean mInitialDefaultIconFetched = new AtomicBoolean(false);
    private final TileServices mTileServices;

    private int mServiceUid = Process.INVALID_UID;

    private final IUriGrantsManager mIUriGrantsManager;
    private final AxAppLockerHelper mAxAppLockerHelper;

    @AssistedInject
    CustomTile(
            Lazy<QSHost> host,
            QsEventLogger uiEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger,
            @Assisted String action,
            @Assisted Context userContext,
            CustomTileStatePersister customTileStatePersister,
            TileServices tileServices,
            DisplayTracker displayTracker,
            IUriGrantsManager uriGrantsManager,
            AxAppLockerHelper axAppLockerHelper,
            SystemUIDialog.Factory dialogFactory,
            DialogTransitionAnimator dialogTransitionAnimator
    ) {
        super(host.get(), uiEventLogger, backgroundLooper, mainHandler, falsingManager,
                metricsLogger, statusBarStateController, activityStarter, qsLogger);
        mTileServices = tileServices;
        mDialogFactory = dialogFactory;
        mDialogTransitionAnimator = dialogTransitionAnimator;
        mWindowManager = WindowManagerGlobal.getWindowManagerService();
        mComponent = ComponentName.unflattenFromString(action);
        mTile = new Tile();
        mUserContext = userContext;
        mUser = mUserContext.getUserId();
        mKey = new TileServiceKey(mComponent, mUser);

        mServiceManager = tileServices.getTileWrapper(this);
        mService = mServiceManager.getTileService();
        mCustomTileStatePersister = customTileStatePersister;
        mDisplayTracker = displayTracker;
        mIUriGrantsManager = uriGrantsManager;
        mAxAppLockerHelper = axAppLockerHelper;
    }

    @Override
    protected void handleInitialize() {
        updateDefaultTileAndIcon();
        if (mInitialDefaultIconFetched.compareAndSet(false, true)) {
            if (mDefaultIcon == null) {
                Log.w(TAG, "No default icon for " + getTileSpec() + ", destroying tile");
                mHost.removeTile(getTileSpec());
            }
        }
        if (mServiceManager.isToggleableTile()) {
            // Replace states with BooleanState
            resetStates();
        }
        mServiceManager.setTileChangeListener(this);
        if (mServiceManager.isActiveTile()) {
            Tile t = mCustomTileStatePersister.readState(mKey);
            if (t != null) {
                applyTileState(t, /* overwriteNulls */ false);
                mServiceManager.clearPendingBind();
                refreshState();
            }
        }
    }

    @Override
    protected long getStaleTimeout() {
        return CUSTOM_STALE_TIMEOUT + DateUtils.MINUTE_IN_MILLIS * mHost.indexOf(getTileSpec());
    }

    private void updateDefaultTileAndIcon() {
        try {
            PackageManager pm = mUserContext.getPackageManager();
            int flags = PackageManager.MATCH_DIRECT_BOOT_UNAWARE
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE;
            if (isSystemApp(pm)) {
                flags |= PackageManager.MATCH_DISABLED_COMPONENTS;
            }

            ServiceInfo info = pm.getServiceInfo(mComponent, flags | PackageManager.GET_META_DATA);
            boolean trusted = isTrustedControlApp(pm);
            mControlAuthority = trusted && info.metaData != null
                    ? info.metaData.getString(META_CONTROL_AUTHORITY) : null;
            mPreferencesActivity = trusted && info.metaData != null
                    ? info.metaData.getString(META_PREFERENCES_ACTIVITY) : null;
            mSingleZone = mControlAuthority != null
                    && info.metaData.getBoolean(META_SINGLE_ZONE, false);
            int icon = info.icon != 0 ? info.icon
                    : info.applicationInfo.icon;
            // Update the icon if its not set or is the default icon.
            boolean updateIcon = mTile.getIcon() == null
                    || iconEquals(mTile.getIcon(), mDefaultIcon);
            mDefaultIcon = icon != 0 ? android.graphics.drawable.Icon
                    .createWithResource(mComponent.getPackageName(), icon) : null;
            if (updateIcon) {
                mTile.setIcon(mDefaultIcon);
            }
            mDefaultLabel = info.loadLabel(pm);
            mTile.setDefaultLabel(mDefaultLabel);
        } catch (PackageManager.NameNotFoundException e) {
            mDefaultIcon = null;
            mDefaultLabel = null;
        }
    }

    private boolean isSystemApp(PackageManager pm) throws PackageManager.NameNotFoundException {
        return pm.getApplicationInfo(mComponent.getPackageName(), 0).isSystemApp();
    }

    /**
     * Two-zone control is offered to system apps and to the packages listed in
     * config_twoZoneTilePackages, so other user-installed apps can't make SystemUI show
     * their texts in a system dialog.
     */
    private boolean isTrustedControlApp(PackageManager pm)
            throws PackageManager.NameNotFoundException {
        return isSystemApp(pm) || java.util.Arrays.asList(mContext.getResources()
                .getStringArray(R.array.config_twoZoneTilePackages))
                .contains(mComponent.getPackageName());
    }

    /**
     * Compare two icons, only works for resources.
     */
    private boolean iconEquals(@Nullable android.graphics.drawable.Icon icon1,
            @Nullable android.graphics.drawable.Icon icon2) {
        if (icon1 == icon2) {
            return true;
        }
        if (icon1 == null || icon2 == null) {
            return false;
        }
        if (icon1.getType() != android.graphics.drawable.Icon.TYPE_RESOURCE
                || icon2.getType() != android.graphics.drawable.Icon.TYPE_RESOURCE) {
            return false;
        }
        if (icon1.getResId() != icon2.getResId()) {
            return false;
        }
        if (!Objects.equals(icon1.getResPackage(), icon2.getResPackage())) {
            return false;
        }
        return true;
    }

    @Override
    public void onTileChanged(ComponentName tile) {
        mHandler.post(this::updateDefaultTileAndIcon);
    }

    /**
     * Custom tile is considered available if there is a default icon (obtained from PM).
     * <p>
     * It will return {@code true} before initialization, so tiles are not destroyed prematurely.
     */
    @Override
    public boolean isAvailable() {
        if (mInitialDefaultIconFetched.get()) {
            return mDefaultIcon != null;
        } else {
            return true;
        }
    }

    @Override
    public int getUser() {
        return mUser;
    }

    @Override
    public ComponentName getComponent() {
        return mComponent;
    }

    @Override
    public LogMaker populate(LogMaker logMaker) {
        return super.populate(logMaker).setComponentName(mComponent);
    }

    @Override
    public Tile getQsTile() {
        // TODO(b/191145007) Move to background thread safely
        updateDefaultTileAndIcon();
        return mTile;
    }

    /**
     * Update state of {@link this#mTile} from a remote {@link TileService}.
     *
     * @param tile tile populated with state to apply
     */
    @Override
    public void updateTileState(Tile tile, int appUid) {
        mServiceUid = appUid;
        // This comes from a binder call IQSService.updateQsTile
        mHandler.post(() -> handleUpdateTileState(tile));
    }

    private void handleUpdateTileState(Tile tile) {
        applyTileState(tile, /* overwriteNulls */ true);
        if (mServiceManager.isActiveTile()) {
            mCustomTileStatePersister.persistState(mKey, tile);
        }
    }

    @WorkerThread
    private void applyTileState(Tile tile, boolean overwriteNulls) {
        if (tile.getIcon() != null || overwriteNulls) {
            mTile.setIcon(tile.getIcon());
        }
        if (tile.getCustomLabel() != null || overwriteNulls) {
            mTile.setLabel(tile.getCustomLabel());
        }
        if (tile.getSubtitle() != null || overwriteNulls) {
            mTile.setSubtitle(tile.getSubtitle());
        }
        if (tile.getContentDescription() != null || overwriteNulls) {
            mTile.setContentDescription(tile.getContentDescription());
        }
        if (tile.getStateDescription() != null || overwriteNulls) {
            mTile.setStateDescription(tile.getStateDescription());
        }
        mTile.setActivityLaunchForClick(tile.getActivityLaunchForClick());
        mTile.setState(tile.getState());
    }

    @Override
    public void onDialogShown() {
        mIsShowingDialog = true;
    }

    @Override
    public void onDialogHidden() {
        mIsShowingDialog = false;
        try {
            if (DEBUG) Log.d(TAG, "Removing token");
            mWindowManager.removeWindowToken(mToken, mDisplayTracker.getDefaultDisplayId());
        } catch (RemoteException e) {
        }
    }

    @Override
    public void handleSetListening(boolean listening) {
        super.handleSetListening(listening);
        if (mListening == listening) return;
        mListening = listening;

        try {
            if (listening) {
                updateDefaultTileAndIcon();
                refreshState();
                if (!mServiceManager.isActiveTile() || !isTileReady()) {
                    mServiceManager.setBindRequested(true);
                    mService.onStartListening();
                }
            } else {
                mExpandableClicked = null;
                mService.onStopListening();
                if (mIsTokenGranted && !mIsShowingDialog) {
                    try {
                        if (DEBUG) Log.d(TAG, "Removing token");
                        mWindowManager.removeWindowToken(mToken,
                                mDisplayTracker.getDefaultDisplayId());
                    } catch (RemoteException e) {
                    }
                    mIsTokenGranted = false;
                }
                mIsShowingDialog = false;
                mServiceManager.setBindRequested(false);
            }
        } catch (RemoteException e) {
            // Called through wrapper, won't happen here.
        }
    }

    @Override
    protected void handleDestroy() {
        super.handleDestroy();
        if (mIsTokenGranted) {
            try {
                if (DEBUG) Log.d(TAG, "Removing token");
                mWindowManager.removeWindowToken(mToken, mDisplayTracker.getDefaultDisplayId());
            } catch (RemoteException e) {
            }
        }
        mTileServices.freeService(this, mServiceManager);
    }

    @Override
    public State newTileState() {
        if (mServiceManager != null && mServiceManager.isToggleableTile()) {
            return new BooleanState();
        }
        return new State();
    }

    @Override
    public Intent getLongClickIntent() {
        Intent i = new Intent(TileService.ACTION_QS_TILE_PREFERENCES);
        i.setPackage(mComponent.getPackageName());
        if (mPreferencesActivity != null) {
            i.setClassName(mComponent.getPackageName(), mPreferencesActivity);
        }
        i = resolveIntent(i);
        if (i != null) {
            i.putExtra(Intent.EXTRA_COMPONENT_NAME, mComponent);
            i.putExtra(TileService.EXTRA_STATE, mTile.getState());
            return i;
        }
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(
                Uri.fromParts("package", mComponent.getPackageName(), null));
    }

    @Nullable
    private Intent resolveIntent(Intent i) {
        ResolveInfo result = mContext.getPackageManager().resolveActivityAsUser(i, 0, mUser);
        return result != null ? new Intent(TileService.ACTION_QS_TILE_PREFERENCES)
                .setClassName(result.activityInfo.packageName, result.activityInfo.name) : null;
    }

    @Override
    protected void handleClick(@Nullable Expandable expandable) {
        if (mTile.getState() == Tile.STATE_UNAVAILABLE) {
            return;
        }

        if (mAxAppLockerHelper.needsAuth(mComponent.getPackageName(), mUser)) {
            mAxAppLockerHelper.promptUnlock(mComponent.getPackageName(), mUser);
            return;
        }

        if (mControlAuthority != null) {
            Bundle control = callControl("get", null, null);
            if (control != null) {
                applyControl(control);
                mActivityStarter.postQSRunnableDismissingKeyguard(
                        () -> showControlDialog(control, expandable));
            }
            return;
        }

        mExpandableClicked = expandable;
        try {
            if (DEBUG) Log.d(TAG, "Adding token");
            mWindowManager.addWindowToken(mToken, TYPE_QS_DIALOG,
                    mDisplayTracker.getDefaultDisplayId(), null /* options */);
            mIsTokenGranted = true;
        } catch (RemoteException e) {
        }
        try {
            if (mServiceManager.isActiveTile()) {
                mServiceManager.setBindRequested(true);
                mService.onStartListening();
            }

            if (mTile.getActivityLaunchForClick() != null) {
                startActivityAndCollapse(mTile.getActivityLaunchForClick());
            } else {
                mService.onClick(mToken);
                mServiceManager.onClickQueued();
            }
        } catch (RemoteException e) {
            // Called through wrapper, won't happen here.
        }
    }

    @Override
    public CharSequence getTileLabel() {
        return getState().label;
    }

    @Override
    protected void handleSecondaryClick(@Nullable Expandable expandable) {
        if (mControlAuthority == null) {
            super.handleSecondaryClick(expandable);
        } else if (mTile.getState() != Tile.STATE_UNAVAILABLE) {
            Bundle control = callControl("toggle", null, null);
            if (control == null) return;
            applyControl(control);
            if (control.getBoolean("needs_setup")) {
                mActivityStarter.postStartActivityDismissingKeyguard(getLongClickIntent(), 0);
            }
        }
    }

    @Nullable
    private Bundle callControl(String method, @Nullable String arg, @Nullable Bundle extras) {
        try {
            return mUserContext.getContentResolver().call(
                    mControlAuthority, method, arg, extras);
        } catch (RuntimeException e) {
            Log.e(TAG, "Control call failed", e);
            return null;
        }
    }

    private void applyControl(Bundle control) {
        boolean enabled = control.getBoolean("enabled");
        mTile.setState(enabled ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        mTile.setSubtitle(enabled ? control.getString("active") : null);
        refreshState();
    }

    /** Calls the provider off the main thread and updates the tile with the reply. */
    private void sendControl(String method, @Nullable String arg, @Nullable Bundle extras) {
        mHandler.post(() -> {
            Bundle reply = callControl(method, arg, extras);
            if (reply != null) applyControl(reply);
        });
    }

    private void showControlDialog(Bundle control, @Nullable Expandable expandable) {
        SystemUIDialog dialog = mDialogFactory.create(new SystemUIDialog.Delegate() {
            @Override
            public SystemUIDialog createDialog() {
                throw new UnsupportedOperationException();
            }

            /** Reloads the dialog when the app calls notifyChange on content://<authority>/state. */
            private final ContentObserver mObserver = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    // Coalesce bursts, e.g. battery levels arriving one by one.
                    mHandler.removeCallbacks(mRefresh);
                    mHandler.postDelayed(mRefresh, CONTROL_REFRESH_DELAY_MS);
                }
            };
            private SystemUIDialog mDialog;
            private final Runnable mRefresh = () -> {
                Bundle reply = callControl("get", null, null);
                if (reply == null) return;
                applyControl(reply);
                mUiHandler.post(() -> {
                    if (mDialog != null && mDialog.isShowing()) bindControlDialog(mDialog, reply);
                });
            };

            @Override
            public void onCreate(SystemUIDialog dialog, Bundle savedInstanceState) {
                mDialog = dialog;
                dialog.setContentView(R.layout.qs_control_dialog);
                bindControlDialog(dialog, control);
            }

            @Override
            public void onStart(SystemUIDialog dialog) {
                try {
                    mUserContext.getContentResolver().registerContentObserver(
                            controlStateUri(), true, mObserver);
                } catch (RuntimeException e) {
                    Log.e(TAG, "Could not observe control state", e);
                }
                sendControl("dialog_opened", null, null);
            }

            @Override
            public void onStop(SystemUIDialog dialog) {
                mUserContext.getContentResolver().unregisterContentObserver(mObserver);
                mHandler.removeCallbacks(mRefresh);
                sendControl("dialog_closed", null, null);
            }
        });
        SystemUIDialog.setShowForAllUsers(dialog, true);
        DialogTransitionAnimator.Controller controller = expandable == null ? null
                : expandable.dialogTransitionController(new DialogCuj(
                        InteractionJankMonitor.CUJ_SHADE_DIALOG_OPEN, "custom_tile_control"));
        if (controller != null) {
            mDialogTransitionAnimator.show(dialog, controller, false);
        } else {
            dialog.show();
        }
    }

    private Uri controlStateUri() {
        return new Uri.Builder().scheme("content").authority(mControlAuthority)
                .appendPath("state").build();
    }

    /** Fills the dialog from a control reply; called again on every refresh. */
    private void bindControlDialog(SystemUIDialog dialog, Bundle control) {
        ((TextView) dialog.requireViewById(R.id.qs_control_title)).setText(getState().label);
        ((TextView) dialog.requireViewById(R.id.qs_control_subtitle))
                .setText(control.getString("subtitle"));
        if (RemoteControlContent.bind(dialog, control)) {
            dialog.requireViewById(R.id.qs_control_done)
                    .setOnClickListener(view -> dialog.dismiss());
            return;
        }
        ((TextView) dialog.requireViewById(R.id.qs_control_toggle_title))
                .setText(control.getString("enable_label"));
        dialog.requireViewById(R.id.qs_control_done).setOnClickListener(view -> dialog.dismiss());

        ViewGroup list = dialog.requireViewById(R.id.qs_control_items);
        // The rows reflect choices right away, before the provider replies.
        final String[] active = {control.getString("active")};
        final boolean[] enabled = {control.getBoolean("enabled")};

        // Rebinding must not echo the new state back to the provider.
        list.removeAllViews();
        CompoundButton toggle = dialog.requireViewById(R.id.qs_control_toggle);
        toggle.setOnCheckedChangeListener(null);
        toggle.setChecked(enabled[0]);
        toggle.setEnabled(control.getBoolean("can_enable"));
        toggle.setOnCheckedChangeListener((view, checked) -> {
            enabled[0] = checked;
            bindControlItems(list, active[0], checked);
            Bundle extras = new Bundle();
            extras.putBoolean("enabled", checked);
            sendControl("set_enabled", null, extras);
        });

        String[] items = control.getStringArray("items");
        for (String item : items != null ? items : new String[0]) {
            View row = LayoutInflater.from(dialog.getContext())
                    .inflate(R.layout.qs_control_item, list, false);
            row.setTag(item);
            ((TextView) row.requireViewById(R.id.qs_control_item_name)).setText(item);
            // Each row gets its own copy of the tile's icon, tinted with its text. Custom tiles
            // only fill iconSupplier, which returns a new drawable on every call.
            QSTile.Icon icon = getState().iconSupplier == null ? null
                    : getState().iconSupplier.get();
            ((ImageView) row.requireViewById(R.id.qs_control_item_icon))
                    .setImageDrawable(icon == null ? null : icon.getDrawable(dialog.getContext()));
            row.setOnClickListener(view -> {
                active[0] = item;
                bindControlItems(list, item, enabled[0]);
                sendControl("set_item", item, null);
            });
            list.addView(row);
        }
        bindControlItems(list, active[0], enabled[0]);
    }

    // Styled like the Wi-Fi list: the active row is highlighted and shows its state.
    private static void bindControlItems(ViewGroup list, String active, boolean enabled) {
        for (int i = 0; i < list.getChildCount(); i++) {
            View row = list.getChildAt(i);
            boolean selected = row.getTag().equals(active);
            row.setBackgroundResource(selected ? R.drawable.settingslib_switch_bar_bg_on
                    : R.drawable.internet_dialog_selected_effect);
            int color = row.getContext().getColor(selected
                    ? com.android.internal.R.color.materialColorOnPrimaryContainer
                    : com.android.internal.R.color.materialColorOnSurface);
            ((TextView) row.requireViewById(R.id.qs_control_item_name)).setTextColor(color);
            TextView summary = row.requireViewById(R.id.qs_control_item_summary);
            summary.setTextColor(color);
            summary.setVisibility(selected && enabled ? View.VISIBLE : View.GONE);
            ((ImageView) row.requireViewById(R.id.qs_control_item_icon))
                    .setImageTintList(ColorStateList.valueOf(color));
        }
    }

    @Override
    protected void handleUpdateState(State state, Object arg) {
        state.handlesSecondaryClick = mControlAuthority != null && !mSingleZone;
        int tileState = mTile.getState();
        if (mServiceManager.hasPendingBind()) {
            tileState = Tile.STATE_UNAVAILABLE;
        }
        state.state = tileState;
        Drawable drawable = null;
        try {
            drawable = mTile.getIcon().loadDrawableCheckingUriGrant(
                    mUserContext,
                    mIUriGrantsManager,
                    mServiceUid,
                    mComponent.getPackageName()
            );
        } catch (Exception e) {
            Log.w(TAG, "Invalid icon, forcing into unavailable state");
            state.state = Tile.STATE_UNAVAILABLE;
        }

        final Drawable drawableF;
        if (drawable != null) {
            drawableF = drawable;
        } else if (mDefaultIcon != null) {
            drawableF = mDefaultIcon.loadDrawable(mUserContext);
        } else {
            drawableF = null;
        }
        state.iconSupplier = () -> {
            if (drawableF == null) return null;
            Drawable.ConstantState cs = drawableF.getConstantState();
            if (cs != null) {
                return new DrawableIcon(cs.newDrawable());
            }
            return null;
        };
        state.label = mTile.getLabel();

        CharSequence subtitle = mTile.getSubtitle();
        if (subtitle != null && subtitle.length() > 0) {
            state.secondaryLabel = subtitle;
        } else {
            state.secondaryLabel = null;
        }

        if (mTile.getContentDescription() != null) {
            state.contentDescription = mTile.getContentDescription();
        } else {
            state.contentDescription = state.label;
        }

        if (mTile.getStateDescription() != null) {
            state.stateDescription = mTile.getStateDescription();
        } else {
            state.stateDescription = null;
        }

        if (state instanceof BooleanState) {
            state.expandedAccessibilityClassName = Switch.class.getName();
            ((BooleanState) state).value = (state.state == Tile.STATE_ACTIVE);
        } else {
            state.expandedAccessibilityClassName = Button.class.getName();
        }

    }

    @Override
    public int getMetricsCategory() {
        return MetricsEvent.QS_CUSTOM;
    }

    @Override
    public final String getMetricsSpec() {
        return mComponent.getPackageName();
    }

    @Override
    public void startUnlockAndRun() {
        mActivityStarter.postQSRunnableDismissingKeyguard(() -> {
            try {
                mService.onUnlockComplete();
            } catch (RemoteException e) {
            }
        });
    }

    /**
     * Starts an {@link android.app.Activity}
     *
     * @param pendingIntent A PendingIntent for an Activity to be launched immediately.
     */
    @Override
    public void startActivityAndCollapse(PendingIntent pendingIntent) {
        if (!pendingIntent.isActivity()) {
            Log.i(TAG, "Intent not for activity.");
        } else if (!mIsTokenGranted) {
            Log.i(TAG, "Launching activity before click");
        } else {
            Log.i(TAG, "The activity is starting");

            ActivityTransitionAnimator.Controller controller =
                    mExpandableClicked == null ? null :
                            mExpandableClicked.activityTransitionController(
                                    InteractionJankMonitor.CUJ_SHADE_APP_LAUNCH_FROM_QS_TILE);
            mActivityStarter.startPendingIntentMaybeDismissingKeyguard(
                    pendingIntent,
                    /* intentSentUiThreadCallback= */ null,
                    controller
            );
        }
    }

    public static String toSpec(ComponentName name) {
        return PREFIX + name.flattenToShortString() + ")";
    }

    public static ComponentName getComponentFromSpec(String spec) {
        final String action = spec.substring(PREFIX.length(), spec.length() - 1);
        if (action.isEmpty()) {
            throw new IllegalArgumentException("Empty custom tile spec action");
        }
        return ComponentName.unflattenFromString(action);
    }

    private static String getAction(String spec) {
        if (spec == null || !spec.startsWith(PREFIX) || !spec.endsWith(")")) {
            throw new IllegalArgumentException("Bad custom tile spec: " + spec);
        }
        final String action = spec.substring(PREFIX.length(), spec.length() - 1);
        if (action.isEmpty()) {
            throw new IllegalArgumentException("Empty custom tile spec action");
        }
        return action;
    }

    /**
     * Create a {@link CustomTile} for a given spec and user.
     *
     * @param factory     including injected common dependencies.
     * @param spec        as provided by {@link CustomTile#toSpec}
     * @param userContext context for the user that is creating this tile.
     * @return a new {@link CustomTile}
     */
    public static CustomTile create(Factory factory, String spec, Context userContext) {
        return factory.create(getAction(spec), userContext);
    }

    @AssistedFactory
    public interface Factory {
        CustomTile create(String action, Context userContext);
    }
}
